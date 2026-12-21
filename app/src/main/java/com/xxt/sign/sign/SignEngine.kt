package com.xxt.sign.sign

import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.net.Course
import com.xxt.sign.net.CxApi
import com.xxt.sign.net.CxSession
import com.xxt.sign.net.SignOptions
import com.xxt.sign.net.SignReadError
import com.xxt.sign.net.SignOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/**
 * 签到相关的底层能力：会话、活动发现、单活动提交。
 * 多账号编排和验证码介入统一由 [SignPlanner] 与 [SignFlow] 管理。
 */
object SignEngine {

    enum class SignStatus(val label: String) {
        DONE("成功"), NEED_CAPTCHA("需验证"), NEED_HUMAN("需人工"), NEED_PHOTO("需拍照"), NEED_FACE("需人脸"),
        BLOCKED("未提交或受限"), FAILED("失败"), UNKNOWN("待核实"), CANCELLED("取消或超时"), NO_ACTIVITY("未开放或已结束")
    }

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
        val isSignOut: Boolean get() = detail.optInt("activeType", listItem.optInt("activeType", 2)) == CxApi.TYPE_ACTIVITY_SIGN_OUT
        val label: String get() = CxApi.label(detail)
        val title: String get() = "${course.name.ifBlank { "课程" }} · $label"
    }

    // ------------------------------------------------------------ 会话

    /** 限定课堂列表、推送和签到准备阶段的请求时长，不影响课程下载等长任务。 */
    private val readListener = object : okhttp3.EventListener() {}
    suspend fun prepareSignAccount(acc: Account) = kotlinx.coroutines.withContext(Dispatchers.IO) { sessionFor(acc, readListener) }

    /** 保证拿到可用会话；返回 (session, 错误信息) */
    suspend fun sessionFor(
        acc: Account,
        queryListener: okhttp3.EventListener? = null,
        refreshProfile: Boolean = false
    ): Pair<CxSession?, String> {
        // 在副本上干活：Store 里的实例保持旧值，回写时 StateFlow 才会因为内容变化而发射
        val work = acc.copy()
        val s = CxSession(work, queryListener)
        val state = s.sessionState(refreshProfile)
        currentCoroutineContext().ensureActive()
        if (state == CxSession.Probe.UNAVAILABLE) {
            val message = "暂时无法确认登录状态，请检查网络后重试"
            AccountStore.updateIfCurrent(acc, acc.copy(status = Account.Status.UNAVAILABLE, lastError = message))
            return null to message
        }
        return when (SessionGate.decide(work.authType, s.hasCookies(), state == CxSession.Probe.VALID)) {
            SessionGate.Action.USE_SESSION -> {
                AccountStore.updateIfCurrent(acc, work)
                s to ""
            }
            SessionGate.Action.PASSWORD_LOGIN -> {
                val err = s.login()
                currentCoroutineContext().ensureActive()
                if (err.isNotEmpty()) {
                    val failure = if (err.contains("网络") || err.contains("暂时无法确认"))
                        Account.Status.UNAVAILABLE else Account.Status.EXPIRED
                    AccountStore.updateIfCurrent(acc, acc.copy(status = failure, lastError = err))
                    null to err
                } else {
                    AccountStore.updateIfCurrent(acc, work)
                    s to ""
                }
            }
            SessionGate.Action.GIVE_UP -> {
                val err = SessionGate.reloginMessage(work.authType)
                work.status = Account.Status.EXPIRED
                work.lastError = err
                AccountStore.updateIfCurrent(acc, work)
                null to err
            }
        }
    }

    // -------------------------------------------------------- 活动发现

    /** 各来源到达即查，坏记录只标记本课堂结果不完整。 */
    suspend fun scanActive(
        api: CxApi,
        filter: Set<String>,
        forceCourses: Boolean,
        requestedAid: String?,
        onFound: (ActiveActivity) -> Unit,
        onChecked: (Boolean) -> Unit
    ) = coroutineScope {
        val courseSlots = Semaphore(8)
        val detailSlots = Semaphore(6)
        fun scan(course: Course) {
            launch(Dispatchers.IO) {
                val complete = try {
                    val page = courseSlots.withPermit { api.activeList(course.courseId, course.classId) }
                    val details = page.items.filter { requestedAid == null || it.optString("id") == requestedAid }.map { item ->
                        async {
                            detailSlots.withPermit {
                                try {
                                    val detail = api.signDetail(item.getString("id"))
                                    if (detail.optInt("status", 1) == 1) {
                                        onFound(ActiveActivity(detail, resolveCourse(detail, course), item))
                                    }
                                    true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) { false }
                            }
                        }
                    }.awaitAll()
                    page.complete && details.all { it }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { false }
                onChecked(complete)
            }
        }
        if (filter.isEmpty()) {
            val catalog = api.catalog(forceCourses, ::scan)
            if (!catalog.complete || catalog.courses.isEmpty()) onChecked(catalog.complete)
        } else {
            val names = Settings.courseNames
            for (key in filter) {
                val parts = key.split(':')
                if (parts.size != 2 || parts.any { it.isBlank() || !it.all(Char::isDigit) }) onChecked(false)
                else scan(Course(parts[0], parts[1], names[key].orEmpty()))
            }
        }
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
        if (detail.optInt("status", 1) != 1) throw SignReadError("活动已结束或未开放，请重新检测", ended = true)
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
     *
     * 同一账号始终使用原会话。设备限制直接交给界面显示。
     *  - 人脸 `faceFail_<n>` → 带 `faceFailConfirmed=1` 重试一次；
     *  - `validate_xxx` / `checkFace_xxx` 里的 enc2 → 存进 [SignOptions]，重发时带回。
     */
    suspend fun signOneActivity(
        acc: Account,
        api: CxApi,
        act: ActiveActivity,
        opt: SignOptions,
        validate: String? = null
    ): Outcome {
        var faceRetries = 0
        var attempts = 0
        var last: SignOutcome? = null

        while (attempts < 4) {
            attempts++
            val raw = try {
                submitOnce(api, act, opt, validate)
            } catch (e: com.xxt.sign.net.CxSessionExpiredException) {
                return Outcome(
                    acc.id, acc.display,
                    "${act.title} ｜ 会话已失效（${e.message}），请重新登录该账号",
                    false, SignStatus.FAILED
                )
            }
            last = raw
            when (raw) {
                is SignOutcome.NeedFace -> {
                    raw.enc2?.let { opt.enc2 = it }
                    if (raw.failCode >= 0 && faceRetries < 1) {
                        faceRetries++
                        opt.faceFailConfirmed = 1
                        LogStore.add("[签到] ${act.title}：人脸失败(${raw.failCode})，带确认标记重试", true)
                        continue
                    }
                    break
                }

                is SignOutcome.NeedCaptcha -> {
                    raw.enc2?.let { opt.enc2 = it }
                    break
                }

                else -> break
            }
        }

        val r = last ?: return Outcome(acc.id, acc.display, "${act.title} ｜ 无结果", false, SignStatus.FAILED)
        return when (r) {
            is SignOutcome.Done -> {
                if (!r.alreadySigned) opt.faceObjectId?.let { AccountStore.rememberFaceIfPresent(acc.id, it) }
                Outcome(acc.id, acc.display, "${act.title} ｜ ${r.msg}", true, SignStatus.DONE)
            }

            is SignOutcome.NeedCaptcha ->
                Outcome(acc.id, acc.display, "${act.title} ｜ 服务端要求人机验证", false, SignStatus.NEED_CAPTCHA)

            is SignOutcome.NeedFace ->
                Outcome(acc.id, acc.display, "${act.title} ｜ ${r.reason}", false, SignStatus.NEED_FACE)

            is SignOutcome.NeedPhoto ->
                Outcome(acc.id, acc.display, "${act.title} ｜ ${r.msg}", false, SignStatus.NEED_PHOTO)

            is SignOutcome.Blocked ->
                Outcome(acc.id, acc.display, "${act.title} ｜ ${r.msg}", false, SignStatus.BLOCKED)

            is SignOutcome.Unknown ->
                Outcome(acc.id, acc.display, "${act.title} ｜ ${r.msg}", false, SignStatus.UNKNOWN)

            is SignOutcome.Failed ->
                Outcome(acc.id, acc.display, "${act.title} ｜ ${r.msg}", false, SignStatus.FAILED)
        }
    }

    /** 真正发一次请求；处理人脸上下文准备与回包判定 */
    private suspend fun submitOnce(
        api: CxApi,
        act: ActiveActivity,
        opt: SignOptions,
        validate: String?
    ): SignOutcome {
        val detail = act.detail
        val prefix = act.title
        val aid = act.aid

        val info = api.pptActiveInfo(aid)
        val needV = info.optInt("ifNeedVCode", 0)
        val needFace = info.optInt("openCheckFaceFlag", 0)
        val needAddr = info.optInt("ifopenAddress", 0)
        val prevent = info.optInt("openPreventCheatFlag", 0)
        val effectiveValidate = validate ?: opt.validate

        LogStore.add(
            "[诊断] $prefix aid=$aid ${if (act.isSignOut) "签退" else "签到"} " +
                "needVCode=$needV 防作弊=$prevent openFace=$needFace openAddress=$needAddr " +
                "signCode=${if (detail.optString("signCode").isBlank()) "无" else "有"} " +
                "validate=${if (effectiveValidate.isNullOrBlank()) "无" else "有"} " +
                "enc2=${if (opt.enc2.isNullOrBlank()) "无" else "有"}",
            true
        )

        val courseId = act.course.courseId.ifBlank { detail.optString("courseId") }
        val classId = act.course.classId.ifBlank {
            detail.optString("clazzId").ifBlank { detail.optString("classId") }
        }
        val opt2 = opt.withValidate(effectiveValidate)

        return try {
            api.signActivity(detail, courseId, classId, opt2, info)
        } finally {
            // QR / 人脸 / 验证码上下文都可能被 API 内部刷新，全部回写
            opt.enc = opt2.enc
            opt.rcode = opt2.rcode
            opt.encAt = opt2.encAt
            opt.enc2 = opt2.enc2
            opt.faceObjectId = opt2.faceObjectId
            opt.faceEnc = opt2.faceEnc
            opt.faceCode = opt2.faceCode
        }
    }

    suspend fun refreshAccount(acc: Account): Outcome {
        val (session, error) = sessionFor(acc, refreshProfile = true)
        if (session == null) return Outcome(acc.id, acc.display, error, false)
        val saved = AccountStore.get(acc.id)
        return when {
            saved == null || saved.uid != session.uid -> Outcome(acc.id, acc.display, "账号已变更，请重试", false)
            saved.status != Account.Status.VALID || saved.name != session.realName ->
                Outcome(acc.id, acc.display, "资料未能更新，请重试", false)
            saved.name.isBlank() -> Outcome(acc.id, saved.display, "登录有效，未读取到真实姓名", true)
            else -> Outcome(acc.id, saved.display, "登录有效（${saved.name}）", true)
        }
    }

    suspend fun checkAll(accounts: List<Account>): List<Outcome> =
        accounts.map { refreshAccount(it) }
}
