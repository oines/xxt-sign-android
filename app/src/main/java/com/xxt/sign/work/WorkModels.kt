package com.xxt.sign.work

/**
 * 章节测验（work）相关模型。
 *
 * 纯数据 + 纯解析：不持有 Android / OkHttp 的任何东西，单测可以直接构造。
 */

/** 一个章节测验任务点（来自 knowledge/cards 的 mArg.attachments，type == "workid"） */
data class WorkJob(
    val courseId: String,
    val clazzId: String,
    val cpi: String,
    val chapterId: String,
    val chapterTitle: String,
    /** work-123456 */
    val jobId: String,
    /** 123456（jobId 去掉 work- 前缀） */
    val workId: String,
    val enc: String,
    /** mArg.defaults.ktoken */
    val ktoken: String,
    val name: String = "",
    val courseTitle: String = "",
    /** property.module（实测全是 work） */
    val module: String = "",
    /** property.worktype：workA = 随堂测验（章节测验）；其它值不猜，交给人处理 */
    val worktype: String = ""
) {
    val key: String get() = "$courseId:$clazzId:$chapterId:$jobId:$workId"

    /** 只有 workA 才是能自动做的章节测验 */
    val isQuiz: Boolean get() = worktype.equals("workA", ignoreCase = true)

    /** workid 但 worktype 不是 workA：当作作业/考试，不自动作答 */
    val isOtherWork: Boolean get() = worktype.isNotBlank() && !isQuiz
}

/** 一个选项 */
data class WorkOption(val key: String, val text: String)

/**
 * 一道题。
 * [type] 与页面 `input#answertype<qid>` 的 value 一致：
 * 0 单选 / 1 多选 / 2 填空 / 3 判断 / 4 简答
 */
data class WorkQuestion(
    val qid: String,
    val type: Int,
    val stem: String,
    val options: List<WorkOption>
) {
    val isChoice: Boolean get() = type == TYPE_SINGLE || type == TYPE_MULTI
    val isBlank: Boolean get() = type == TYPE_BLANK
    val isJudge: Boolean get() = type == TYPE_JUDGE

    /** 填空/简答这类写富文本的题：答案进 answerEditor<qid><空号>，不是 answer<qid> */
    val isRichText: Boolean
        get() = type in setOf(TYPE_BLANK, 5, 6, 7, 8, 9, 10)

    companion object {
        const val TYPE_SINGLE = 0
        const val TYPE_MULTI = 1
        const val TYPE_BLANK = 2
        const val TYPE_JUDGE = 3
        const val TYPE_ESSAY = 4

        fun typeName(type: Int): String = when (type) {
            TYPE_SINGLE -> "单选"
            TYPE_MULTI -> "多选"
            TYPE_BLANK -> "填空"
            TYPE_JUDGE -> "判断"
            TYPE_ESSAY -> "简答"
            else -> "未知($type)"
        }
    }
}

/** 解析出来的一份卷子 */
data class WorkPage(
    val title: String,
    val questionCount: Int,
    val questions: List<WorkQuestion>,
    /**
     * 页面 form 里**所有**有 name 的控件的原值（含 answer<qid> / answertype<qid> /
     * answerEditor<qid><空号> / answerId / answerwqbid / pyFlag …）。
     *
     * 提交时必须原样全带：实测少一个字段服务端就回「无效的提交，参数异常！」
     * 或「无效的参数：code-2！」——它按 answerwqbid 里的 qid 逐个点数。
     */
    val formFields: Map<String, String>,
    /** 已交卷（服务端直接给了 record 页） */
    val submitted: Boolean,
    /** style#cxSecretStyle 里内嵌的 TTF（base64），没有就是明文 */
    val fontBase64: String?,
    /** form 的 action 原文（可能带 token/totalQuestionNum/workid 等 query），空 = 没解析到 */
    val formAction: String = "",
    /** 填空题：qid -> 该题的空位字段名（answerEditor<qid><空号>，实测没有 answer<qid>） */
    val blankFields: Map<String, List<String>> = emptyMap()
)

/** 一次答题的答案 */
data class QuizAnswer(
    val value: String,
    val source: String,
    val confidence: Float = 1f,
    /** 大模型在低字体置信场景下还原出的题干；空 = 没有纠错结果 */
    val correctedStem: String = "",
    /** 大模型还原出的选项；空 = 没有纠错结果 */
    val correctedOptions: List<WorkOption> = emptyList(),
    /** 联网搜索得到的资料摘要（已拼成给模型/详情页阅读的文本）；空 = 没搜索 */
    val searchSummary: String = ""
)

/**
 * 做题页「详情」卡正在展示的一道题。
 *
 * 由 [QuizEngine] 在每题答完、进入拟人停留时回调；[answer] 可能为空（没答上/字认不准），
 * 用户可以在停留期间改选项，最终提交前会以 [QuizRunManager] 里的覆盖值为准。
 */
data class QuizQuestionLive(
    val courseId: String = "",
    val courseTitle: String = "",
    val chapterId: String = "",
    val chapterTitle: String = "",
    val qid: String,
    val type: Int,
    val stem: String,
    val options: List<WorkOption> = emptyList(),
    /** 当前采用的答案：单选 "A"、多选 "ABC"、判断 "true"/"false"、填空原文 */
    val answer: String = "",
    /** 题库/LLM/手动 等来源说明 */
    val source: String = "",
    /** 大模型这次返回的原文（题库命中则为空） */
    val llmRaw: String = "",
    /** 大模型失败原因（成功或未调用则为空） */
    val llmError: String = "",
    /** 字体识别置信度低等提示；非空时详情页醒目显示，但不影响继续作答 */
    val warning: String = "",
    /** 大模型自动纠错后的题干；空 = 没纠错 */
    val correctedStem: String = "",
    /** 大模型自动纠错后的选项；空 = 没纠错 */
    val correctedOptions: List<WorkOption> = emptyList(),
    /** 联网搜索资料摘要，详情页展示 */
    val searchSummary: String = "",
    val index: Int = 0,
    val total: Int = 0,
    /** 本题拟人停留秒数，UI 用它显示倒计时 */
    val waitSeconds: Int = 0,
    val paper: String = ""
)

/** 单题处理结果，用于日志与回查 */
data class QuestionOutcome(
    val qid: String,
    val type: Int,
    val stemForLog: String,
    val answer: String,
    val source: String,
    /** 字体反解是否可信（有字低于阈值时为 false） */
    val decodeOk: Boolean = true
)

enum class QuizOutcome(val label: String) {
    SUBMITTED("已提交"), SAVED("已暂存"), ALREADY("已交过"), HUMAN("需人工"),
    FAILED("失败"), UNKNOWN("待确认");

    val completed get() = this == SUBMITTED || this == ALREADY
}
data class QuizResult(
    val title: String,
    val submitted: Boolean,
    val formal: Boolean,
    val answered: Int,
    val total: Int,
    val message: String,
    val questionOutcomes: List<QuestionOutcome> = emptyList(),
    /** 命中率（题库答上的题 / 总题数），用于低置信提示 */
    val hitRate: Float = 0f,
    /** 硬阻塞（人脸 / 滑块 / 签到码），只能人工处理 */
    val needsHuman: Boolean = false,
    /** 课程名，通知里用 */
    val courseTitle: String = "",
    /** 回查到的分数（没查就是空） */
    val score: String = "",
    /** 本卷用的参考字体，以及整卷相似度统计（UI/日志展示） */
    val fontReference: String = "",
    val fontMean: Float = 0f,
    val fontMin: Float = 0f,
    val fontWeak: Int = 0,
    val outcome: QuizOutcome = when {
        needsHuman -> QuizOutcome.HUMAN
        !submitted -> QuizOutcome.FAILED
        formal -> QuizOutcome.SUBMITTED
        else -> QuizOutcome.SAVED
    }
) {
    val ok: Boolean get() = submitted && answered > 0

    /** 题库命中 / LLM 兜底 / 留空 的题数，用于日志与通知 */
    val bankHits: Int
        get() = questionOutcomes.count { it.answer.isNotBlank() && it.source.startsWith("题库") }

    val llmHits: Int
        get() = questionOutcomes.count { it.answer.isNotBlank() && it.source.startsWith("LLM") }

    val blanks: Int get() = (total - answered).coerceAtLeast(0)

    /** 命中率低于阈值：照样交，但要提示「低置信，建议回看」 */
    fun isLowConfidence(threshold: Float = 0.8f): Boolean = total > 0 && hitRate < threshold
}
