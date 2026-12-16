package com.xxt.sign.sign

import com.xxt.sign.core.Account
import com.xxt.sign.net.CxApi
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 同一活动绑定检测或推送时的账号集合，用户确认前不得换人。 */
class SignPlannerSingleTaskTest {

    private fun detected(aid: String, accounts: List<String> = listOf("a", "b")) = SignPlanner.Detected(
        aid = aid,
        courseId = "c1",
        classId = "cl1",
        courseName = "测试课程",
        otherId = CxApi.TYPE_CODE,
        isSignOut = false,
        label = "签到",
        accountIds = accounts,
        accountNames = accounts.map { "账号$it" },
        detail = JSONObject()
    )

    private fun accounts(vararg ids: String) = ids.map { Account(id = it, phone = "") }

    @Test
    fun `账号顺序发生变化仍可处理同一个活动`() {
        assertTrue(detected("1001").matches(accounts("b", "a")))
    }

    @Test
    fun `人数相同但换了一个账号必须重新检测`() {
        assertFalse(detected("1001").matches(accounts("a", "c")))
    }

    @Test
    fun `删除或增加账号后原操作失效`() {
        val task = detected("1001")
        assertFalse(task.matches(accounts("a")))
        assertFalse(task.matches(accounts("a", "b", "c")))
    }

    @Test
    fun `空账号不能执行`() {
        assertFalse(detected("1001", emptyList()).matches(emptyList()))
    }
}
