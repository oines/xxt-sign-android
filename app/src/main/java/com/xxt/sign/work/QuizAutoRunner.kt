package com.xxt.sign.work

import com.xxt.sign.core.LogStore
import com.xxt.sign.study.StudyApi
import com.xxt.sign.study.StudyCourse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 每轮只遍历启动时的勾选快照。每章所有试卷均有明确结果后才更新章节。 */
class QuizAutoRunner(
    private val study: StudyApi,
    private val execute: suspend (WorkJob) -> QuizResult
) {
    data class ChapterResult(
        val papers: Map<String, QuizOutcome> = emptyMap(),
        val error: String = "",
        val finished: Boolean = false
    ) {
        val complete get() = finished || (papers.isNotEmpty() && papers.values.all { it.completed })
        val label get() = when {
            error.isNotBlank() -> error
            finished -> "已完成"
            else -> papers.values.groupingBy { it }.eachCount().entries.joinToString(" · ") {
                if (papers.size == 1) it.key.label else "${it.key.label} ${it.value}"
            }
        }
    }

    suspend fun runSelected(
        course: StudyCourse, selected: Set<String>,
        onChapter: (String, ChapterResult) -> Unit
    ) {
        if (selected.isEmpty()) return
        val chapters = try {
            study.getChapters(course).associateBy { it.id }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            currentCoroutineContext().ensureActive()
            LogStore.add("[做题] ${course.title}：章节读取失败，${e.message}", false)
            emptyMap()
        }
        for (id in selected) {
            currentCoroutineContext().ensureActive()
            val chapter = chapters[id]
            if (chapter == null || chapter.finished) {
                onChapter(id, if (chapter == null) ChapterResult(error = "未读到章节")
                    else ChapterResult(finished = true))
                continue
            }
            val jobs = try {
                study.getWorkJobs(course, chapter).filter { it.isQuiz }.distinctBy { it.key }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                currentCoroutineContext().ensureActive()
                LogStore.add("[做题] ${chapter.title}：${e.message}", false)
                onChapter(id, ChapterResult(error = "读取失败，请刷新"))
                continue
            }
            if (jobs.isEmpty()) {
                onChapter(id, ChapterResult(error = "未找到所选测验，请刷新"))
                continue
            }
            val results = linkedMapOf<String, QuizOutcome>()
            for (job in jobs) {
                currentCoroutineContext().ensureActive()
                val outcome = try {
                    execute(job).outcome
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    currentCoroutineContext().ensureActive()
                    LogStore.add("[做题] ${chapter.title}：${e.message}", false)
                    QuizOutcome.FAILED
                }
                results[job.key] = outcome
            }
            currentCoroutineContext().ensureActive()
            onChapter(id, ChapterResult(results))
        }
    }
}
