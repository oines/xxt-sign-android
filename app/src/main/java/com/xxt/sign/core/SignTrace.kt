package com.xxt.sign.core

import android.content.Context
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 签到请求摘要，默认关闭。原始响应和页面可能包含身份、照片或验证数据，禁止落盘。 */
object SignTrace {

    private const val DIR_NAME = "sign_trace"
    private const val TRACE_FILE = "sign_trace.jsonl"
    private const val TRACE_BACKUP = "sign_trace.jsonl.1"
    private const val PRESIGN_HTML_FILE = "last_presign.html"
    private const val PRESIGN_HTML_BACKUP = "last_presign.1.html"

    private const val MAX_TRACE_BYTES = 2L * 1024 * 1024
    private val writeLock = Any()
    private val tsFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var traceDir: File? = null

    /** 抓包开关：默认关，日志页可临时打开。关着时 record() 直接返回，不产生任何 IO */
    @Volatile
    private var enabled: Boolean = false

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    /** 在 Application.onCreate 里调用一次（要在 Settings.init 之后，开关存在 Settings 里） */
    fun init(ctx: Context) {
        val dir = runCatching { ctx.getExternalFilesDir(DIR_NAME) }.getOrNull()
            ?: File(ctx.filesDir, DIR_NAME)
        synchronized(writeLock) {
            runCatching { dir.mkdirs() }
            traceDir = dir
        }
        enabled = runCatching { Settings.signTraceEnabled }.getOrDefault(false)
    }

    /** 仅供单元测试注入临时目录 */
    internal fun initForTest(dir: File?) {
        synchronized(writeLock) {
            dir?.let { runCatching { it.mkdirs() } }
            traceDir = dir
        }
        enabled = dir != null
    }

    fun dirPath(): String = traceDir?.absolutePath.orEmpty()
    fun traceFilePath(): String = traceDir?.let { File(it, TRACE_FILE).absolutePath }.orEmpty()
    fun lastPreSignHtmlPath(): String = traceDir?.let { File(it, PRESIGN_HTML_FILE).absolutePath }.orEmpty()

    fun clear() {
        val dir = traceDir ?: return
        synchronized(writeLock) {
            listOf(TRACE_FILE, TRACE_BACKUP, PRESIGN_HTML_FILE, PRESIGN_HTML_BACKUP).forEach { name ->
                runCatching { File(dir, name).delete() }
            }
        }
    }

    /** 只记录受控的元数据。查询串、跳转地址、User-Agent 和 Referer 都可能包含身份字段。 */
    private fun endpoint(raw: String): String = runCatching {
        val uri = java.net.URI(raw)
        val host = uri.host ?: return@runCatching MASK
        val path = uri.path.orEmpty()
        if (host == "mobilelearn.chaoxing.com" || host == "pan-yz.chaoxing.com") {
            "${uri.scheme}://$host$path"
        } else MASK
    }.getOrDefault(MASK)

    private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.equals("Referer", true) }.mapValues { endpoint(it.value) }

    private val PUBLIC_FORM_KEYS = setOf("activeid", "courseid", "apptype")
    internal fun sanitizeForm(form: Map<String, String>): Map<String, String> =
        form.mapValues { (key, value) ->
            if (key.lowercase(Locale.US) in PUBLIC_FORM_KEYS && value.all(Char::isDigit)) value else MASK
        }

    private const val MASK = "***"

    /**
     * 账号显示名打码：手机号保留前 3 后 4，姓名只留首字。
     * 落盘文件里不该出现完整手机号 / 姓名。
     */
    fun maskAccount(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        return if (s.length >= 7 && s.all { it.isDigit() }) {
            s.take(3) + "****" + s.takeLast(4)
        } else {
            s.take(1) + MASK
        }
    }

    /** 只提取响应 Set-Cookie 的键名，丢弃值与属性 */
    fun extractSetCookieNames(headers: Headers?): List<String> {
        if (headers == null) return emptyList()
        return headers.values("Set-Cookie")
            .mapNotNull { raw ->
                val name = raw.substringBefore(';').substringBefore('=').trim()
                name.takeIf { it.isNotEmpty() }
            }
            .distinct()
            .sorted()
    }

    /**
     * 记录一次签到链路 HTTP 交互。任何 IO 异常都静默吞掉，绝不影响签到主流程。
     */
    fun record(
        step: String,
        account: String,
        aid: String,
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookieNames: List<String> = emptyList(),
        form: Map<String, String>? = null,
        code: Int = -1,
        finalUrl: String = "",
        durationMs: Long = 0L,
        responseHeaders: Headers? = null,
        body: String? = null,
        saveHtml: Boolean = false,
        statusContent: String? = null,
        error: String? = null
    ) {
        val dir = traceDir ?: return
        if (!enabled) return
        val now = System.currentTimeMillis()
        synchronized(writeLock) {
            runCatching {
                if (!dir.exists()) dir.mkdirs()

                val obj = JSONObject().apply {
                    put("ts", tsFmt.format(Date(now)))
                    put("at", now)
                    put("step", step)
                    put("account", maskAccount(account))
                    if (aid.isNotBlank()) put("aid", aid)
                    put("method", method)
                    put("url", endpoint(url))

                    val safeHeaders = sanitizeHeaders(headers)
                    if (safeHeaders.isNotEmpty()) {
                        put("headers", JSONObject().apply {
                            safeHeaders.forEach { (k, v) -> put(k, v) }
                        })
                    }
                    if (cookieNames.isNotEmpty()) {
                        put("cookieNames", JSONArray(cookieNames.distinct().sorted()))
                    }
                    if (!form.isNullOrEmpty()) {
                        put("form", JSONObject().apply {
                            sanitizeForm(form).forEach { (k, v) -> put(k, v) }
                        })
                    }

                    put("code", code)
                    if (finalUrl.isNotBlank() && finalUrl != url) put("finalUrl", endpoint(finalUrl))
                    put("durationMs", durationMs)

                    val contentType = responseHeaders?.get("Content-Type").orEmpty()
                    if (contentType.isNotBlank()) put("contentType", contentType.substringBefore(';'))

                    val setCookies = extractSetCookieNames(responseHeaders)
                    if (setCookies.isNotEmpty()) put("setCookieNames", JSONArray(setCookies))

                    if (body != null) put("bodyLen", body.length)
                    if (saveHtml) put("hasStatus", !statusContent.isNullOrBlank())
                    if (!error.isNullOrBlank()) put("error", true)
                }

                val traceFile = File(dir, TRACE_FILE)
                if (traceFile.length() > MAX_TRACE_BYTES) {
                    val old = File(dir, TRACE_BACKUP)
                    runCatching { old.delete() }
                    runCatching { traceFile.renameTo(old) }
                }
                traceFile.appendText(obj.toString() + "\n", Charsets.UTF_8)
            }
        }
    }
}
