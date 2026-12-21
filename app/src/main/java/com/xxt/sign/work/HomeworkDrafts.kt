package com.xxt.sign.work

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 只保存本机尚未同步的选项，不保存网络表单或凭据。 */
class HomeworkDrafts(context: Context, account: String, course: HomeworkCourse, work: String) {
    private val prefs = context.getSharedPreferences("homework_drafts", Context.MODE_PRIVATE)
    private val key = "$account:${course.key}:$work"
    private val pending = "pending:$key"

    var awaitingConfirmation: Boolean
        get() = prefs.getBoolean(pending, false)
        set(value) { prefs.edit().putBoolean(pending, value).apply() }

    fun clear() { prefs.edit().remove(key).apply() }

    fun save(record: String, questions: Collection<HomeworkQuestion>, answers: Map<String, String>, dirty: Set<String>) {
        if (dirty.isEmpty()) return clear()
        val rows = JSONArray()
        for (q in questions) {
            if (q.qid !in dirty) continue
            rows.put(JSONObject().put("index", q.pageIndex).put("id", q.qid)
                .put("type", q.type).put("options", signature(q)).put("value", answers.getValue(q.qid)))
        }
        prefs.edit().putString(key, JSONObject().put("record", record).put("rows", rows).toString()).apply()
    }

    // 完整核对后一次性恢复，失败时保留原草稿，不把它套在另一份作答上。
    suspend fun restore(record: String, read: suspend (Int) -> HomeworkQuestion): Map<String, String> {
        val data = prefs.getString(key, null)?.let { JSONObject(it) } ?: return emptyMap()
        val owner = data.getString("record")
        if (owner.isNotBlank() && owner != record) return emptyMap()
        val rows = data.getJSONArray("rows")
        val restored = mutableMapOf<String, String>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val q = read(row.getInt("index"))
            check(q.qid == row.getString("id") && q.type == row.getInt("type") && q.valuesKnown &&
                signature(q) == row.getString("options")) { "草稿与当前题目不一致" }
            restored[q.qid] = row.getString("value")
        }
        return restored
    }

    private fun signature(q: HomeworkQuestion) =
        JSONArray(listOf(q.stem) + q.options.flatMap { listOf(it.key, it.text) }).toString()
}
