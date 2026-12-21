package com.xxt.sign.work

import com.xxt.sign.net.Http
import com.xxt.sign.net.enc
import com.xxt.sign.study.RequestLimiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 答案来源。三种模式，顺序写死在代码里，不会被配置搞反：
 *
 *  - [Mode.BANK_FIRST]（auto / tikuadapter / yanxi / lemon）
 *      题库优先；没命中才走大模型（LLM 没配 key 就留空）
 *  - [Mode.LLM_ONLY]（provider = llm）
 *      完全不查题库，每题直接问大模型
 *  - [Mode.OFF]（off / none / 留空）
 *      都不查，只暂存/留空
 *
 * 题库本身支持 tikuAdapter / 言溪 / 柠檬，都是公网 HTTP、不需要学习通登录态。
 */
class AnswerProvider(
    private val provider: String,
    private val endpoint: String,
    private val token: String,
    private val llm: LlmClient? = null,
    private val client: OkHttpClient = Http.base
) {

    enum class Mode { BANK_FIRST, LLM_ONLY, OFF }

    val mode: Mode
        get() = when (provider.trim().lowercase()) {
            // off/none/留空 = 不查题库；但如果大模型可用，仍然只走大模型。
            // 真正「什么都不查」只有把大模型也关掉。
            "", "off", "none", "disable" -> if (llmReady) Mode.LLM_ONLY else Mode.OFF
            // 历史配置里可能还留着 "llm"（UI 上那个「纯大模型」选项已删除）。
            // 必须和 off 走同一套判断：否则大模型没配 key 时会得到
            // mode=LLM_ONLY 但 configured=false 的矛盾状态。
            "llm", "off+llm" -> if (llmReady) Mode.LLM_ONLY else Mode.OFF
            else -> Mode.BANK_FIRST
        }

    private val limiter = RequestLimiter(300L, 200L)

    /**
     * 实际生效的题库：
     *  - 空 / auto  → 内置免费源（柠檬），用户不用配任何东西也能跑
     *  - off        → 明确关掉，一题都不查
     */
    private val effective: String
        get() = when (provider.trim().lowercase()) {
            // 留空 / off / none → 明确不查题库，只暂存
            "", "off", "disable", "none" -> "off"
            // auto → 内置免费源
            "auto" -> "lemon"
            else -> provider.trim().lowercase()
        }

    private val bankReady: Boolean
        get() = effective != "off" && (effective != "tikuadapter" || endpoint.isNotBlank())

    private val llmReady: Boolean
        get() = llm?.enabled == true

    val configured: Boolean
        get() = when (mode) {
            Mode.OFF -> false
            Mode.LLM_ONLY -> llmReady
            Mode.BANK_FIRST -> bankReady || llmReady
        }

    /** 最近一次 LLM 失败原因，给日志用 */
    val lastLlmError: String get() = llm?.lastError.orEmpty()

    /** 最近一次大模型正文，做题详情页用 */
    val lastLlmRaw: String get() = llm?.lastRaw.orEmpty()

    /** 每道题开始前清掉上一题的 LLM 原文，避免题库命中时显示旧内容 */
    fun clearLlmRaw() {
        llm?.clearLastRaw()
    }

    /**
     * @param preferLlm 先让大模型作答（保留参数以兼容旧调用；主流程不再用它）
     * @param hint 给模型的额外提示
     * @param allowLlm 题库没命中时是否允许问大模型。
     *                 **默认 true**：只要用户在设置里开了「大模型做题」（[quizLlmEnabled]），
     *                 题库没命中就该问大模型 —— 这正是用户要的行为。
     *                 只有在「字体识别不出来、又不想让模型瞎猜」这种场景才传 false。
     */
    suspend fun search(
        question: WorkQuestion,
        preferLlm: Boolean = false,
        hint: String = "",
        allowLlm: Boolean = true
    ): QuizAnswer? = withContext(Dispatchers.IO) {
        if (!configured) return@withContext null

        val llmFirst = preferLlm && llmReady && allowLlm
        if (llmFirst) {
            askLlm(question, hint)?.let { return@withContext it }
        }

        // 1) 题库优先（纯 LLM 模式跳过；低置信题也让 LLM 先答过了）
        if (mode == Mode.BANK_FIRST && bankReady) {
            val fromBank = runCatching {
                limiter.acquire()
                when (effective) {
                    "tikuadapter" -> tikuAdapter(question)
                    "yanxi" -> getStyle("https://${host(endpoint, "tk.enncy.cn")}/query", question, "言溪")
                    "lemon" -> getStyle("https://${host(endpoint, "api.lemtk.xyz")}/api/v1/cx", question, "柠檬")
                    else -> null
                }
            }.getOrElse { if (it is CancellationException) throw it else null }
            if (fromBank != null) return@withContext fromBank
        }

        // 2) 题库没命中（或本来就是纯 LLM 模式）才问大模型
        if (!llmFirst && llmReady && allowLlm) {
            askLlm(question, hint)?.let { return@withContext it }
        }
        null
    }

    /**
     * 调一次大模型，异常统一转成 lastError + 日志，绝不把 Throwable 抛给整卷。
     */
    private suspend fun askLlm(q: WorkQuestion, hint: String): QuizAnswer? {
        // 注意：这里绝不能只写 runCatching。真机上 LlmFormat 类初始化失败抛的
        // ExceptionInInitializerError 不是 Exception，被静默吞掉后整卷都是「都没命中」，
        // 日志里连原因都没有。所以 catch Throwable、写回 lastError、再留空。
        return try {
            llm?.answer(q, hint)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            llm?.recordFailure("调用异常：${describeThrowable(t)}")
            null
        }
    }

    private fun host(raw: String, def: String): String =
        raw.trim().removePrefix("https://").removePrefix("http://").trimEnd('/').ifBlank { def }

    private fun tikuAdapter(q: WorkQuestion): QuizAnswer? {
        val base = endpoint.trim().trimEnd('/')
        val url = if (base.contains("/adapter-service")) "$base/search" else "$base/adapter-service/search"
        val body = JSONObject().apply {
            put("question", q.stem)
            put("options", JSONArray(q.options.map { it.text }))
            put("type", q.type)
        }
        val req = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", Http.DESKTOP_UA)
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()
        val text = client.newCall(req).execute().use {
            if (!it.isSuccessful) return null
            it.body?.string().orEmpty()
        }
        return parse(text, q, "tikuAdapter")
    }

    private fun getStyle(url: String, q: WorkQuestion, source: String): QuizAnswer? {
        val full = buildString {
            append(url)
            append(if (url.contains('?')) '&' else '?')
            append("question=").append(enc(q.stem))
            if (q.options.isNotEmpty()) {
                val opts = q.options.joinToString("\n") { "${it.key}.${it.text}" }
                append("&options=").append(enc(opts))
            }
            append("&type=").append(q.type)
            if (token.isNotBlank()) append("&token=").append(enc(token))
        }
        val req = Request.Builder().url(full).header("User-Agent", Http.DESKTOP_UA).build()
        val text = client.newCall(req).execute().use {
            if (!it.isSuccessful) return null
            it.body?.string().orEmpty()
        }
        return parse(text, q, source)
    }

    /** 两个题库的返回都是 JSON，但字段名不一致，这里做宽松提取 */
    private fun parse(text: String, q: WorkQuestion, source: String): QuizAnswer? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val raw = findAnswerString(root, q) ?: return null
        val normalized = AnswerNormalizer.normalize(raw, q) ?: return null
        return QuizAnswer(normalized, "题库·$source")
    }

    private fun findAnswerString(node: Any?, q: WorkQuestion, depth: Int = 0): String? {
        if (depth > 6) return null
        if (node is JSONArray) {
            for (i in 0 until node.length()) {
                findAnswerString(node.opt(i), q, depth + 1)?.let { return it }
            }
            return null
        }
        if (node !is JSONObject) return null
        if (node.optString("success").lowercase() in setOf("false", "0") || node.opt("result") == false ||
            node.optString("status").lowercase() in setOf("error", "failed", "false") ||
            node.optInt("code", 0) >= 400) return null
        for (key in listOf("answerKey", "answerText", "answer")) {
            when (val v = node.opt(key)) {
                is String -> if (v.isNotBlank()) return v
                is Boolean -> if (q.type == WorkQuestion.TYPE_JUDGE) return v.toString()
                is Number -> if (q.isRichText) return v.toString()
                is JSONObject, is JSONArray -> findAnswerString(v, q, depth + 1)?.let { return it }
            }
        }
        node.optJSONArray("options")?.let { options ->
            val keys = (0 until options.length()).mapNotNull { i ->
                val o = options.optJSONObject(i) ?: return@mapNotNull null
                if (o.optBoolean("isCorrect") || o.optBoolean("correct")) o.optString("key") else null
            }
            if (keys.isNotEmpty()) return keys.joinToString(",")
        }
        findAnswerString(node.opt("data"), q, depth + 1)?.let { return it }
        // result 常用于表示请求状态，不能把布尔状态或错误文案作为答案。
        val result = node.opt("result")
        return if (result is String && !q.isRichText) result else findAnswerString(result, q, depth + 1)
    }
}

/**
 * 把题库返回的答案归一化成页面提交需要的格式：
 *  - 单选 "A"
 *  - 多选字母升序 "ABC"（**必须排序**）
 *  - 判断 "true"/"false"
 *  - 填空/简答：原文
 *
 * 纯函数，方便单测。
 */
object AnswerNormalizer {

    fun normalize(raw: String, q: WorkQuestion): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val value = s.replaceFirst(Regex("""^(?:正确答案|答案|answer)\s*[:：]\s*""", RegexOption.IGNORE_CASE), "").trim()
        return when (q.type) {
            WorkQuestion.TYPE_SINGLE, WorkQuestion.TYPE_MULTI -> choice(value, q)
            WorkQuestion.TYPE_JUDGE -> judge(value)
            WorkQuestion.TYPE_BLANK, WorkQuestion.TYPE_ESSAY ->
                s.takeUnless { Regex("""(?i)^(?:bad request|api error|access denied|error|未找到答案|查询失败|暂无答案|无答案)(?:[:： ].*)?$""").matches(it) }
            else -> null
        }
    }

    private fun choice(value: String, q: WorkQuestion): String? {
        val keys = q.options.map { it.key.uppercase() }.toSet()
        val single = q.type == WorkQuestion.TYPE_SINGLE
        if (value.length == 1 && value.uppercase() in keys) return value.uppercase()
        if (single) q.options.singleOrNull { value.isNotBlank() && it.text.trim() == value }?.let { return it.key }
        val answer = value.uppercase()
        if (!Regex("""[A-Z](?:[\s,，、;；]*[A-Z])*""").matches(answer)) return null
        val letters = answer.filter { it in 'A'..'Z' }
        if (single && letters.length != 1 || letters.any { it.toString() !in keys }) return null
        return letters.toSortedSet().joinToString("")
    }

    private fun judge(raw: String): String? = when (raw.lowercase()) {
        "错误", "错", "false", "f", "不对", "×", "否", "不正确" -> "false"
        "正确", "对", "true", "t", "√", "是" -> "true"
        else -> null
    }
}
