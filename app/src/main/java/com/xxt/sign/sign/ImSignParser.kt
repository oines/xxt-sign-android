package com.xxt.sign.sign

import com.xxt.sign.net.CxApi
import org.json.JSONObject
import java.net.URLDecoder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 环信 IM 登录凭据（由 `userLogin4Uname.do` 获取并解密）。
 * 明文口令仅保存在内存，用于登录环信 SDK，不落盘、不写日志。
 */
data class ImCredentials(
    val username: String,
    val password: String
)

/**
 * 环信群聊推送的课程签到 / 签退卡片解析结果。
 * 对应官方学习通 App 的 `message.ext.attachment.att_chat_course`。
 */
data class ImSignNotice(
    val aid: String,
    val atype: Int,
    val courseId: String,
    val classId: String,
    val courseName: String,
    val title: String,
    val subTitle: String,
    val atypeName: String,
    val url: String = "",
    val attachmentType: Int = -1,
    val receivedAt: Long = System.currentTimeMillis()
) {
    val isSignOut: Boolean get() = atype == CxApi.TYPE_ACTIVITY_SIGN_OUT

    val courseKey: String
        get() = if (courseId.isNotBlank() && classId.isNotBlank()) "$courseId:$classId" else ""

    /** 卡片标题里的活动名（"位置签到" / "手势签到" / "签退" …） */
    val typeLabel: String
        get() = title.ifBlank { atypeName }.ifBlank { if (isSignOut) "签退" else "签到" }

    val displayTitle: String
        get() = "${courseName.ifBlank { "课程" }} · $typeLabel"
}

/**
 * 环信 IM 协议的纯 Kotlin 解析与加解密工具（不碰 Android / SDK，可直接跑 JVM 单测）。
 */
object ImSignParser {

    /** 环信 AppKey（学习通官方固定值） */
    const val EASEMOB_APP_KEY = "cx-dev#cxstudy"

    /** `userLogin4Uname.do` 下发的 `imAccount.password` 所用 DES 密钥（学习通官方固定值） */
    private val IM_DES_KEY = "SL2(M/eD".toByteArray(Charsets.UTF_8)

    /** `attachment` 里 `attachmentType == 15` 表示「课程活动卡片」 */
    private const val ATTACHMENT_TYPE_COURSE_ACTIVITY = 15

    /**
     * 解密 `userLogin4Uname.do` 返回的十六进制 DES 密文（DES/ECB/PKCS5Padding）。
     */
    fun decryptImPassword(encryptedHex: String): String {
        val hex = encryptedHex.trim()
        require(hex.isNotEmpty()) { "IM 加密口令为空" }
        val bytes = hexToBytes(hex)
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(IM_DES_KEY, "DES"))
        val plain = String(cipher.doFinal(bytes), Charsets.UTF_8)
        require(plain.isNotEmpty()) { "IM 口令解密结果为空" }
        return plain
    }

    /**
     * 兼容已解密或短明文口令：长十六进制串先按 DES 解密，失败再回退原文。
     */
    fun resolveImPassword(rawPassword: String): String {
        val trimmed = rawPassword.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.length >= 16 && trimmed.length % 2 == 0 && trimmed.all { it.isHexDigit() }) {
            runCatching { decryptImPassword(trimmed) }.getOrDefault(trimmed)
        } else {
            trimmed
        }
    }

    /**
     * 从 `https://sso.chaoxing.com/apis/login/userLogin4Uname.do` 的响应 JSON 提取环信登录凭据。
     *
     * `result` 服务端有时给数字 1、有时给 `true`，两种都认。
     */
    fun parseUserLoginCredentials(body: String, fallbackUid: String = ""): ImCredentials? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val ok = when (val r = root.opt("result")) {
            is Boolean -> r
            is Number -> r.toInt() == 1
            is String -> r == "1" || r.equals("true", ignoreCase = true)
            else -> false
        }
        if (!ok) return null

        val msg = root.optJSONObject("msg") ?: return null
        val imAccount = msg.optJSONObject("accountInfo")?.optJSONObject("imAccount") ?: return null
        val rawPassword = imAccount.optString("password").trim()
        if (rawPassword.isBlank()) return null

        val username = sequenceOf(
            imAccount.optString("username"),
            imAccount.optString("userName"),
            msg.optString("uid"),
            msg.optString("puid"),
            fallbackUid
        ).map { it.trim() }.firstOrNull { it.isNotBlank() && it != "0" && it != "null" }
            ?: return null

        val password = resolveImPassword(rawPassword)
        if (password.isBlank()) return null
        return ImCredentials(username = username, password = password)
    }

    /**
     * 解析环信消息 `ext["attachment"]`。
     * 兼容 `JSONObject`、`Map<*, *>` 或 JSON 字符串三种形态。
     */
    fun parseAttachment(attachmentValue: Any?, receivedAt: Long = System.currentTimeMillis()): ImSignNotice? {
        val obj = toJsonObject(attachmentValue) ?: return null
        return parseAttachmentJson(obj, receivedAt)
    }

    /**
     * 解析课程活动卡片。
     *
     * **只要出现 `att_chat_course` 就按课程卡片处理**，不依赖 `attachmentType == 15`
     * —— 官方报文里这个字段时有时无，拿它当硬门禁会让推送被静默丢掉。
     * `attachmentType` 只拿来做日志（见调用方）。
     */
    fun parseAttachmentJson(attachObject: JSONObject, receivedAt: Long = System.currentTimeMillis()): ImSignNotice? {
        val attachmentType = attachObject.optInt("attachmentType", -1)
        val courseAtt = attachObject.optJSONObject("att_chat_course") ?: return null
        if (attachmentType != -1 && attachmentType != ATTACHMENT_TYPE_COURSE_ACTIVITY) {
            // 不是课程卡片就交给上层记日志，这里仍然返回 null
            return null
        }

        val url = courseAtt.optString("url").trim().ifBlank { courseAtt.optString("pcUrl").trim() }
        val aid = courseAtt.optString("aid").trim()
            .takeIf { it.isNotBlank() && it != "0" && it != "null" }
            ?: extractQueryParam(url, "activeId", "activePrimaryId", "aid")
            ?: return null

        val atype = courseAtt.optInt("atype", -1)
        val title = courseAtt.optString("title").trim()
        val subTitle = courseAtt.optString("subTitle").trim()
        val atypeName = courseAtt.optString("atypeName").trim()

        if (!isSignActivity(atype, url, title, atypeName)) return null

        val courseInfo = courseAtt.optJSONObject("courseInfo")
        val courseId = courseInfo?.optString("courseid").orEmpty().trim()
            .takeIf { it.isNotBlank() && it != "0" && it != "null" }
            ?: extractQueryParam(url, "courseId", "courseid").orEmpty()
        val classId = courseInfo?.optString("classid").orEmpty().trim()
            .takeIf { it.isNotBlank() && it != "0" && it != "null" }
            ?: extractQueryParam(url, "classId", "classid", "clazzId", "clazzid").orEmpty()
        val courseName = courseInfo?.optString("coursename").orEmpty().trim()
            .takeIf { it.isNotBlank() && it != "null" }
            .orEmpty()

        return ImSignNotice(
            aid = aid,
            atype = atype,
            courseId = courseId,
            classId = classId,
            courseName = courseName,
            title = title,
            subTitle = subTitle,
            atypeName = atypeName,
            url = url,
            attachmentType = attachmentType,
            receivedAt = receivedAt
        )
    }

    /**
     * `atype == 2` 为签到，`atype == 74` 为签退；
     * 少数旧版活动 `atype == 0` 时按 URL / 文案兜底判断是否为签到/签退。
     */
    fun isSignActivity(atype: Int, url: String, title: String, atypeName: String): Boolean = when (atype) {
        CxApi.TYPE_ACTIVITY_SIGN, CxApi.TYPE_ACTIVITY_SIGN_OUT -> true
        0 -> {
            val lowerUrl = url.lowercase()
            lowerUrl.contains("sign") ||
                title.contains("签到") || title.contains("签退") ||
                atypeName.contains("签到") || atypeName.contains("签退")
        }
        else -> false
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "十六进制长度必须是偶数" }
        return ByteArray(clean.length / 2) { i ->
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "包含非十六进制字符" }
            ((hi shl 4) or lo).toByte()
        }
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun toJsonObject(value: Any?): JSONObject? = when (value) {
        null -> null
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        is Map<*, *> -> runCatching {
            val mapped = LinkedHashMap<String, Any?>()
            value.forEach { (k, v) -> if (k != null) mapped[k.toString()] = v }
            JSONObject(mapped)
        }.getOrNull()
        else -> runCatching { JSONObject(value.toString()) }.getOrNull()
    }

    private fun extractQueryParam(url: String, vararg names: String): String? {
        val qIdx = url.indexOf('?')
        if (qIdx < 0) return null
        val query = url.substring(qIdx + 1).substringBefore('#')
        val pairs = query.split('&')
        for (pair in pairs) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq)
            if (names.any { it.equals(key, ignoreCase = true) }) {
                val rawVal = pair.substring(eq + 1)
                val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
                if (decoded.isNotBlank() && decoded != "0" && decoded != "null") return decoded
            }
        }
        return null
    }
}
