package com.xxt.sign.net

import com.xxt.sign.sign.SignEngine
import com.xxt.sign.sign.SignPlanner
import okhttp3.Headers
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class SignDataTest {
    private fun response(body: String, code: Int = 200) = Resp(code, body, Headers.Builder().build())

    @Test fun brokenItemsDoNotHideValidSignInOrSignOut() {
        val page = SignData.activities(JSONArray("""[
            {"status":1,"activeType":2,"id":"123"},null,{"id":99},
            {"activeType":74,"status":1,"activePrimaryId":456},
            {"status":1,"id":"123"},{"status":2,"id":100},{"activeType":8,"status":1,"id":101}
        ]"""))
        assertFalse(page.complete)
        assertEquals(listOf("123", "456"), page.items.map { it.getString("id") })
        assertTrue(SignData.activities(JSONArray()).complete)
    }

    @Test fun detailInheritsOnlyTheRequestedIdAndRejectsConflictingIds() {
        val valid = response("""{"data":{"otherId":2,"id":""}}""")
        assertEquals("456", SignData.detail(valid, "456").getString("id"))
        val conflict = response("""{"id":456,"activePrimaryId":123,"otherId":2}""")
        assertThrows(SignReadError::class.java) { SignData.detail(conflict, "456") }
        assertThrows(SignReadError::class.java) { SignData.detail(response("{}", 403), "456") }
    }

    @Test fun failedOrIncompleteActivityInfoCannotBecomeAnEmptySetOfFlags() {
        for (invalid in listOf(response("{}"), response("<html>login</html>"), response("{}", 500),
            response("""{"result":0,"data":{"ifNeedVCode":0}}"""), response("""{"result":1,"data":{}}"""),
            response("""{"result":1,"data":{"id":2,"otherId":2}}"""))) {
            assertThrows(SignReadError::class.java) { SignData.info(invalid, "1") }
        }
        val valid = response("""{"result":1,"data":{"id":1,"ifNeedVCode":1,"otherId":2}}""")
        assertEquals(1, SignData.info(valid, "1").getInt("ifNeedVCode"))
    }

    @Test fun preSignTerminalStatusTakesPriorityOverManualPrompt() {
        val page = """<div class='result' id = 'statuscontent'><span>签到成功</span></div>"""
        val hint = CxApi.extractStatusContent(page)
        assertEquals("签到成功", hint)
        for (msg in listOf(hint, "您已签到过了", "签退成功", "已签退")) {
            assertTrue(SignResponse.preflight(msg, true, false) is SignOutcome.Done)
        }
        assertTrue(SignResponse.preflight(null, true, false) is SignOutcome.NeedCaptcha)
        assertNull(SignResponse.preflight(null, true, true))
        assertNull(SignResponse.preflight(null, false, false))
        assertTrue(SignResponse.classify("签到环境异常，请重新进入签到页") is SignOutcome.Failed)
        assertTrue(SignResponse.classify("签到失败，请重新扫描。") is SignOutcome.Failed)
    }

    @Test fun summarySeparatesUnconfirmedAndCancelledRequestsFromFailures() {
        val states = listOf(SignEngine.SignStatus.DONE, SignEngine.SignStatus.UNKNOWN, SignEngine.SignStatus.CANCELLED)
        val results = states.map { SignEngine.Outcome("a", "", "", it == SignEngine.SignStatus.DONE, it) }
        val text = SignPlanner.summary(results)
        assertTrue(text.contains("成功 1/3"))
        assertTrue(text.contains("待核实 1"))
        assertTrue(text.contains("取消或超时 1"))
        assertFalse(text.contains("失败"))
    }
}
