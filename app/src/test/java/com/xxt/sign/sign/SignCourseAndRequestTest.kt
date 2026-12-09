package com.xxt.sign.sign

import com.xxt.sign.net.Course
import com.xxt.sign.net.CxApi
import com.xxt.sign.net.QrParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁定本次排查实锤修复的几处签到请求问题：
 *  1. `signDetail` 返回空 `courseId` 时不覆盖检测阶段拿到的 `courseId` / `classId` / 课程名；
 *  2. `preSign` URL 组装正确（同时作为 `stuSignajax` 的 `Referer`）；
 *  3. `ifopenAddress=0` 的二维码/普通签到不触发位置获取与位置字段提交；
 *  4. `/widget/sign/e?id=...&c=...&enc=...` 格式二维码可正确解出 `aid` / `code` / `enc`。
 */
class SignCourseAndRequestTest {

    @Test
    fun resolveCourseKeepsFallbackWhenSignDetailHasEmptyCourseId() {
        val detail = JSONObject()
            .put("id", 900001L)
            .put("courseId", "")
            .put("clazzId", 153393535)
        val detected = Course(courseId = "241318224", classId = "153393535", name = "Linux操作系统")

        val resolved = SignEngine.resolveCourse(detail, detected)
        assertEquals("241318224", resolved.courseId)
        assertEquals("153393535", resolved.classId)
        assertEquals("Linux操作系统", resolved.name)
    }

    @Test
    fun resolveCourseSupportsClassIdAndNullPlaceholders() {
        val detail = JSONObject()
            .put("courseId", "null")
            .put("clazzId", 0)
            .put("classId", "300002")
        val detected = Course(courseId = "200001", classId = "999999", name = "高等数学")

        val resolved = SignEngine.resolveCourse(detail, detected)
        assertEquals("200001", resolved.courseId)
        assertEquals("300002", resolved.classId)
        assertEquals("高等数学", resolved.name)
    }

    @Test
    fun buildPreSignUrlCarriesRealCourseClassAidAndEncodedRcode() {
        val rcode = "https://mobilelearn.chaoxing.com/widget/sign/e?id=900001&c=262171&enc=ABCD1234"
        val url = CxApi.buildPreSignUrl(
            courseId = "241318224",
            classId = "153393535",
            aid = "900001",
            uid = "10086",
            appType = CxApi.APP_TYPE_SCAN,
            rcode = rcode
        )
        assertTrue(url.startsWith("https://mobilelearn.chaoxing.com/newsign/preSign?"))
        assertTrue(url.contains("courseId=241318224"))
        assertTrue(url.contains("classId=153393535"))
        assertTrue(url.contains("activePrimaryId=900001"))
        assertTrue(url.contains("appType=15"))
        assertTrue(url.contains("uid=10086"))
        assertTrue(url.contains("&rcode=https%3A%2F%2F"))

        val withoutRcode = CxApi.buildPreSignUrl("241318224", "153393535", "900001", "10086", 0, null)
        assertFalse(withoutRcode.contains("&rcode="))
    }

    @Test
    fun requiresLocationOnlyWhenLocationTypeOrOpenAddressEnabled() {
        val qrInfoNoAddr = JSONObject().put("otherId", CxApi.TYPE_QRCODE).put("ifopenAddress", 0)
        val qrInfoWithAddr = JSONObject().put("otherId", CxApi.TYPE_QRCODE).put("ifopenAddress", 1)
        val detailNoRange = JSONObject().put("ifGetRange", 0)
        val detailWithRange = JSONObject().put("ifGetRange", 1)

        assertFalse(CxApi.requiresLocation(CxApi.TYPE_QRCODE, qrInfoNoAddr, detailNoRange))
        assertTrue(CxApi.requiresLocation(CxApi.TYPE_QRCODE, qrInfoWithAddr, detailNoRange))
        assertTrue(CxApi.requiresLocation(CxApi.TYPE_LOCATION, qrInfoNoAddr, detailNoRange))
        assertTrue(CxApi.requiresLocation(CxApi.TYPE_QRCODE, null, detailWithRange))
        assertFalse(CxApi.requiresLocation(CxApi.TYPE_QRCODE, null, detailNoRange))
    }

    @Test
    fun qrParserExtractsCParamFromWidgetSignUrl() {
        val p = QrParser.parse(
            "https://mobilelearn.chaoxing.com/widget/sign/e?id=900001&c=262171&enc=FD8A9B0C&t=1"
        )
        assertTrue(p.usable)
        assertEquals("900001", p.aid)
        assertEquals("262171", p.code)
        assertEquals("FD8A9B0C", p.enc)

        val p2 = QrParser.parse("SIGNIN:aid=900002&source=15&Code=654321&enc=EEFF0011")
        assertEquals("900002", p2.aid)
        assertEquals("654321", p2.code)
        assertEquals("EEFF0011", p2.enc)
    }
}
