package com.xxt.sign.core

import okhttp3.Headers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SignTraceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = tmp.newFolder("sign_trace")
        SignTrace.initForTest(dir)
    }

    @After
    fun tearDown() {
        SignTrace.initForTest(null)
    }

    @Test
    fun recordsJsonlAndStripsSensitiveHeadersAndSetCookieValues() {
        val respHeaders = Headers.Builder()
            .add("Content-Type", "text/plain;charset=UTF-8")
            .add("Set-Cookie", "cx_session=secret_val_123; Path=/; HttpOnly")
            .add("Set-Cookie", "route=node_abc; Path=/")
            .build()

        SignTrace.record(
            step = "stuSignajax",
            account = "测试同学",
            aid = "900001",
            method = "POST",
            url = "https://mobilelearn.chaoxing.com/pptSign/stuSignajax?validate=private_check",
            headers = mapOf(
                "User-Agent" to "TestUA",
                "Referer" to "https://mobilelearn.chaoxing.com/newsign/preSign?rcode=private_qr",
                "Cookie" to "secret_cookie_value",
                "Authorization" to "secret_auth_value"
            ),
            cookieNames = listOf("vc3", "fid", "vc3"),
            form = linkedMapOf(
                "activeId" to "900001",
                "courseId" to "200001",
                "latitude" to "31.895262",
                "currentFaceId" to "private_face",
                "objectId" to "private_photo",
                "locationResult" to "private_location",
                "enc2" to "private_challenge",
                "validate" to "private_proof",
                "futureField" to "private_unknown",
                "name" to "张三",
                "uid" to "10086",
                "deviceCode" to "abcdef0123456789",
                "location" to "{\"result\":\"success\",\"address\":\"一教302\"}"
            ),
            code = 200,
            finalUrl = "https://mobilelearn.chaoxing.com/pptSign/stuSignajax?enc=private_redirect",
            durationMs = 42L,
            responseHeaders = respHeaders,
            body = "validate_private_reply"
        )

        val traceFile = File(SignTrace.traceFilePath())
        assertTrue(traceFile.isFile)
        val raw = traceFile.readText(Charsets.UTF_8)
        assertFalse("不应落盘 Cookie 请求头明文", raw.contains("secret_cookie_value"))
        assertFalse("不应落盘 Authorization 明文", raw.contains("secret_auth_value"))
        assertFalse("不应落盘 Set-Cookie 明文值", raw.contains("secret_val_123"))
        assertFalse("不应落盘 Set-Cookie 明文值", raw.contains("node_abc"))

        val line = raw.trim().lines().single()
        val j = JSONObject(line)
        assertEquals("stuSignajax", j.getString("step"))
        assertEquals("900001", j.getString("aid"))
        assertEquals("POST", j.getString("method"))
        assertEquals(200, j.getInt("code"))
        assertFalse(raw.contains("private_"))
        assertFalse(j.has("body"))
        assertEquals("validate_private_reply".length, j.getInt("bodyLen"))
        assertEquals("200001", j.getJSONObject("form").getString("courseId"))
        assertEquals("***", j.getJSONObject("form").getString("latitude"))
        val form = j.getJSONObject("form")
        assertEquals("***", form.getString("name"))
        assertEquals("***", form.getString("uid"))
        assertEquals("***", form.getString("deviceCode"))
        assertEquals("***", form.getString("location"))
        assertFalse("姓名不应落盘", raw.contains("张三"))
        assertFalse("地址不应落盘", raw.contains("一教302"))
        // 账号显示名也打码
        assertEquals("测***", j.getString("account"))
        assertFalse(j.getJSONObject("headers").has("User-Agent"))
        assertFalse(j.getJSONObject("headers").has("Cookie"))
        assertFalse(j.getJSONObject("headers").has("Authorization"))

        val cookieNames = j.getJSONArray("cookieNames")
        assertEquals(2, cookieNames.length())
        assertEquals("fid", cookieNames.getString(0))
        assertEquals("vc3", cookieNames.getString(1))

        val setCookieNames = j.getJSONArray("setCookieNames")
        assertEquals(2, setCookieNames.length())
        assertEquals("cx_session", setCookieNames.getString(0))
        assertEquals("route", setCookieNames.getString(1))
    }

    @Test
    fun disabledByDefaultWritesNothing() {
        SignTrace.setEnabled(false)
        SignTrace.record(
            step = "stuSignajax",
            account = "13800001111",
            aid = "900001",
            method = "POST",
            url = "https://mobilelearn.chaoxing.com/pptSign/stuSignajax?activeId=900001",
            form = linkedMapOf("activeId" to "900001"),
            code = 200,
            body = "success"
        )
        assertFalse(File(SignTrace.traceFilePath()).exists())
        SignTrace.setEnabled(true)
    }

    @Test
    fun maskAccountKeepsPhoneEndsAndNameInitial() {
        assertEquals("138****1111", SignTrace.maskAccount("13800001111"))
        assertEquals("张***", SignTrace.maskAccount("张三"))
        assertEquals("", SignTrace.maskAccount("  "))
    }

    @Test
    fun doesNotStoreHtmlAndClearRemovesLegacyFiles() {
        SignTrace.record(
            step = "preSign",
            account = "账号A",
            aid = "900001",
            method = "GET",
            url = "https://mobilelearn.chaoxing.com/newsign/preSign?activePrimaryId=900001",
            code = 200,
            body = "<html><body>first-presign</body></html>",
            saveHtml = true
        )
        SignTrace.record(
            step = "preSign",
            account = "账号B",
            aid = "900001",
            method = "GET",
            url = "https://mobilelearn.chaoxing.com/newsign/preSign?activePrimaryId=900001",
            code = 200,
            body = "<html><body>second-presign</body></html>",
            saveHtml = true,
            statusContent = "签到成功"
        )

        val latest = File(SignTrace.lastPreSignHtmlPath())
        val backup = File(dir, "last_presign.1.html")
        assertFalse(latest.exists())
        assertFalse(backup.exists())

        val lines = File(SignTrace.traceFilePath()).readLines()
        assertEquals(2, lines.size)
        val second = JSONObject(lines[1])
        assertFalse(lines.any { it.contains("-presign") || it.contains("签到成功") })
        assertTrue(second.getBoolean("hasStatus"))
        assertFalse("preSign HTML 不应全文塞进 jsonl 的 body 字段", second.has("body"))

        latest.writeText("old")
        backup.writeText("old")
        SignTrace.clear()
        assertFalse(File(SignTrace.traceFilePath()).exists())
        assertFalse(latest.exists())
        assertFalse(backup.exists())
    }
}
