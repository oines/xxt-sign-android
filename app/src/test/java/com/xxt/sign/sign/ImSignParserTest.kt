package com.xxt.sign.sign

import com.xxt.sign.net.CxApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 环信 IM 秒弹协议层单测：DES 口令解密、`userLogin4Uname.do` 解析、
 * `att_chat_course` 签到/签退卡片解析、历史消息过滤与 aid 去重。
 */
class ImSignParserTest {

    private fun encryptDesHex(plain: String): String {
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("SL2(M/eD".toByteArray(Charsets.UTF_8), "DES"))
        return cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    @Test
    fun decryptsChaoxingImPasswordWithOfficialDesKey() {
        val hex = encryptDesHex("cx_im_secret_123456")
        assertEquals("cx_im_secret_123456", ImSignParser.decryptImPassword(hex))
        assertEquals("cx_im_secret_123456", ImSignParser.resolveImPassword(hex))
        // 短明文直接透传
        assertEquals("plain123", ImSignParser.resolveImPassword("plain123"))
    }

    @Test
    fun parsesUserLogin4UnameCredentials() {
        val encPwd = encryptDesHex("my-easemob-pass")
        val json = JSONObject().apply {
            put("result", 1)
            put("msg", JSONObject().apply {
                put("uid", 22334455)
                put("accountInfo", JSONObject().apply {
                    put("imAccount", JSONObject().apply {
                        put("username", "22334455")
                        put("password", encPwd)
                    })
                })
            })
        }.toString()

        val creds = ImSignParser.parseUserLoginCredentials(json)
        assertNotNull(creds)
        assertEquals("22334455", creds!!.username)
        assertEquals("my-easemob-pass", creds.password)

        // result != 1 或缺失 imAccount 必须返回 null
        assertNull(ImSignParser.parseUserLoginCredentials("""{"result":0,"msg":{}}"""))
        assertNull(ImSignParser.parseUserLoginCredentials("""{"result":1,"msg":{"uid":1}}"""))
    }

    @Test
    fun parsesSignInAndSignOutCourseAttachments() {
        val signInJson = JSONObject().apply {
            put("attachmentType", 15)
            put("att_chat_course", JSONObject().apply {
                put("aid", 987654321L)
                put("atype", CxApi.TYPE_ACTIVITY_SIGN)
                put("title", "位置签到")
                put("subTitle", "19:50")
                put("atypeName", "签到")
                put("courseInfo", JSONObject().apply {
                    put("courseid", 200100L)
                    put("classid", 300200)
                    put("coursename", "高等数学")
                })
            })
        }

        val notice = ImSignParser.parseAttachment(signInJson, receivedAt = 1_700_000_000_000L)
        assertNotNull(notice)
        assertEquals("987654321", notice!!.aid)
        assertEquals("200100", notice.courseId)
        assertEquals("300200", notice.classId)
        assertEquals("高等数学", notice.courseName)
        assertFalse(notice.isSignOut)
        assertEquals("高等数学 · 位置签到", notice.displayTitle)

        // 字符串形态与签退（atype == 74）同样能解析
        val signOutStr = JSONObject().apply {
            put("attachmentType", 15)
            put("att_chat_course", JSONObject().apply {
                put("aid", "556677")
                put("atype", CxApi.TYPE_ACTIVITY_SIGN_OUT)
                put("atypeName", "签退")
                put("url", "https://mobilelearn.chaoxing.com/widget/sign/e?courseId=111&classId=222&activeId=556677")
            })
        }.toString()

        val signOut = ImSignParser.parseAttachment(signOutStr)
        assertNotNull(signOut)
        assertTrue(signOut!!.isSignOut)
        assertEquals("111", signOut.courseId)
        assertEquals("222", signOut.classId)
    }

    @Test
    fun ignoresNonSignAttachments() {
        // 直播活动（atype=4）不是签到
        val live = JSONObject().apply {
            put("attachmentType", 15)
            put("att_chat_course", JSONObject().apply {
                put("aid", 12345L)
                put("atype", 4)
                put("title", "课堂直播")
            })
        }
        assertNull(ImSignParser.parseAttachment(live))

        // 非课程活动卡片（attachmentType != 15）
        val other = JSONObject().apply {
            put("attachmentType", 19)
            put("att_chat_course", JSONObject().apply {
                put("aid", 12345L)
                put("atype", 2)
            })
        }
        assertNull(ImSignParser.parseAttachment(other))
    }

    @Test
    fun filtersStaleMessagesAndDeduplicatesAid() {
        ImPushManager.resetDedupForTest()
        val now = 1_700_000_600_000L

        assertTrue(ImPushManager.isFreshMessage(now - 30_000L, now))
        assertFalse(ImPushManager.isFreshMessage(now - ImPushManager.MAX_MSG_AGE_MS - 1_000L, now))

        assertTrue(ImPushManager.recordAidIfNew("aid_100", now))
        assertFalse(ImPushManager.recordAidIfNew("aid_100", now + 60_000L))
        assertTrue(ImPushManager.recordAidIfNew("aid_100", now + ImPushManager.DEDUP_TTL_MS + 1_000L))
    }
}
