package com.xxt.sign.sign

import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.LocationHelper
import com.xxt.sign.net.SignReadError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.xxt.sign.core.Settings
import com.xxt.sign.core.SignTrace
import com.xxt.sign.net.Course
import com.xxt.sign.net.CxApi
import com.xxt.sign.net.QrPayload
import com.xxt.sign.net.SignOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 一次操作绑定一个活动和发起时勾选的全部账号。 */
object SignPlanner {

    /**
     * 这个活动还缺什么才能签。
     * 类型是活动自带的属性（otherId），所以该做的事完全能自动推导，
     * 不需要用户先选模式——只在真正缺东西时问一次。
     */
    enum class Requirement { NONE, QR_CODE, SIGN_CODE, LOCATION, PHOTO }

    /** 一个被检测到的、可签的活动，可能横跨多个账号 */
    data class Detected(
        val aid: String,
        val courseId: String,
        val classId: String,
        val courseName: String,
        val otherId: Int,
        val isSignOut: Boolean,
        val label: String,
        val accountIds: List<String>,
        val accountNames: List<String>,
        val detail: JSONObject,
        val fromPush: Boolean = false
    ) {
        val title: String get() = "$courseName · $label"
        val needsQr: Boolean get() = otherId == CxApi.TYPE_QRCODE
        val accountCount: Int get() = accountIds.size
        val ifPhoto: Int get() = detail.optInt("ifPhoto", detail.optInt("ifphoto", 0))

        fun matches(accounts: List<Account>): Boolean = accountIds.isNotEmpty() &&
            accounts.size == accountIds.size && accountIds.toSet() == accounts.map { it.id }.toSet()

        fun inScope(filter: Set<String>): Boolean = (fromPush && otherId < 0) || filter.isEmpty() || "$courseId:$classId" in filter

        val requirement: Requirement
            get() = when {
                otherId == CxApi.TYPE_QRCODE -> Requirement.QR_CODE

                otherId == CxApi.TYPE_GESTURE || otherId == CxApi.TYPE_CODE -> Requirement.SIGN_CODE

                otherId == CxApi.TYPE_LOCATION -> {
                    if (Settings.useCurrentLocation) Requirement.NONE
                    else if (CxApi.resolveRawLocation(Settings.latitude, Settings.longitude) == null) Requirement.LOCATION
                    else Requirement.NONE
                }

                otherId != CxApi.TYPE_QRCODE && otherId != CxApi.TYPE_GESTURE &&
                    otherId != CxApi.TYPE_CODE && otherId != CxApi.TYPE_LOCATION && ifPhoto == 1 -> Requirement.PHOTO

                else -> Requirement.NONE
            }
    }

    fun selectedAccounts(): List<Account> {
        val ids = Settings.signAccountIds
        return AccountStore.accounts.value.filter { ids.isEmpty() || it.id in ids }
    }

    data class Detection(val task: Detected?, val checked: Int, val failed: Int, val timedOut: Boolean)

    // 同步 OkHttp 请求不会随协程自动退出。只取消本轮查询的请求，包含刚好在取消后发起的请求。
    private class QueryCalls : okhttp3.EventListener() {
        private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
        @Volatile private var stopped = false
        override fun callStart(call: okhttp3.Call) {
            calls.add(call)
            if (stopped) call.cancel()
        }
        override fun callEnd(call: okhttp3.Call) { calls.remove(call) }
        override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) { calls.remove(call) }
        fun stop() {
            stopped = true
            calls.forEach { it.cancel() }
        }
    }

    suspend fun detect(
        accounts: List<Account>, filter: Set<String>, forceCourses: Boolean = false, requestedAid: String? = null
    ): Detection = coroutineScope {
        val calls = QueryCalls()
        val result = CompletableDeferred<Detected?>()
        val checked = AtomicInteger()
        val failed = AtomicInteger()
        // 由本轮 finally 独占和取消任务，避免同步 DNS 等待拖住已命中或超时的界面。
        // 工作线程只发布到本轮的 result，不能持有页面或触发提交。
        val workers = CoroutineScope(Dispatchers.IO).launch {
            accounts.forEach { acc ->
                launch account@{
                    try {
                        val (session, err) = SignEngine.sessionFor(acc, calls)
                        if (session == null) {
                            failed.incrementAndGet()
                            LogStore.add("[检测] ${SignTrace.maskAccount(acc.display)} 无法准备账号：${if (err.contains("网络")) "网络不可用" else "请检查登录状态"}", false)
                            return@account
                        }
                        SignEngine.scanActive(CxApi(session), filter, forceCourses, requestedAid, onFound = { act ->
                            val course = act.course
                            result.complete(Detected(
                                act.aid, course.courseId, course.classId,
                                course.name.ifBlank { Settings.courseNames["${course.courseId}:${course.classId}"] ?: "未知课程" },
                                act.otherId, act.isSignOut, act.label,
                                accounts.map { it.id }, accounts.map { it.display }, act.detail
                            ))
                        }, onChecked = { complete ->
                            if (complete) checked.incrementAndGet() else failed.incrementAndGet()
                        })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed.incrementAndGet()
                        LogStore.add("[检测] ${SignTrace.maskAccount(acc.display)} 查询失败（${e.javaClass.simpleName}）", false)
                    }
                }
            }
        }
        workers.invokeOnCompletion { result.complete(null) }
        try {
            withTimeoutOrNull(30_000L) {
                Detection(result.await(), checked.get(), failed.get(), timedOut = false)
            } ?: Detection(null, checked.get(), failed.get(), timedOut = true)
        } finally {
            result.cancel()
            workers.cancel()
            calls.stop()
        }
    }

    fun summary(results: List<SignEngine.Outcome>): String {
        val counts = results.groupingBy { it.status }.eachCount()
        val rest = counts.filterKeys { it != SignEngine.SignStatus.DONE }.map { (state, count) -> "${state.label} $count" }
        return (listOf("成功 ${results.count { it.ok }}/${results.size}") + rest).joinToString(" · ")
    }

    /** 每个账号独立发起请求，只有人工步骤排队。结果按完成顺序显示。 */
    suspend fun execute(
        target: Detected,
        accounts: List<Account>,
        qr: QrPayload? = null,
        scannedAt: Long = 0L,
        signCode: String? = null,
        onProgress: (String) -> Unit = {},
        onResult: (SignEngine.Outcome) -> Unit = {},
        askHuman: (suspend (SignFlow.CaptchaPrompt) -> String?)? = null,
        askPhoto: (suspend (SignFlow.ImagePrompt) -> ByteArray?)? = null,
        askFace: (suspend (SignFlow.ImagePrompt) -> ByteArray?)? = null
    ): List<SignEngine.Outcome> {
        require(target.otherId >= 0) { "该推送需先重新检测" }
        require(target.matches(accounts)) { "勾选账号已改变，请重新检测" }
        require(target.inScope(Settings.courseFilter)) { "课堂范围已改变，请重新检测" }
        val encAt = scannedAt.takeIf { it > 0 } ?: android.os.SystemClock.elapsedRealtime()
        val prompts = Mutex()
        return coroutineScope {
            // 没有位置要求时不启动定位。本轮共享同一个成功或失败结果，下一轮重新获取。
            val location = lazy {
                async {
                    try {
                        LocationHelper.currentBd09(com.xxt.sign.App.ctx)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { null }
                }
            }
            accounts.map { acc ->
                async {
                    val result = try {
                        val (session, error) = SignEngine.prepareSignAccount(acc)
                        if (session == null) {
                            fail(acc, target, error)
                        } else {
                            val api = CxApi(session) { location.value.await() }
                            val course = Course(target.courseId, target.classId, target.courseName)
                            val act = coroutineScope {
                                val info = async { api.pptActiveInfo(target.aid) }
                                val fresh = SignEngine.activityByAid(api, target.aid, course)
                                info.await()
                                fresh
                            }
                            if (act.otherId != target.otherId ||
                                (act.detail.has("activeType") && act.isSignOut != target.isSignOut) ||
                                (target.courseId.isNotBlank() && act.course.courseId != target.courseId) ||
                                (target.classId.isNotBlank() && act.course.classId != target.classId)) {
                                throw SignReadError("活动类型或课堂发生变化，请重新检测")
                            }
                            if (act.course.classId.isBlank() || act.course.courseId.isBlank()) {
                                throw SignReadError("课堂信息缺失，请重新检测")
                            }
                            currentCoroutineContext().ensureActive()
                            if (AccountStore.get(acc.id) == null) throw SignReadError("账号已移除")
                            val opt = SignOptions(
                                enc = qr?.enc?.takeIf { it.isNotBlank() }, rcode = qr?.raw,
                                signCode = signCode?.takeIf { it.isNotBlank() }, aid = target.aid,
                                appType = if (qr != null) CxApi.APP_TYPE_SCAN else CxApi.APP_TYPE_COURSE,
                                encAt = if (qr != null) encAt else 0L
                            )
                            val first = SignEngine.signOneActivity(acc, api, act, opt)
                            if (!SignFlow.needsInput(first.status)) first else
                                finishPending(PendingSign(acc, api, act, opt, first), target, prompts,
                                    onProgress, askHuman, askPhoto, askFace)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SignReadError) {
                        if (e.ended) SignEngine.Outcome(acc.id, acc.display, "${target.title} ｜ ${e.message}", false,
                            SignEngine.SignStatus.NO_ACTIVITY)
                        else fail(acc, target, e.message ?: "活动信息读取失败")
                    } catch (e: java.io.IOException) {
                        fail(acc, target, "网络请求失败，请检查网络后重试")
                    } catch (e: Exception) {
                        fail(acc, target, "签到未完成（${e.javaClass.simpleName}），请检查后重试")
                    }
                    currentCoroutineContext().ensureActive()
                    onResult(result)
                    LogStore.add("[签到] ${SignTrace.maskAccount(result.title)} ${result.status}", result.ok)
                    result
                }
            }.awaitAll()
        }
    }

    private suspend fun finishPending(
        p: PendingSign,
        target: Detected,
        inputLock: Mutex,
        onProgress: (String) -> Unit,
        askHuman: (suspend (SignFlow.CaptchaPrompt) -> String?)?,
        askPhoto: (suspend (SignFlow.ImagePrompt) -> ByteArray?)?,
        askFace: (suspend (SignFlow.ImagePrompt) -> ByteArray?)?
    ): SignEngine.Outcome {
        var outcome = p.first
        val prompts = SignFlow.Prompts()
        while (SignFlow.needsInput(outcome.status)) {
            if (AccountStore.get(p.acc.id) == null) return fail(p.acc, target, "账号已移除")
            val status = outcome.status
            if (status == SignEngine.SignStatus.NEED_FACE) Settings.clearFaceObjectId(p.acc.id)
            if (!prompts.begin(status)) {
                val reason = when (status) {
                    SignEngine.SignStatus.NEED_CAPTCHA -> "滑块完成后仍要求验证"
                    SignEngine.SignStatus.NEED_PHOTO -> "上传后仍要求拍照"
                    else -> "人脸验证未通过"
                }
                return needsHuman(p.acc, target, reason)
            }
            val validation = if (status == SignEngine.SignStatus.NEED_CAPTCHA) {
                if (askHuman == null) return needsHuman(p.acc, target, "服务端要求人机验证")
                val prompt = SignFlow.CaptchaPrompt(p.acc.id, p.acc.display, target.title, target.aid, "服务端要求人机验证")
                inputLock.withLock {
                    onProgress("${prompt.title} 需要人机验证，请滑动拼图")
                    HumanCaptcha.ask(prompt, askHuman)?.takeIf { it.isNotBlank() }
                } ?: return cancelled(p.acc, target, "人机验证已取消或超时")
            } else {
                val face = status == SignEngine.SignStatus.NEED_FACE
                val what = if (face) "人脸照片" else "签到照片"
                val picker = (if (face) askFace else askPhoto) ?: return needsHuman(p.acc, target, "需要$what")
                val prompt = SignFlow.ImagePrompt(p.acc.id, p.acc.display, target.title, target.aid,
                    outcome.detail.substringAfter("｜").trim(), forFace = face)
                val bytes = inputLock.withLock {
                    onProgress("${prompt.title} 请选择$what")
                    picker(prompt)
                } ?: return cancelled(p.acc, target, "已取消或未完成$what 选择")
                if (AccountStore.get(p.acc.id) == null) return fail(p.acc, target, "账号已移除")
                val objectId = p.api.uploadImage(bytes) ?: return fail(p.acc, target, "${what}上传失败")
                if (face) {
                    p.opt.faceObjectId = objectId
                    p.opt.faceEnc = null
                    p.opt.faceCode = null
                    p.opt.faceFailConfirmed = 0
                } else {
                    p.opt.photoObjectId = objectId
                }
                null
            }
            if (AccountStore.get(p.acc.id) == null) return fail(p.acc, target, "账号已移除")
            currentCoroutineContext().ensureActive()
            outcome = SignEngine.signOneActivity(p.acc, p.api, p.act, p.opt, validation)
        }
        return outcome
    }

    private class PendingSign(
        val acc: Account,
        val api: CxApi,
        val act: SignEngine.ActiveActivity,
        val opt: SignOptions,
        val first: SignEngine.Outcome
    )

    private fun needsHuman(acc: Account, target: Detected, why: String) = SignEngine.Outcome(
        acc.id, acc.display, "${target.title} ｜ $why，未签上（需人工）", false,
        SignEngine.SignStatus.NEED_HUMAN
    )

    private fun cancelled(acc: Account, target: Detected, msg: String) = SignEngine.Outcome(
        acc.id, acc.display, "${target.title} ｜ $msg", false, SignEngine.SignStatus.CANCELLED
    )

    private fun fail(acc: Account, target: Detected, msg: String) = SignEngine.Outcome(
        acc.id, acc.display, "${target.title} ｜ $msg", false, SignEngine.SignStatus.FAILED
    )


}
