package com.xxt.sign.work

import org.junit.Assert.*
import org.junit.Test

class QuizAndHomeworkRegressionTest {
    private val single = WorkQuestion("1", 0, "题干", "ABCD".map { WorkOption(it.toString(), "选项$it") })

    @Test fun errorTextDoesNotPickAnOption() {
        for (message in listOf("Bad Request", "API Error", "Access Denied", "Answer: Z")) {
            assertNull(AnswerNormalizer.normalize(message, single))
            assertNull(AnswerNormalizer.normalize(message, single.copy(type = 1)))
        }
        assertEquals("D", AnswerNormalizer.normalize("Answer: D", single))
        assertEquals("false", AnswerNormalizer.normalize("不正确", single.copy(type = 3)))
    }

    private fun question(type: Int, controls: String) = HomeworkParser.parseQuestion(
        """<div class="singleQuesId" data="456">
            <form id="submitTest"><input name="type456" value="$type">$controls</form>
            </div>""", "123"
    )!!

    @Test fun missingPageIndicatorDoesNotProveSingleQuestion() {
        val q = question(3, """<input name="answer456" value=""><span data="1"></span>""")
        assertFalse(q.totalKnown)
        assertFalse(q.valuesKnown)
    }

    @Test fun judgeHonoursActualLabelsRatherThanNumericConvention() {
        val q = question(3, """
            <label><input type="radio" name="answer456" value="0">正确</label>
            <label><input type="radio" name="answer456" value="1">错误</label>
        """)
        assertTrue(q.valuesKnown)
        assertEquals("0", q.options.single { it.text == "正确" }.key)
    }

    @Test fun sameNameCheckboxesKeepAllCheckedValues() {
        val q = question(1, """
            <input type="checkbox" name="answers456" value="A" checked>
            <input type="checkbox" name="answers456" value="B">
            <input type="checkbox" name="answers456" value="C" checked>
        """)
        assertTrue(q.repeatedAnswerField)
        assertEquals("AC", q.formFields[q.answerField])
    }

    @Test fun mixedChapterDoesNotCompleteOnLastSuccess() {
        val result = QuizAutoRunner.ChapterResult(mapOf(
            "first" to QuizOutcome.FAILED, "last" to QuizOutcome.SUBMITTED
        ))
        assertFalse(result.complete)
        assertFalse(QuizAutoRunner.ChapterResult(mapOf("first" to QuizOutcome.SAVED)).complete)
        assertTrue(QuizAutoRunner.ChapterResult(mapOf("first" to QuizOutcome.ALREADY)).complete)
    }
}
