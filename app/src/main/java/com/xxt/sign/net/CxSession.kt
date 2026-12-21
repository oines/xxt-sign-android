package com.xxt.sign.net

import com.xxt.sign.core.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.xxt.sign.sign.SessionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * 一个账号的登录态。负责：
 *  - 从已保存的 Cookie 恢复会话
 *  - 会话失效时重新登录（密码登录 / 短信验证码登录）
 *  - 把最新 Cookie 写回 Account
 */
class CxSession(val account: Account, queryListener: okhttp3.EventListener? = null) {

    val jar = CxCookieJar().apply { restore(account.cookies) }

    /** 这个账号专属的 UA（含自己的 schild 与机型） */
    val userAgent: String = Http.buildUa(
        account.deviceModel.ifBlank { "Pixel 5" },
        account.schild.ifBlank { "1" }
    )

    /** 该账号的 HTTP 客户端：带自己的 Cookie 与 UA */
    private fun queryClient(base: OkHttpClient, listener: okhttp3.EventListener?): OkHttpClient =
        if (listener == null) base else base.newBuilder().eventListener(listener)
            .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()

    val client: OkHttpClient = queryClient(Http.withJar(jar, userAgent), queryListener)

    /**
     * 对应 H5 页原生桥 `CLIENT_DEVICE_FLAG` 的 flagInfo，提交签到时作为 `deviceCode` 发出去。
     * 页面会先 `trim()` 再抹掉 `?` `&`；这里用同一账号固定的设备标识，保证前后说法一致。
     */
    val deviceCode: String
        get() = account.schild.trim().replace("?", "").replace("&", "")

    /**
     * 刷课用的桌面 UA 客户端：与 [client] 共享同一个 CookieJar，
     * 但请求 mooc1 / mooc2-ans 的网页接口时用 PC 浏览器身份。
     */
    val pcClient: OkHttpClient = queryClient(Http.withJar(jar, Http.DESKTOP_UA, Http.PC_HEADERS), queryListener)

    var uid: String = account.uid
        private set
    var realName: String = account.name
        private set
    var schoolId: String = account.schoolId
        private set

    private fun persist() {
        account.cookies = jar.dump()
        account.uid = uid
        account.name = realName
        account.schoolId = schoolId
    }

    fun hasCookies(): Boolean = account.cookies.isNotBlank()

    enum class Probe { VALID, EXPIRED, UNAVAILABLE }

    /** 一次读取同时校验登录状态并提取个人资料。 */
    private suspend fun probe(accountPage: Boolean): Probe = withContext(Dispatchers.IO) {
        try {
            val response = client.get(if (accountPage) URL_ACCOUNT_MANAGE else PROBE_URL)
            currentCoroutineContext().ensureActive()
            val body = response.body
            when {
                response.code == 401 -> Probe.EXPIRED
                response.code !in 200..299 || body.isBlank() -> Probe.UNAVAILABLE
                looksLoggedOut(body) -> Probe.EXPIRED
                accountPage -> {
                    val name = LoginProfile.fromHtml(body)
                    if (name != null) realName = name
                    if (body.contains("messageName")) Probe.VALID else Probe.UNAVAILABLE
                }
                body.contains("course") || body.contains("课程") || body.contains("folder") -> Probe.VALID
                else -> Probe.UNAVAILABLE
            }
        } catch (_: java.io.IOException) {
            Probe.UNAVAILABLE
        }
    }

    suspend fun checkSession(): Boolean = sessionState() == Probe.VALID

    suspend fun sessionState(refreshProfile: Boolean = false): Probe {
        if (!hasCookies() && jar.all().isEmpty()) return Probe.EXPIRED
        val primary = probe(true)
        val result = if (primary == Probe.VALID) primary else {
            currentCoroutineContext().ensureActive()
            val secondary = probe(false)
            if (secondary == Probe.UNAVAILABLE) primary else secondary
        }
        if (result != Probe.VALID) return result
        val currentUid = jar.value("_uid")
        if (currentUid.isNotBlank() && uid.isNotBlank() && currentUid != uid) return Probe.EXPIRED
        if (uid.isBlank()) uid = currentUid
        if (schoolId.isBlank()) schoolId = jar.value("fid")
        if (refreshProfile && realName.isBlank()) readHomeName()
        currentCoroutineContext().ensureActive()
        if (uid.isBlank() || uid == "0") return Probe.UNAVAILABLE
        account.status = Account.Status.VALID
        account.lastError = ""
        account.uid = uid
        account.name = realName
        account.schoolId = schoolId
        return Probe.VALID
    }

    private suspend fun readHomeName() = withContext(Dispatchers.IO) {
        try {
            val page = client.get(URL_SELF_HOME)
            if (page.ok && !looksLoggedOut(page.body) && realName.isBlank()) {
                LoginProfile.fromHtml(page.body)?.let { realName = it }
            }
        } catch (_: java.io.IOException) {
            // 个人资料缺失不代表登录失败。
        }
    }


    /**
     * 拉取环信 IM 登录凭据（`userLogin4Uname.do` → `msg.accountInfo.imAccount`）。
     *
     * 旧接口 `im.chaoxing.com/webim/me` 已下线，直连环信必须从这里取加密口令再 DES 解密。
     * 返回的明文口令只在内存里交给 SDK 登录，不落盘、不写日志。
     */
    suspend fun fetchImCredentials(): com.xxt.sign.sign.ImCredentials? = withContext(Dispatchers.IO) {
        runCatching {
            val r = client.get(URL_USER_LOGIN_UNAME)
            com.xxt.sign.sign.ImSignParser.parseUserLoginCredentials(
                r.body,
                uid.ifBlank { jar.value("_uid") }
            )
        }.getOrNull()
    }

    /** 登录页 / 登录表单的特征 */
    private fun looksLoggedOut(body: String): Boolean =
        body.contains("请输入手机号") ||
            body.contains("忘记密码") ||
            body.contains("fanyalogin") ||
            body.contains("passport2.chaoxing.com/mlogin") ||
            body.contains("passport2.chaoxing.com/login")

    // ------------------------------------------------------------ 密码登录

    /** 密码登录。返回空串表示成功，否则为错误信息。 */
    suspend fun login(): String = withContext(Dispatchers.IO) {
        if (account.authType != Account.AUTH_PWD) return@withContext SessionGate.reloginMessage(account.authType)
        if (account.password.isBlank()) return@withContext "请重新输入密码"
        try {
            client.get(URL_MLOGIN)
            currentCoroutineContext().ensureActive()
            val err = tryFanYaLogin()
            if (err.isNotEmpty()) return@withContext err
            finalizeLogin()
        } catch (e: CancellationException) {
            throw e
        } catch (_: java.io.IOException) {
            "网络异常，暂时无法确认登录状态"
        } catch (_: Exception) {
            "登录响应异常，请重试"
        }
    }

    /** 使用现有表单登录流程；密码不再放入请求 URL。 */
    private fun tryFanYaLogin(validate: String = ""): String {
        val r = client.postForm(
            "https://passport2.chaoxing.com/fanyalogin",
            mapOf(
                "uname" to CxCrypto.aesEncryptBase64(account.phone),
                "password" to CxCrypto.aesEncryptBase64(account.password),
                "fid" to "-1",
                "t" to "true",
                "refer" to REFER_ENCODED,
                "forbidotherlogin" to "0",
                "validate" to validate,
                "doubleFactorLogin" to "0",
                "independentId" to "0"
            ),
            mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to URL_MLOGIN,
                "Origin" to "https://passport2.chaoxing.com"
            )
        )
        val j = runCatching { JSONObject(r.body) }.getOrNull()
        if (r.code in 200..299 && j != null && j.optBoolean("status")) {
            LoginProfile.fromJson(j)?.let { realName = it }
            return ""
        }
        val msg = j?.optString("msg").orEmpty().ifBlank { j?.optString("message").orEmpty() }
        return msg.ifBlank { "密码登录失败，请检查账号和密码" }
    }

    // -------------------------------------------------------- 短信验证码登录

    /**
     * 发送短信验证码。返回空串表示已发出。
     * 不记录短信接口响应或手机号。
     */
    suspend fun sendSmsCode(validate: String = ""): String = withContext(Dispatchers.IO) {
        try {
            val phone = account.phone
            // 必须先访问登录页拿到 Cookie，否则 phonecode 直接 403
            runCatching { client.get(URL_MLOGIN) }
            val hdrs = mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to URL_MLOGIN,
                "Origin" to "https://passport2.chaoxing.com"
            )

            val limited = runCatching {
                client.postForm(
                    "https://passport2.chaoxing.com/num/booleanCode?key=${enc(phone)}&type=1",
                    emptyMap(),
                    hdrs
                ).body.trim()
            }.getOrDefault("")
            if (limited.contains("alert")) return@withContext "发送失败：超出今日短信发送上限"
            currentCoroutineContext().ensureActive()
            val url = "https://passport2.chaoxing.com/num/phonecode" +
                "?phone=${enc(phone)}&code=&type=1&needcode=true&countrycode=86" +
                "&validate=${enc(validate)}&fid=-1"
            val r = client.get(url, hdrs)
            val body = r.body

            val j = runCatching { JSONObject(body) }.getOrNull()
                ?: return@withContext "发送失败：HTTP ${r.code}"
            if (r.code in 200..299 && j.optBoolean("result")) "" else {
                val msg = j.optString("msg").ifBlank { "验证码发送失败" }
                // 普通短信错误不打开图形验证。
                if (requiresCaptcha(msg)) "需要人机验证：$msg" else msg
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "短信发送请求失败，请检查网络后重试"
        }
    }

    /**
     * 用短信验证码登录。
     * 注意：verCode 要做 AES 加密，再做一次 URL 编码（表单编码后是双重编码）。
     */
    suspend fun loginBySmsCode(code: String, validate: String = ""): String = withContext(Dispatchers.IO) {
        try {
            client.get(URL_MLOGIN)
            currentCoroutineContext().ensureActive()
            val verCode = enc(CxCrypto.aesEncryptBase64(code))
            val r = client.postForm(
                "https://passport2.chaoxing.com/fanyaloginbycode",
                mapOf(
                    "fid" to "-1",
                    "uname" to account.phone,
                    "verCode" to verCode,
                    "refer" to REFER_ENCODED,
                    "doubleFactorLogin" to "0",
                    "independentNameId" to ""
                ),
                mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Referer" to URL_MLOGIN,
                    "Origin" to "https://passport2.chaoxing.com"
                )
            )
            val j = runCatching { JSONObject(r.body) }.getOrNull()
                ?: return@withContext "登录失败：返回异常（${r.code}）"

            if (r.code !in 200..299 || !j.optBoolean("status")) {
                val msg = j.optString("msg").orEmpty()
                val tip = when {
                    j.optInt("type", 0) == 1 -> "该手机号尚未注册学习通"
                    msg.isNotBlank() -> msg
                    else -> "验证码登录失败（验证码可能已过期）"
                }
                return@withContext tip
            }
            LoginProfile.fromJson(j)?.let { realName = it }
            finalizeLogin()
        } catch (e: CancellationException) {
            throw e
        } catch (_: java.io.IOException) {
            "网络异常，暂时无法确认登录状态"
        } catch (_: Exception) {
            "验证码登录响应异常，请重试"
        }
    }

    // -------------------------------------------------------------- 收尾

    /** 只有本人确认完成网页认证后调用。 */
    suspend fun adoptCookies(): Boolean = finalizeLogin(openHome = false).isEmpty()

    private suspend fun finalizeLogin(openHome: Boolean = true): String {
        currentCoroutineContext().ensureActive()
        val expectedUid = account.uid
        if (openHome) readHomeName()
        when (sessionState(refreshProfile = !openHome)) {
            Probe.EXPIRED -> return "登录未生效，请重新登录"
            Probe.UNAVAILABLE -> return "暂时无法确认登录状态，请检查网络后重试"
            Probe.VALID -> Unit
        }
        if (expectedUid.isNotBlank() && expectedUid != uid) return "登录身份已变化，请重新登录"
        account.lastLoginAt = System.currentTimeMillis()
        persist()
        return ""
    }

    companion object {
        private const val URL_MLOGIN =
            "https://passport2.chaoxing.com/mlogin?fid=&newversion=true&refer=http%3A%2F%2Fi.chaoxing.com"
        private const val URL_SELF_HOME = "https://i.chaoxing.com/base"
        private const val URL_ACCOUNT_MANAGE = "https://passport2.chaoxing.com/mooc/accountManage"

        /** 环信 IM 凭据接口（im.chaoxing.com 下线后改走这里） */
        private const val URL_USER_LOGIN_UNAME = "https://sso.chaoxing.com/apis/login/userLogin4Uname.do"

        /** 会话探测页：业务页，未登录会被踢到 passport */
        private const val PROBE_URL = "https://mooc2-ans.chaoxing.com/mooc2-ans/visit/interaction"
        private const val REFER_ENCODED = "http%3A%2F%2Fi.chaoxing.com"

        fun requiresCaptcha(message: String): Boolean =
            Regex("人机验证|图形验证|图像验证|滑块|点选验证|验证串|captcha", RegexOption.IGNORE_CASE)
                .containsMatchIn(message)

        /** 官方滑块/点选验证码的 captchaId（登录场景） */
        const val CAPTCHA_ID = "GcXX5vewqE7DezKGlyvleKCnkTglvGpL"
        const val CAPTCHA_SDK = "https://captcha.chaoxing.com/load.min.js"
    }
}
