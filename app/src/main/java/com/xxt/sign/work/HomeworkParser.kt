package com.xxt.sign.work

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * 「作业」H5 页面解析（只读）。
 *
 * 页面结构（2026-11 用真实账号 + 桌面 UA 实测，见 probe7/probe8）：
 *  - 列表页 `mooc-ans/work/task-list?...`：每条是
 *    `<li onclick="goTask(this);" data="<详情URL>" data1="<workId>">`，
 *    里面有 `<p>标题</p>`、状态 `<span>未交|待批阅|已完成</span>`、
 *    截止 `<span class="fr">剩余N小时N分钟</span>`。
 *  - 状态页 `work/phone/task-work` 里能拿到 `doHomeWork` 地址（带 enc、workAnswerId）。
 *  - 作答页 `work/phone/doHomeWork?...&index=N`：**一页一题**，服务端渲染。
 *    题目容器 `<div class="wid750 singleQuesId" data="<qid>">`；
 *    题干在 `div.timuStyle`（可能带 `div.ans-cc`）；
 *    题型标题在 `h2.titType`（如「7. 多选题」）；
 *    题型码在 `input[name=type<qid>] value`（0 单选 / 1 多选 / 4 简答 / 8 其它）；
 *    单选、多选取 `span[orichoice]`，判断题还可能使用单选框或正误图标，
 *    选项正文在同 id 的 `div.centerSpan`，退化为 `aria-label`（「选项A.xxx」）；
 *    当前题号在 `input#index`（0 起），题数在 `<b>N/M</b>`；单题作业没有这个标记。
 *
 * 纯 JSoup，不碰网络，可直接喂 HTML 单测。
 */
object HomeworkParser {

    private val NUM_PREFIX = Regex("^\\s*\\d+\\s*[.、．]\\s*")
    private val OPTION_PREFIX = Regex("^\\s*选项\\s*[A-Za-z]?\\s*[.、．:：]?\\s*")
    private val FRACTION = Regex("(\\d+)\\s*/\\s*(\\d+)")
    private val DO_HOMEWORK = Regex("(/work/phone/doHomeWork\\?[^\"'\\s<>]+)")
    private val TYPE_COUNT = Regex("(.+?)(\\d+)道")

    // ------------------------------------------------------------ 列表

    /** 解析一页作业列表；[course] 用来给每条打上课程上下文 */
    fun parseList(html: String, course: HomeworkCourse): List<HomeworkItem> =
        parseList(Jsoup.parse(html), course)

    private fun parseList(doc: Document, course: HomeworkCourse): List<HomeworkItem> =
        doc.select("li[data1]").mapNotNull { li ->
            val workId = li.attr("data1").trim()
            if (workId.isBlank() || !workId.all { it.isDigit() }) return@mapNotNull null
            val text = li.select("p").firstOrNull()?.text()?.trim().orEmpty()
            val spans = li.select("span")
            val status = spans.firstOrNull { !it.hasClass("fr") }?.text()?.trim().orEmpty()
            val deadline = spans.firstOrNull { it.hasClass("fr") }?.text()?.trim().orEmpty()
            HomeworkItem(
                course = course,
                workId = workId,
                title = text.ifBlank { "作业 $workId" },
                status = status,
                deadline = deadline
            )
        }

    data class ListPage(val items: List<HomeworkItem>, val pages: Int?)

    /** 首页带分页信息，后续页可能只是追加到列表的 HTML 片段。 */
    fun listPage(html: String, course: HomeworkCourse, page: Int): ListPage {
        val doc = Jsoup.parse(html)
        val current = doc.selectFirst("input#pageNum")?.attr("value")
        check(current == null || current.toIntOrNull() == page) { "作业页码不匹配" }
        val items = parseList(doc, course)
        val empty = page == 1 && doc.select(".empty").any { it.text().contains("暂无作业") }
        check((items.isNotEmpty() || empty) && items.size == doc.select("li[data1]").size &&
            items.none { it.status.isBlank() }) { "没有识别到完整的作业列表" }
        val pages = pageCount(doc, html)
        check(page != 1 || pages != null || empty) { "未识别作业总页数" }
        return ListPage(items, pages)
    }

    fun totalPages(html: String): Int = pageCount(Jsoup.parse(html), html) ?: 1

    private fun pageCount(doc: Document, html: String): Int? {
        val raw = doc.selectFirst("input#totalPage")?.attr("value")
            ?: Regex("\"totalPage\"\\s*:\\s*\"?(\\d+)").find(html)?.groupValues?.get(1)
            ?: return null
        return raw.toIntOrNull()?.coerceAtLeast(1)
    }

    // ------------------------------------------------------------ 详情

    /** 从 task-work 状态页里抠出 doHomeWork 地址 */
    fun doHomeWorkUrl(html: String): String? {
        val m = DO_HOMEWORK.find(html) ?: return null
        return m.groupValues[1].replace("&amp;", "&")
    }

    /** 例如「共包含10道题目，其中单选题6道，判断题4道。」不完整的摘要不能用来隐藏作业。 */
    fun questionTypes(doc: Document): HomeworkTypes? {
        val summary = doc.selectFirst(".zwork_info p")?.text()?.replace(Regex("\\s+"), "") ?: return null
        val total = Regex("共包含(\\d+)道题").find(summary)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (total <= 0) return null
        var count = 0
        var choices = 0
        for (entry in summary.substringAfter("其中", "").trimEnd('。', '.').split('，', ',', '、')) {
            val match = TYPE_COUNT.matchEntire(entry) ?: return null
            val name = match.groupValues[1]
            val amount = match.groupValues[2].toIntOrNull() ?: return null
            when (typeCodeOf(name)) {
                0, 1, 3 -> choices += amount
                4 -> if (name !in setOf("简答题", "论述题", "其它", "其他")) return null
            }
            count += amount
        }
        return if (count == total) HomeworkTypes(total, choices) else null
    }

    /**
     * 解析一页（一道题）。
     *
     * @param index 请求时用的 0 起下标，页面没有 `input#index` 时用它兜底
     */
    fun parseQuestion(html: String, workId: String, index: Int = 0): HomeworkQuestion? {
        val doc = Jsoup.parse(html)
        val box = doc.selectFirst("div.singleQuesId")
            ?: doc.selectFirst("div.wid750")
            ?: return null
        val qid = box.attr("data").trim().ifBlank {
            doc.selectFirst("input#questionId")?.attr("value")?.trim().orEmpty()
        }
        if (qid.isBlank()) return null

        val knownTotal = parseTotal(doc)
        val total = knownTotal ?: 1
        val fields = parseFormFields(doc)
        val rawIndex = fields["index"]?.toIntOrNull()
            ?: doc.selectFirst("input#index")?.attr("value")?.toIntOrNull() ?: index
        val number = (rawIndex + 1).coerceAtLeast(1).let { if (total > 1) it.coerceAtMost(total) else 1 }

        val typeName = parseTypeName(box, doc).ifBlank { "题目" }
        val rawType = doc.selectFirst("input[name=type$qid]")?.attr("value")?.toIntOrNull()
        val namedType = typeCodeOf(typeName)
        val type = when {
            namedType == WorkQuestion.TYPE_JUDGE -> namedType
            rawType != null -> normalizeType(rawType)
            else -> namedType
        }
        val answerField = parseAnswerField(doc, qid)
        val record = validAnswerId(fields["workRelationAnswerId"]).ifEmpty {
            validAnswerId(doc.selectFirst("input#answerId")?.attr("value"))
        }
        val judge = type == WorkQuestion.TYPE_JUDGE
        val controls = doc.select("form#submitTest input[type=checkbox][name]").filter { it.attr("name") == answerField }
        val options = when {
            judge -> judgeOptions(box, answerField)
            controls.size > 1 -> controls.map { input ->
                val key = input.attr("value")
                WorkOption(key, input.closest("label, li, .Answer")?.text().orEmpty().ifBlank { key })
            }
            else -> parseOptions(box)
        }
        val confirmed = when {
            judge -> options.size == 2 && options.distinctBy { it.key }.size == 2
            type == 1 -> options.isNotEmpty() && options.all { it.key.length == 1 }
            else -> true
        }

        return HomeworkQuestion(
            workId = workId,
            number = number,
            total = total,
            qid = qid,
            type = type,
            typeName = typeName,
            stem = parseStem(box),
            options = if (judge && !confirmed) listOf(WorkOption("true", "正确"), WorkOption("false", "错误")) else options,
            totalKnown = knownTotal != null,
            repeatedAnswerField = controls.size > 1,
            valuesKnown = confirmed,
            pageIndex = rawIndex,
            formFields = fields,
            answerField = answerField,
            answerId = record
        )
    }

    /**
     * 解析 `form#submitTest` 里的隐藏字段。
     *
     * 提交时要把这些字段原样带回去（`tempSave`、答题字段、`index` 等会由调用方覆盖）。
     */
    fun parseFormFields(doc: Document): Map<String, String> {
        val form = doc.selectFirst("form#submitTest") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (el in form.select("input, textarea, select")) {
            val name = el.attr("name").trim()
            if (name.isEmpty()) continue
            val value = when (el.tagName().lowercase()) {
                "textarea" -> el.text()
                "select" -> el.selectFirst("option[selected]")?.attr("value")
                    ?: el.selectFirst("option")?.attr("value").orEmpty()
                else -> when (el.attr("type").lowercase()) {
                    "checkbox", "radio" -> if (el.hasAttr("checked")) el.attr("value") else continue
                    else -> el.attr("value")
                }
            }
            out[name] = if (el.attr("type").equals("checkbox", true)) out[name].orEmpty() + value else value
        }
        return out
    }

    /** 选择题的答题字段：单选 `answer<qid>`，多选 `answers<qid>` */
    fun parseAnswerField(doc: Document, qid: String): String {
        val form = doc.selectFirst("form#submitTest") ?: doc
        if (form.selectFirst("input[name=answers$qid]") != null) return "answers$qid"
        if (form.selectFirst("input[name=answer$qid]") != null) return "answer$qid"
        return form.select("input.answerInput[name], input[type=radio][name], input[type=checkbox][name]")
            .map { it.attr("name") }.distinct().singleOrNull().orEmpty()
    }

    private fun parseTotal(doc: Document): Int? {
        val fraction = doc.select("b, span.focusSpan")
            .filter { it.closest(".timuStyle, .Answer") == null }
            .firstNotNullOfOrNull { FRACTION.matchEntire(it.text().trim()) }
        return (fraction?.groupValues?.get(2)
            ?: doc.selectFirst("input#totalQuestionNum, input[name=totalQuestionNum]")?.attr("value"))
            ?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseTypeName(box: Element, doc: Document): String {
        val raw = box.selectFirst("h2.titType")?.text()?.trim()
            ?: doc.selectFirst("h2.titType")?.text()?.trim()
            ?: doc.selectFirst("span.focusSpan")?.attr("aria-label")?.trim().orEmpty()
        return NUM_PREFIX.replace(raw, "").trim()
    }

    private fun parseStem(box: Element): String {
        val el = box.selectFirst("div.timuStyle")
            ?: box.selectFirst("div.ans-cc")
            ?: return ""
        val clone = el.clone()
        clone.select("script, style, input, textarea, select, span.focusSpan").remove()
        return clone.text().trim()
    }

    /** 判断题的显示文字和提交值分开处理。页面有明确的取值时按原值回传。 */
    private fun judgeOptions(box: Element, answerField: String): List<WorkOption> {
        val options = linkedMapOf<String, WorkOption>()
        val radios = box.select("input[type=radio]").filter { it.attr("name") == answerField }
        val choices = if (radios.isNotEmpty()) radios else box.select(
            ".Answer [orichoice], .Answer[orichoice], .Answer [data-value], .Answer[data-value], .Answer[data], .Answer span[data], [orichoice]"
        )
        for (el in choices) {
            if (el.tagName() == "input" && el.attr("name") != answerField) continue
            val key = el.attr("orichoice").ifBlank { el.attr("value") }
                .ifBlank { el.attr("data-value") }.ifBlank { el.attr("data").substringBefore('|') }.trim()
            val label = el.attr("aria-label").ifBlank {
                el.closest("label, .Answer, li")?.text().orEmpty()
            }.ifBlank {
                box.select("label[for]").firstOrNull { it.attr("for") == el.id() }?.text().orEmpty()
            }
            val positive = when (key.lowercase()) {
                "true", "t", "正确", "对", "√" -> true
                "false", "f", "错误", "错", "×" -> false
                "a", "b", "0", "1", "2" -> when {
                    label.contains("不正确") || label.contains("不对") || label.contains('错') || label.contains('×') -> false
                    label.contains('对') || label.contains("正确") || label.contains('√') -> true
                    else -> continue
                }
                else -> continue
            }
            val text = if (positive) "正确" else "错误"
            if (options[text]?.key?.let { it != key } == true) return emptyList()
            options[text] = WorkOption(key, text)
        }
        if (options.size == 2 || radios.isNotEmpty()) return options.values.toList()
        // 无文字图标仅在表单提供了确定的布尔值时允许写回。
        val stored = (box.ownerDocument() ?: box).select("form#submitTest input[name]").firstOrNull { it.attr("name") == answerField }?.attr("value")
        return if (stored in setOf("true", "false"))
            listOf(WorkOption("true", "正确"), WorkOption("false", "错误")) else emptyList()
    }

    private fun parseOptions(box: Element): List<WorkOption> {
        val out = LinkedHashMap<String, WorkOption>()
        for (span in box.select("span[orichoice]")) {
            val key = span.attr("orichoice").trim().uppercase()
            if (key.isBlank() || out.containsKey(key)) continue
            val text = optionText(box, key, span)
            out[key] = WorkOption(key, text)
        }
        return out.values.toList()
    }

    private fun optionText(box: Element, key: String, span: Element): String {
        // 1) 同 id 的 div.centerSpan 才是正文（实测 <div aria-hidden="true" id="A" class="centerSpan workWrap">）
        box.select("div[id]").firstOrNull { it.id().equals(key, ignoreCase = true) }
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        // 2) aria-label：「选项A.资产阶级改良运动」
        val aria = OPTION_PREFIX.replace(span.attr("aria-label"), "").trim()
        if (aria.isNotEmpty()) return aria
        // 3) 兜底：span 自己的文字（常常只有 A）或父节点文字
        return span.text().trim().ifBlank {
            span.parent()?.text()?.trim().orEmpty()
        }
    }

    // ------------------------------------------------------------ 状态页（分数 / 重做）

    /**
     * task-work 状态页里的成绩：`<p class="Number"> 10 <span>分</span> </p>`。
     * 还没批阅、没有分数时返回空串。
     */
    fun parseScore(doc: Document): String {
        val text = doc.selectFirst("p.Number")?.text()?.trim().orEmpty()
        if (text.isBlank()) return ""
        return Regex("\\d+(?:\\.\\d+)?").find(text)?.value.orEmpty()
    }

    /** task-work 页里是否还有「重做」入口（服务端按剩余重做次数决定是否渲染） */
    fun parseRedoable(html: String): Boolean =
        html.contains("onclick=\"redo()\"") || html.contains("onclick='redo()'")

    /** 首次作答时编号可能尚未分配。 */
    fun validAnswerId(value: String?): String = value?.trim()?.takeIf {
        it.all(Char::isDigit) && it.any { digit -> digit != '0' }
    }.orEmpty()

    fun workAnswerId(url: String): String =
        validAnswerId(Regex("[?&]workAnswerId=(\\d+)(?:[&#]|$)").find(url)?.groupValues?.get(1))

    // ------------------------------------------------------------ 题型映射

    /** 作业题型码 → 章节测验题型码；8（其它）和未知类型都归到 4（简答） */
    fun normalizeType(raw: Int): Int = when (raw) {
        0, 1, 2, 3 -> raw
        4 -> 4
        else -> 4
    }

    fun typeCodeOf(name: String): Int = when {
        name.contains("判断") || name.contains("正误") || name.contains("是非") || name.contains("对错") -> 3
        name.contains("单选") -> 0
        name.contains("多选") || name.contains("不定项") -> 1
        name.contains("填空") -> 2
        else -> 4 // 简答 / 论述 / 名词解释 / 计算 / 其它
    }
}
