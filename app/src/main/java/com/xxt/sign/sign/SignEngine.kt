package com.xxt.sign.sign

import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.net.Course
import com.xxt.sign.net.CxApi
import com.xxt.sign.net.CxSession
import com.xxt.sign.net.SignOptions
import com.xxt.sign.net.SignOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/**
 * 签到相关的底层能力：会话、活动发现、单活动提交。
 * 多账号编排和验证码介入统一由 [SignPlanner] 与 [SignFlow] 管理。
 */
object SignEngine {

    enum class SignStatus { DONE, NEED_CAPTCHA, NEED_HUMAN, BLOCKED, FAILED, NO_ACTIVITY }

    data class Outcome(
        val accountId: String,
        val title: String,
        val detail: String,
        val ok: Boolean,
        val status: SignStatus = if (ok) SignStatus.DONE else SignStatus.FAILED
    )

    /** 一个进行中的签到/签退活动 */
    data class ActiveActivity(
        val detail: JSONObject,
        val course: Course,
        val listItem: JSONObject
    ) {
        val aid: String get() = detail.optString("id").ifBlank { listItem.optString("id") }
        val otherId: Int get() = detail.optInt("otherId", listItem.optInt("otherId", -1))
        val isSignOut: Boolean get() = detail.optInt("activeType", 2) == CxApi.TYPE_ACTIVITY_SIGN_OUT
        val label: String get() = CxApi.label(detail)
        val title: String get() = "${course.name.ifBlank { "课程" }} · $label"
    }

    // ------------------------------------------------------------ 会话

    /** 保证拿到可用会话；返回 (session, 错误信息) */
    suspend fun sessionFor(acc: Account): Pair<CxSession?, String> {
        // 在副本上干活：Store 里的实例保持旧值，回写时 StateFlow 才会因为内容变化而发射
        val work = acc.copy()
        val s = CxSession(work)
        // 会话有效性只看真实请求：账号管理页过了就算过；没过再用业务页探一次
        // （sms 账号的账号管理页本来就不渲染 messageName，不能拿它当唯一依据）
        val probeOk = s.hasCookies() && (s.checkSession() || s.probeSession())
        return when (SessionGate.decide(work.authType, s.hasCookies(), probeOk)) {
            SessionGate.Action.USE_SESSION -> s to ""
            SessionGate.Action.PASSWORD_LOGIN -> {
                val err = s.login()
                AccountStore.upsert(work)
                if (err.isEmpty()) s to "" else null to err
            }
            SessionGate.Action.GIVE_UP -> {
                val err = SessionGate.reloginMessage(work.authType)
                work.lastError = err
                AccountStore.upsert(work)
                null to err
            }
        }
    }

    // -------------------------------------------------------- 活动发现

    private suspend fun resolveCourses(api: CxApi, filter: Set<String>): List<Course> =
        if (filter.isEmpty()) {
            api.getCourses()
        } else {
            filter.mapNotNull {
                val p = it.split(':')
                if (p.size == 2 && p[0].isNotBlank() && p[1].isNotBlank()) Course(p[0], p[1]) else null
            }
        }

    /**
     * 找出某个账号所有进行中的签到 / 签退活动。
     * 关键：`activeType` 既可能是 2（签到）也可能是 74（签退），两者都要收。
     *
     * ## 为什么这里要开两级并发（扫码签到只有 10 秒窗口）
     *
     * 原实现是「课程并发 4 + 每个活动**串行** `signDetail`」。一门课的活动列表里
     * 常常有十几个历史活动（随堂练习/抢答/旧签到），虽然会按 `status` 过滤，
     * 但**过滤前要先逐个拉详情**，一次 300–600ms，串行下来很容易吃掉 5–10 秒。
     *
     * 现在：课程级并发 8、课程内活动详情并发 6。总请求数没变，只是不再排队等。
     */
    suspend fun findAllActive(api: CxApi, filter: Set<String> = emptySet()): List<ActiveActivity> {
        val courses = resolveCourses(api, filter)
        if (courses.isEmpty()) return emptyList()

        // 并发拉取，但写入要加锁：`any { } + add` 这种先查后写
        // 两个协程同时进来时会把同一个活动收两遍，最后同一个活动签两次。
        val lock = Mutex()
        val found = LinkedHashMap<String, ActiveActivity>()
        val courseSem = Semaphore(8)
        coroutineScope {
            courses.map { course ->
                async(Dispatchers.IO) {
                    courseSem.withPermit {
                        val list = runCatching { api.activeList(course.courseId, course.classId) }
                            .getOrDefault(emptyList())
                        // 课程内：先按 aid 去重，再并发拉详情
                        val aids = list.mapNotNull { it.optString("id").takeIf { id -> id.isNotBlank() } }
                            .distinct()
                        val detailSem = Semaphore(6)
                        aids.map { aid ->
                            async(Dispatchers.IO) {
                                if (lock.withLock { found.containsKey(aid) }) return@async
                                detailSem.withPermit {
                                    val detail = runCatching { api.signDetail(aid) }.getOrNull()
                                        ?: return@withPermit
                                    if (detail.optInt("status", 1) == 2) return@withPermit // 已结束
                                    val act = list.firstOrNull { it.optString("id") == aid } ?: JSONObject()
                                    lock.withLock {
                                        if (!found.containsKey(aid)) {
                                            found[aid] = ActiveActivity(detail, course, act)
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }
            }.awaitAll()
        }
        return found.values.toList()
    }

    /**
     * 合并活动详情里的课程信息与检测阶段已知的兜底课程。
     *
     * 实测 `newsign/signDetail` 常返回 `"courseId": ""` 且不含课程名；
     * 若直接用它覆盖 Course，会把检测阶段已查到的 courseId / classId / 课程名冲空，
     * 导致 `preSign` 与 `stuSignajax` 发出空的 `courseId=`，界面标题也退化成「课程」。
     */
    internal fun resolveCourse(detail: JSONObject, fallbackCourse: Course? = null): Course {
        fun clean(raw: String): String = raw.trim().takeUnless { it.isBlank() || it == "null" }.orEmpty()
        fun cleanId(raw: String): String = clean(raw).takeUnless { it == "0" }.orEmpty()
        val courseId = cleanId(detail.optString("courseId"))
            .ifBlank { fallbackCourse?.courseId?.trim().orEmpty() }
        val classId = cleanId(detail.optString("clazzId"))
            .ifBlank { cleanId(detail.optString("classId")) }
            .ifBlank { fallbackCourse?.classId?.trim().orEmpty() }
        val courseName = fallbackCourse?.name?.trim().orEmpty()
            .ifBlank { clean(detail.optString("courseName")) }
        return Course(courseId, classId, courseName)
    }

    /** 按指定 aid 构造一个活动，保留检测阶段已知的课程信息作为兜底 */
    suspend fun activityByAid(
        api: CxApi,
        aid: String,
        fallbackCourse: Course? = null
    ): ActiveActivity {
        val detail = api.signDetail(aid)
        return ActiveActivity(
            detail = detail,
            course = resolveCourse(detail, fallbackCourse),
            listItem = JSONObject()
        )
    }

    // ------------------------------------------------------ 单活动提交

    /**
     * 签掉一个具体活动。
     * [validate] 非空时用于人工过完验证码后的重试。
     */
    suspend fun signOneActivity(
        acc: Account,
        api: CxApi,
        act: ActiveActivity,
        opt: SignOptions,
        validate: String? = null
    ): Outcome {
        val detail = act.detail
        val prefix = act.title
        val aid = act.aid

        val info = runCatching { api.pptActiveInfo(aid) }.getOrNull()
        val needV = info?.optInt("ifNeedVCode", 0) ?: 0
        val needFace = info?.optInt("openCheckFaceFlag", 0) ?: 0
        val needAddr = info?.optInt("ifopenAddress", 0) ?: 0
        val prevent = info?.optInt("openPreventCheatFlag", 0) ?: 0
        val effectiveValidate = validate ?: opt.validate

        LogStore.add(
            "[诊断] $prefix aid=$aid ${if (act.isSignOut) "签退" else "签到"} " +
                "needVCode=$needV 防作弊=$prevent openFace=$needFace openAddress=$needAddr " +
                "signCode=${if (detail.optString("signCode").isBlank()) "无" else "有"} " +
                "validate=${if (effectiveValidate.isNullOrBlank()) "无" else "有"}",
            true
        )

        if (needFace == 1) {
            return Outcome(acc.id, acc.display, "$prefix ｜ 要求人脸识别，无法自动签", false, SignStatus.BLOCKED)
        }
        // ifNeedVCode 只是个提示：真正的判据是提交时服务端返回裸的 validate，
        // 所以不在这里提前拦下来（否则本可以签上的活动会被叫去滑验证码）。
        if (needV == 1) {
            LogStore.add("[诊断] $prefix 服务端标记 ifNeedVCode=1，提交时可能要人机验证", true)
        }

        val courseId = act.course.courseId.ifBlank { detail.optString("courseId") }
        val classId = act.course.classId.ifBlank {
            detail.optString("clazzId").ifBlank { detail.optString("classId") }
        }
        val opt2 = opt.withValidate(effectiveValidate)

        val r = try {
            api.signActivity(detail, courseId, classId, opt2)
        } catch (e: com.xxt.sign.net.CxSessionExpiredException) {
            return Outcome(
                acc.id, acc.display,
                "$prefix ｜ 会话已失效（${e.message}），请重新登录该账号",
                false, SignStatus.FAILED
            )
        } finally {
            // QR 可能在 API 内刷新；保留解析出的 enc/rcode，验证码重试才能沿用同一上下文。
            opt.enc = opt2.enc
            opt.rcode = opt2.rcode
            opt.encAt = opt2.encAt
        }

        return when (r) {
            is SignOutcome.Done ->
                Outcome(acc.id, acc.display, "$prefix ｜ ${r.msg}", true, SignStatus.DONE)

            is SignOutcome.NeedCaptcha ->
                Outcome(acc.id, acc.display, "$prefix ｜ 服务端要求人机验证", false, SignStatus.NEED_CAPTCHA)

            is SignOutcome.Blocked ->
                Outcome(acc.id, acc.display, "$prefix ｜ ${r.msg}", false, SignStatus.BLOCKED)

            is SignOutcome.Failed ->
                Outcome(acc.id, acc.display, "$prefix ｜ ${r.msg}", false, SignStatus.FAILED)
        }
    }

    suspend fun loginAll(accounts: List<Account>, onEach: (Outcome) -> Unit): List<Outcome> {
        val rs = accounts.map { acc ->
            val (s, err) = sessionFor(acc)
            if (s == null) Outcome(acc.id, acc.display, "登录失败：$err", false)
            else Outcome(acc.id, acc.display, "会话正常（${acc.name}）", true)
        }
        rs.forEach(onEach)
        return rs
    }

    suspend fun checkAll(accounts: List<Account>): List<Outcome> = accounts.map { acc ->
        val (s, err) = sessionFor(acc)
        if (s == null) Outcome(acc.id, acc.display, "登录失败：$err", false)
        else Outcome(acc.id, acc.display, "会话有效", true)
    }


}
