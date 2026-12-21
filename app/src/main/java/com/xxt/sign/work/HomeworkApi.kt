package com.xxt.sign.work

import com.xxt.sign.net.CxSession
import com.xxt.sign.net.get
import com.xxt.sign.net.postForm
import com.xxt.sign.study.RequestLimiter
import kotlinx.coroutines.Dispatchers
import com.xxt.sign.net.exec
import okhttp3.FormBody
import okhttp3.Request
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup

/** task-work 状态页的解析结果：拿到作答入口，或一句失败原因 */
data class HomeworkResolve(
    val doHomeWorkUrl: String?,
    val message: String = "",
    /** 已完成作业的分数（可能为空） */
    val score: String = "",
    /** 是否还能重做 */
    val redoable: Boolean = false,
    /** 继续作答或重做时，状态页提供的作答记录编号。 */
    val answerId: String = "",
    val types: HomeworkTypes? = null,
    val readable: Boolean = false
)

/** 暂存 / 交卷的返回 */
data class HomeworkSubmit(
    val ok: Boolean,
    val message: String,
    val answerId: String = "",
    val uncertain: Boolean = false
)

/**
 * 「作业」的网络层。
 *
 * 全部走 [CxSession.pcClient]（桌面 UA），和刷课 / 章节测验保持一致：
 * cookie 用的是同一个 jar，只是 UA/头换桌面版 —— 用户明确要求这样。
 *
 * 协议（2026-11 用真实账号逐条验证）：
 *  - 列表：GET `https://mooc1-api.chaoxing.com/mooc-ans/work/task-list?courseId=&classId=&cpi=&pageNum=N`
 *  - 状态：GET `https://mooc1-api.chaoxing.com/mooc-ans/work/phone/task-work?taskrefId=&courseId=&classId=&cpi=&msgId=0&ut=s&fromGroup=1`
 *  - 作答：GET `https://mooc1-api.chaoxing.com/mooc-ans/work/phone/doHomeWork?...&index=N`
 *  - 暂存 / 交卷：POST `https://mooc1-api.chaoxing.com/mooc-ans/work/phone/doNormalHomeWorkSubmit?tempSave=<true|false>`
 *
 * 列表只读状态页。打开详情时进入作答页，暂存、交卷和重做由用户分别触发。
 */
class HomeworkApi(private val session: CxSession) {

    private val c get() = session.pcClient
    private val limiter = RequestLimiter(500L, 250L)

    /** 先交付已确认的页面。后续页失败时，调用方保留前面的数据并标记本次不完整。 */
    suspend fun list(course: HomeworkCourse, untilWorkId: String? = null, onPage: (List<HomeworkItem>) -> Unit) {
        val seen = mutableSetOf<String>()
        var page = 1
        var total = 1
        while (page <= total) {
            check(page <= MAX_PAGES) { "共 $total 页，仅加载前 $MAX_PAGES 页" }
            val data = withContext(Dispatchers.IO) {
                limiter.acquire()
                val resp = c.get(listUrl(course, page), headers(course))
                check(resp.code == 200 && resp.body.isNotBlank()) { "第 $page 页读取失败（HTTP ${resp.code}）" }
                check(!looksLoggedOut(resp.body)) { "账号已失效，请重新登录" }
                HomeworkParser.listPage(resp.body, course, page)
            }
            val items = data.items.filter { seen.add(it.key) }
            check(page == 1 || items.isNotEmpty()) { "第 $page 页内容重复" }
            if (page == 1) total = data.pages ?: 1
            else check(data.pages == null || data.pages == total) { "作业页数已变化，请刷新" }
            onPage(items)
            if (untilWorkId != null && items.any { it.workId == untilWorkId }) return
            page++
        }
    }

    /** 交卷后只核对列表状态，绝不自动重发。 */
    suspend fun currentItem(course: HomeworkCourse, workId: String): HomeworkItem? {
        var found: HomeworkItem? = null
        try {
            list(course, workId) { page ->
                found = page.firstOrNull { it.workId == workId }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return found
    }

    suspend fun confirmedSubmitted(course: HomeworkCourse, workId: String): Boolean =
        currentItem(course, workId)?.let { it.submitted || it.isPendingReview } == true

    /** 打开作业状态页，解析出 doHomeWork 地址 */
    suspend fun resolve(course: HomeworkCourse, workId: String): HomeworkResolve =
        withContext(Dispatchers.IO) {
            limiter.acquire()
            val resp = runCatching { c.get(taskWorkUrl(course, workId), headers(course)) }.getOrNull()
                ?: return@withContext HomeworkResolve(null, "网络请求失败，稍后重试")
            if (resp.code != 200 || resp.body.isBlank()) {
                return@withContext HomeworkResolve(null, "作业页打不开（HTTP ${resp.code}）")
            }
            if (looksLoggedOut(resp.body)) {
                return@withContext HomeworkResolve(null, "会话已失效，请到账号页重新登录")
            }
            val url = HomeworkParser.doHomeWorkUrl(resp.body)?.let { MOOC_ANS + it }
            val doc = Jsoup.parse(resp.body)
            HomeworkResolve(
                doHomeWorkUrl = url,
                message = if (url == null) "没找到作答入口（可能已交卷、已截止或需要重做）" else "",
                score = HomeworkParser.parseScore(doc),
                redoable = HomeworkParser.parseRedoable(resp.body),
                answerId = HomeworkParser.workAnswerId(url.orEmpty()),
                types = HomeworkParser.questionTypes(doc),
                readable = url != null || doc.selectFirst(".zwork_info, p.Number") != null
            )
        }

    /**
     * 重做（H5 `redo()` 的接口）：GET `/mooc-ans/work/phone/redo?workId=&classId=&courseId=&workAnswerId=`，
     * 返回 JSON `status==1` 表示成功，之后重新 resolve 就能拿到可作答的 doHomeWork 地址。
     *
     * 只在用户确认「重做」后调用；不做任何提交。
     */
    suspend fun redo(course: HomeworkCourse, workId: String, workAnswerId: String): HomeworkSubmit =
        withContext(Dispatchers.IO) {
            limiter.acquire()
            val url = "$MOOC_ANS/work/phone/redo?workId=$workId" +
                "&classId=${course.clazzId}&courseId=${course.courseId}" +
                "&workAnswerId=$workAnswerId"
            val headers = mapOf(
                "Referer" to taskWorkUrl(course, workId),
                "X-Requested-With" to "XMLHttpRequest",
                "Accept" to "application/json, text/javascript, */*; q=0.01"
            )
            val resp = runCatching { c.get(url, headers) }.getOrNull()
            ?: return@withContext HomeworkSubmit(false, "重做结果未确认，请刷新核对", uncertain = true)
        parseWriteResponse(resp.code, resp.body, "重做")
        }

    /** 先原样打开「开始答题 / 继续答题」入口。新作业的入口可能还没有作答编号。 */
    suspend fun open(course: HomeworkCourse, workId: String, entry: String): HomeworkQuestion =
        readPage(entry, taskWorkUrl(course, workId), workId, null)

    /** 翻页和刷新表单都带上本次作答的最新编号，包括入口 URL 原本没有编号的情况。 */
    suspend fun question(entry: String, workId: String, answerId: String, index: Int): HomeworkQuestion {
        val url = entry.toHttpUrl().newBuilder().setQueryParameter("index", index.toString())
        if (answerId.isNotEmpty()) url.setQueryParameter("workAnswerId", answerId)
        // 入口会定位到上次停留的题目，后续使用作业页的分页参数。
        url.removeAllQueryParameters("checkIntegrity")
        return readPage(url.build().toString(), entry, workId, index)
    }

    private suspend fun readPage(url: String, referer: String, workId: String, index: Int?): HomeworkQuestion =
        withContext(Dispatchers.IO) {
            limiter.acquire()
            val resp = c.get(url, mapOf("Referer" to referer))
            check(resp.code == 200 && resp.body.isNotBlank()) { "作答页读取失败（HTTP ${resp.code}）" }
            check(!looksLoggedOut(resp.body)) { "登录已失效，请重新登录" }
            val q = HomeworkParser.parseQuestion(resp.body, workId, index ?: 0)
                ?: error("未能打开作答页，请返回作业列表刷新后重试")
            check(index == null || index == q.pageIndex) { "题号与请求不一致，请重试" }
            val fields = q.formFields
            check(fields["workRelationId"].isNullOrBlank() || fields["workRelationId"] == workId) {
                "作业已变化，请返回列表重新打开"
            }
            check(fields["questionId"].isNullOrBlank() || fields["questionId"] == q.qid) {
                "题目和作答表单不匹配，请重试"
            }
            val pageUrl = resp.finalUrl.ifBlank { url }
            q.copy(
                pageUrl = pageUrl,
                answerId = q.answerId.ifEmpty { HomeworkParser.workAnswerId(pageUrl) }
            )
        }

    /**
     * 暂存或正式交卷。
     *
     * 协议来自作业页自身的 JS（`submitFormNew`）：把 `form#submitTest` 全部字段
     * POST 到 `/work/phone/doNormalHomeWorkSubmit?tempSave=<true|false>`，
     * 返回 JSON：`status` / `msg` / `answerId` / `stuStatus`。
     *
     * 注意：这是**写请求**。UI 只会在用户亲自点「暂存全部」或确认交卷后调用，
     * 本模块不会自动提交。
     */
    suspend fun submit(
        form: Map<String, String>,
        tempSave: Boolean,
        referer: String = "",
        repeatedAnswerField: String? = null
    ): HomeworkSubmit =
        withContext(Dispatchers.IO) {
            limiter.acquire()
            // 注意：URL 上的 tempSave 才是服务端判断「暂存/交卷」的依据，
            // body 里的 tempSave 只做冗余；两处必须一致，否则会把暂存当成交卷。
            val url = "$MOOC_ANS/work/phone/doNormalHomeWorkSubmit?tempSave=$tempSave"
            val body = form.toMutableMap()
            body["tempSave"] = tempSave.toString()
            val headers = LinkedHashMap(SUBMIT_HEADERS)
            if (referer.isNotBlank()) headers["Referer"] = referer
        currentCoroutineContext().ensureActive()
        val resp = try {
            if (repeatedAnswerField == null) c.postForm(url, body, headers)
            else {
                val encoded = FormBody.Builder()
                body.forEach { (key, value) ->
                    if (key == repeatedAnswerField && value.isNotEmpty())
                        value.forEach { encoded.add(key, it.toString()) }
                    else encoded.add(key, value)
                }
                val request = Request.Builder().url(url).post(encoded.build())
                headers.forEach { (key, value) -> request.header(key, value) }
                c.exec(request.build())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext HomeworkSubmit(false, "网络中断，请核对结果", uncertain = true)
        }
        parseWriteResponse(resp.code, resp.body, if (tempSave) "暂存" else "交卷")
    }

    private fun parseWriteResponse(code: Int, body: String, action: String): HomeworkSubmit {
        if (looksLoggedOut(body)) return HomeworkSubmit(false, "登录已失效，请重新登录")
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code != 200 || json == null || !json.has("status")) {
            return HomeworkSubmit(false, "${action}结果未确认（HTTP $code）", uncertain = true)
        }
        val msg = json.optString("msg").trim()
        val status = json.optString("status").trim().lowercase()
        if (status !in setOf("1", "true") || Regex("验证|无效|失败|异常|错误|未成功|拒绝|过期").containsMatchIn(msg)) {
            return HomeworkSubmit(false, msg.ifBlank { "${action}未成功（$status）" })
        }
        return HomeworkSubmit(true, msg.ifBlank { "${action}成功" }, HomeworkParser.validAnswerId(json.optString("answerId")))
    }

    private fun listUrl(course: HomeworkCourse, page: Int): String =
        "$MOOC_ANS/work/task-list?courseId=${course.courseId}" +
            "&classId=${course.clazzId}" +
            "&cpi=${course.cpi.ifBlank { "0" }}" +
            "&pageNum=$page"

    private fun taskWorkUrl(course: HomeworkCourse, workId: String): String =
        "$MOOC_ANS/work/phone/task-work?taskrefId=$workId" +
            "&courseId=${course.courseId}" +
            "&classId=${course.clazzId}" +
            "&msgId=0" +
            "&cpi=${course.cpi.ifBlank { "0" }}" +
            "&ut=s" +
            "&fromGroup=1"

    private fun headers(course: HomeworkCourse): Map<String, String> = mapOf(
        "Referer" to "$MOOC_ANS/work/task-list?courseId=${course.courseId}&classId=${course.clazzId}"
    )

    private fun looksLoggedOut(body: String): Boolean =
        body.contains("passport2.chaoxing.com") ||
            body.contains("请输入手机号") ||
            body.contains("登录超时") ||
            body.contains("id=\"loginForm\"")

    companion object {
        const val BASE = "https://mooc1-api.chaoxing.com"
        const val MOOC_ANS = "$BASE/mooc-ans"
        private const val MAX_PAGES = 200

        private val SUBMIT_HEADERS = mapOf(
            "Referer" to "$MOOC_ANS/work/phone/doHomeWork",
            "X-Requested-With" to "XMLHttpRequest",
            "Accept" to "application/json, text/javascript, */*; q=0.01"
        )
    }
}
