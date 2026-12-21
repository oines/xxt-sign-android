package com.xxt.sign.net

import org.json.JSONObject
import org.jsoup.Jsoup

/** 只读取明确标为本人姓名的内容，不从昵称、手机号或任意 name 字段猜测。 */
internal object LoginProfile {
    private val fields = listOf("realname", "realName", "real_name", "messageName")
    private val assignment = Regex(
        """(?:^|[^\w])["']?(?:messageName|realName|realname|real_name)["']?\s*[:=]\s*(?:"((?:\\.|[^"\\])*)"|'([^'\\]*)')"""
    )
    private val valid = Regex("""[\p{L}\p{M}][\p{L}\p{M} .·•'’\-]{0,63}""")
    private val placeholders = setOf("null", "undefined", "姓名", "真实姓名", "未设置", "未填写", "请输入真实姓名", "未实名", "未认证", "用户", "false", "true")

    fun clean(value: String?): String? = value?.replace('\u00a0', ' ')?.trim()
        ?.takeIf { valid.matches(it) && it.lowercase() !in placeholders }

    fun fromJson(root: JSONObject): String? {
        val candidates = listOfNotNull(root, root.optJSONObject("data"), root.optJSONObject("msg"))
        for (parent in candidates) {
            for (obj in listOfNotNull(parent, parent.optJSONObject("accountInfo"), parent.optJSONObject("userInfo"))) {
                for (key in fields) clean(obj.opt(key) as? String)?.let { return it }
            }
        }
        return null
    }

    fun fromHtml(html: String): String? {
        val doc = Jsoup.parse(html)
        for (field in fields) {
            for (node in doc.select("#$field, input[name=$field], .$field")) {
                clean(node.attr("value"))?.let { return it }
                clean(node.text())?.let { return it }
            }
        }
        for (script in doc.select("script")) {
            for (match in assignment.findAll(script.data())) {
                val quoted = match.groups[1]?.value
                val value = if (quoted == null) match.groupValues[2] else runCatching {
                    org.json.JSONArray("[\"$quoted\"]").getString(0)
                }.getOrNull()
                clean(value)?.let { return it }
            }
        }
        return null
    }
}
