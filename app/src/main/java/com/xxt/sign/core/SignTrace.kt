package com.xxt.sign.core

import android.content.Context
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 签到链路真实 HTTP 请求/响应落盘器（debug / release 所有包均生效）。
 *
 * 目的：排查「签到环境异常」等服务端回包问题时，活动一旦结束服务端就不再下发
 * 进行中签到的 `preSign` 页面与脚本；把签到关键步骤的真实请求参数与响应直接落盘，
 * 通过 ADB 即可随时读取完整现场，不用靠猜。
 *
 * 落盘目录：优先使用应用专属外部目录 `getExternalFilesDir("sign_trace")`
 * （`/sdcard/Android/data/<package>/files/sign_trace/`），无需存储权限、无需 root、
 * 无需 `run-as`，release 与 debug 包都能直接 `adb pull` / `adb shell cat`；
 * 外部存储不可用时退回 `filesDir/sign_trace`。
 *
 * 隐私/凭据约束：
 *  - 绝不记录 `Cookie` / `Set-Cookie` / `Authorization` 的明文值，只记录 Cookie 键名；
 *  - 单文件上限 [MAX_TRACE_BYTES]，超限轮转保留 1 代 `.1`；
 *  - `preSign` 完整 HTML 单独写 `last_presign.html`（轮转保留 1 代 `last_presign.1.html`）。
 */
object SignTrace {

    private const val DIR_NAME = "sign_trace"
    private const val TRACE_FILE = "sign_trace.jsonl"
    private const val TRACE_BACKUP = "sign_trace.jsonl.1"
    private const val PRESIGN_HTML_FILE = "last_presign.html"
    private const val PRESIGN_HTML_BACKUP = "last_presign.1.html"

    private const val MAX_TRACE_BYTES = 2L * 1024 * 1024
    private const val MAX_INLINE_BODY_CHARS = 16_384
    private const val MAX_HTML_PREVIEW_CHARS = 400
    private const val MAX_HTML_FILE_CHARS = 512 * 1024

    private val SENSITIVE_HEADERS = setOf("cookie", "authorization", "proxy-authorization")

    private val writeLock = Any()
    private val tsFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var traceDir: File? = null

    /** 在 Application.onCreate 里调用一次 */
    fun init(ctx: Context) {
        val dir = runCatching { ctx.getExternalFilesDir(DIR_NAME) }.getOrNull()
            ?: File(ctx.filesDir, DIR_NAME)
        synchronized(writeLock) {
            runCatching { dir.mkdirs() }
            traceDir = dir
        }
    }

    /** 仅供单元测试注入临时目录 */
    internal fun initForTest(dir: File?) {
        synchronized(writeLock) {
            dir?.let { runCatching { it.mkdirs() } }
            traceDir = dir
        }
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

    /** 过滤敏感请求头，防止把 Cookie / Authorization 明文写进磁盘 */
    fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.lowercase(Locale.US) !in SENSITIVE_HEADERS }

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
        val now = System.currentTimeMillis()
        synchronized(writeLock) {
            runCatching {
                if (!dir.exists()) dir.mkdirs()

                var htmlFileName: String? = null
                if (saveHtml && !body.isNullOrEmpty()) {
                    val target = File(dir, PRESIGN_HTML_FILE)
                    val backup = File(dir, PRESIGN_HTML_BACKUP)
                    if (target.exists()) {
                        runCatching { backup.delete() }
                        runCatching { target.renameTo(backup) }
                    }
                    val htmlToSave = if (body.length > MAX_HTML_FILE_CHARS) {
                        body.substring(0, MAX_HTML_FILE_CHARS)
                    } else {
                        body
                    }
                    target.writeText(htmlToSave, Charsets.UTF_8)
                    htmlFileName = PRESIGN_HTML_FILE
                }

                val obj = JSONObject().apply {
                    put("ts", tsFmt.format(Date(now)))
                    put("at", now)
                    put("step", step)
                    put("account", account)
                    if (aid.isNotBlank()) put("aid", aid)
                    put("method", method)
                    put("url", url)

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
                            form.forEach { (k, v) -> put(k, v) }
                        })
                    }

                    put("code", code)
                    if (finalUrl.isNotBlank() && finalUrl != url) put("finalUrl", finalUrl)
                    put("durationMs", durationMs)

                    val contentType = responseHeaders?.get("Content-Type").orEmpty()
                    if (contentType.isNotBlank()) put("contentType", contentType)

                    val setCookies = extractSetCookieNames(responseHeaders)
                    if (setCookies.isNotEmpty()) put("setCookieNames", JSONArray(setCookies))

                    if (body != null) {
                        put("bodyLen", body.length)
                        if (saveHtml) {
                            if (htmlFileName != null) put("htmlFile", htmlFileName)
                            if (!statusContent.isNullOrBlank()) put("statusContent", statusContent)
                            val preview = body.trim().replace(Regex("\\s+"), " ").take(MAX_HTML_PREVIEW_CHARS)
                            if (preview.isNotEmpty()) put("bodyPreview", preview)
                        } else {
                            if (body.length > MAX_INLINE_BODY_CHARS) {
                                put("body", body.substring(0, MAX_INLINE_BODY_CHARS))
                                put("bodyTruncated", true)
                            } else {
                                put("body", body)
                            }
                        }
                    }

                    if (!error.isNullOrBlank()) put("error", error)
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
