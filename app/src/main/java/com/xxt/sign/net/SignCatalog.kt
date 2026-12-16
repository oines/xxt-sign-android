package com.xxt.sign.net

import com.xxt.sign.study.StudyParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class CourseCatalog(val courses: List<Course>, val complete: Boolean)

/** 先到的课堂立即开始查活动。只有完整结果可缓存，补充来源故障时仍交付可用课堂。 */
internal class SignCatalog(private val session: CxSession) {
    private val web = session.pcClient.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
    private val mobile = session.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
    private val interaction = "https://mooc2-ans.chaoxing.com/mooc2-ans/visit/interaction"
    private val headers = mapOf("Referer" to "$interaction?moocDomain=https://mooc1-1.chaoxing.com/mooc-ans")

    suspend fun load(force: Boolean, onCourse: (Course) -> Unit): CourseCatalog = withContext(Dispatchers.IO) {
        val uid = session.uid
        if (force && uid.isNotBlank()) CourseCache.invalidate(uid)
        if (!force && uid.isNotBlank()) CourseCache.get(uid)?.let { cached ->
            cached.forEach(onCourse)
            return@withContext CourseCatalog(cached, true)
        }
        val found = linkedMapOf<String, Course>()
        fun add(course: Course) {
            val first = synchronized(found) {
                val previous = found[course.key]
                if (previous == null || previous.name.isBlank()) found[course.key] = course
                previous == null
            }
            if (first) onCourse(course)
        }
        val primary = async {
            readPage {
                val data = JSONObject(mobile.get("https://mooc1-api.chaoxing.com/mycourse/backclazzdata?view=json&rss=1").page())
                check(data.optString("result") !in setOf("false", "0"))
                val channels = data.getJSONArray("channelList")
                var primaryCount = 0
                var complete = true
                for (i in 0 until channels.length()) {
                    val item = channels.optJSONObject(i)?.optJSONObject("content")
                    val courses = item?.optJSONObject("course")?.optJSONArray("data")
                    if (item == null || courses == null) {
                        if (item == null || item.has("course")) complete = false
                        continue
                    }
                    if (courses.length() == 0) complete = false
                    for (j in 0 until courses.length()) {
                        val course = courses.optJSONObject(j)
                        val id = course?.optString("id").orEmpty()
                        val clazz = item.optString("id")
                        if (!validId(id) || !validId(clazz)) { complete = false; continue }
                        primaryCount++
                        add(Course(id, clazz, course?.optString("name").orEmpty().ifBlank { item.optString("name") }))
                    }
                }
                complete && (channels.length() == 0 || primaryCount > 0)
            }
        }
        val folders = async {
            readPage {
                val index = web.get(interaction, headers).page()
                check(index.contains("file-list") || index.contains("course") || index.contains("课程"))
                val slots = Semaphore(3)
                coroutineScope {
                    (listOf("0") + StudyParser.parseFolders(index)).distinct().map { id ->
                        async { slots.withPermit { readPage { folder(id, ::add) } } }
                    }.awaitAll().all { it }
                }
            }
        }
        val primaryOk = primary.await()
        val webOk = folders.await()
        if (!webOk) readPage { folder("0", ::add, legacy = true) }
        currentCoroutineContext().ensureActive()
        val result = CourseCatalog(found.values.toList(), primaryOk && webOk)
        if (uid.isNotEmpty() && result.complete && result.courses.isNotEmpty()) CourseCache.put(uid, result.courses)
        result
    }

    private fun folder(id: String, add: (Course) -> Unit, legacy: Boolean = false): Boolean {
        val html = (if (legacy) mobile.postForm("https://mooc1-1.chaoxing.com/visit/courselistdata",
            mapOf("courseType" to "1", "courseFolderId" to id, "courseFolderSize" to "0"),
            mapOf("X-Requested-With" to "XMLHttpRequest"))
        else web.postForm("https://mooc2-ans.chaoxing.com/mooc2-ans/visit/courselistdata",
            mapOf("courseType" to "1", "courseFolderId" to id, "query" to "", "superstarClass" to "0"), headers)
        ).page().replace("&amp;", "&")
        val items = StudyParser.parseCourses(html).filter { validId(it.courseId) && validId(it.clazzId) }
        items.forEach { add(Course(it.courseId, it.clazzId, it.title)) }
        var parsed = items.isNotEmpty()
        for (match in COURSE_ID.findAll(html)) {
            val (course, clazz) = match.destructured
            if (validId(course) && validId(clazz)) {
                add(Course(course, clazz))
                parsed = true
            }
        }
        if (parsed && !legacy) {
            val visible = org.jsoup.Jsoup.parse(html).select("div.course:not(:has(.not-open-tip))").size
            if (visible > items.size) return false
        }
        return parsed || html.contains("暂无课程") || html.contains("暂无相关课程")
    }

    private fun Resp.page(): String {
        check(code == 200 && body.isNotBlank() && !finalUrl.contains("passport2.chaoxing.com"))
        return body
    }

    private suspend fun readPage(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    companion object {
        private val COURSE_ID = Regex("(?:course_|courseid=)([0-9]+)(?:_|&[^\\s\\\"'<>]*?clazzid=)([0-9]+)", RegexOption.IGNORE_CASE)
        private fun validId(value: String) = value.isNotEmpty() && value != "0" && value.all(Char::isDigit)
    }
}
