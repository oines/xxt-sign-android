package com.xxt.sign.net

import org.json.JSONArray
import org.json.JSONObject

internal data class ActivePage(val items: List<JSONObject>, val complete: Boolean)
internal class SignReadError(message: String, val ended: Boolean = false) : Exception(message)

internal object SignData {
    private fun JSONObject.id(name: String): String = if (isNull(name)) "" else optString(name).trim()

    fun activities(array: JSONArray): ActivePage {
        val items = linkedMapOf<String, JSONObject>()
        var complete = true
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i)
            if (item == null) { complete = false; continue }
            val type = item.optInt("activeType", CxApi.TYPE_ACTIVITY_SIGN)
            if (type != CxApi.TYPE_ACTIVITY_SIGN && type != CxApi.TYPE_ACTIVITY_SIGN_OUT) continue
            val status = item.optInt("status", -1)
            if (status < 0) { complete = false; continue }
            if (status != 1) continue
            val aid = item.id("id").ifBlank { item.id("activePrimaryId") }
            if (aid.isBlank() || !aid.all(Char::isDigit) || aid == "0") { complete = false; continue }
            items[aid] = item.put("id", aid)
        }
        return ActivePage(items.values.toList(), complete)
    }

    private fun data(response: Resp, label: String): JSONObject {
        if (response.code !in 200..299) throw SignReadError("$label 请求失败（HTTP ${response.code}）")
        val root = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw SignReadError("$label 响应格式异常")
        if (root.has("result") && root.optString("result") !in setOf("1", "true")) {
            throw SignReadError("$label 读取失败，请检查活动状态或账号权限")
        }
        return if (!root.has("data")) root else root.optJSONObject("data")
            ?: throw SignReadError("$label 数据为空")
    }

    fun detail(response: Resp, requested: String): JSONObject {
        val detail = data(response, "签到详情")
        if (requested.isBlank() || !requested.all(Char::isDigit) || requested == "0" ||
            listOf("id", "activePrimaryId").any { key -> detail.id(key).let { it.isNotBlank() && it != requested } }) {
            throw SignReadError("活动编号不一致，请重新检测")
        }
        if (detail.optInt("otherId", -1) < 0) throw SignReadError("未能确认签到类型，请重新检测")
        return detail.put("id", requested)
    }

    private val infoKeys = listOf("otherId", "ifphoto", "ifPhoto", "ifopenAddress", "ewmRefreshTime",
        "ifNeedVCode", "openCheckFaceFlag", "ifrefreshewm", "openPreventCheatFlag")

    fun info(response: Resp, aid: String): JSONObject {
        val info = data(response, "活动设置")
        if (info.id("id").let { it.isNotBlank() && it != aid }) throw SignReadError("活动设置编号不一致，请重新检测")
        if (info.optInt("status", 1) != 1) throw SignReadError("活动已结束或未开放", ended = true)
        if (infoKeys.none { !info.isNull(it) && info.optInt(it, -1) >= 0 }) {
            throw SignReadError("活动设置不完整，请重新检测")
        }
        return info
    }
}
