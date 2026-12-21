package com.xxt.sign.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LoginProfileTest {
    @Test fun handlesAlternateMarkupAndNestedIdentity() {
        assertEquals("张三", LoginProfile.fromHtml("<div id='messageName'><span>张三</span></div>"))
        assertEquals("李四", LoginProfile.fromHtml("<input name='realName' value='李四'>"))
        assertEquals("王五", LoginProfile.fromHtml("<script>var messageName = '王五';</script>"))
        assertEquals("赵六", LoginProfile.fromJson(JSONObject("""{"data":{"userInfo":{"realname":"赵六"}}}""")))
    }

    @Test fun doesNotGuessFromNicknamePhoneOrPlaceholders() {
        assertNull(LoginProfile.fromJson(JSONObject("""{"nickname":"小王","name":"李四","realname":null}""")))
        assertNull(LoginProfile.fromHtml("<span id='messageName'>13800000000</span>"))
        assertNull(LoginProfile.fromHtml("<div class='messageName'>未填写</div>"))
        assertNull(LoginProfile.fromHtml("<script>othermessageName='无关内容'</script>"))
    }

    @Test fun expiredSmsIsNotAGraphicChallenge() {
        assertFalse(CxSession.requiresCaptcha("短信验证码过期，请重新获取"))
        assertFalse(CxSession.requiresCaptcha("会话建立失败"))
        assertTrue(CxSession.requiresCaptcha("请完成人机验证"))
    }
}
