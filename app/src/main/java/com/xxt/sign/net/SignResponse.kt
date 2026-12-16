package com.xxt.sign.net

/**
 * `pptSign/stuSignajax` 的回包判定。
 *
 * 单独拆出来是因为这里每一个分支都对应一种真实发生过的结果，
 * 判错的表现是「明明签上了却显示失败」或「二维码过期了还在傻等」。
 *
 * 实测到的形态：
 *  - `success` / `success2`      成功（**两个都算成功**，旧代码把 success2 判成失败）
 *  - `validate`                  服务端要人机验证；通过后带 validate 重发
 *  - `validate_<enc2>`           要人机验证，并且把 enc2 原样带回下一次提交
 *  - `checkFace_<enc2>`          要人脸识别，enc2 是这一轮的人脸上下文
 *  - `faceFail_<n>`              人脸校验失败，n 是原因码；带 faceFailConfirmed=1 可重试
 *  - `[face]...`                 人脸相关失败，后面直接是原因文案
 *  - `签到失败，请重新扫描`      二维码过期
 *  - `不在可签到范围内`          位置判定不在范围
 *  - `errorLocation2_1234`       超范围，后面是米数
 *  - `您已签到过了`              重复签到，按成功算
 *  - `同一设备不允许重复签到`    服务端明确拒绝，本次停止
 */
internal object SignResponse {

    fun classify(raw: String): SignOutcome {
        val body = raw.trim()
        if (body.isEmpty()) return SignOutcome.Failed("签到无响应（服务端返回空）")
        val lower = body.lowercase()

        // 人脸相关前缀必须排在普通判定之前
        if (body.startsWith("[face]")) {
            return SignOutcome.NeedFace(body.removePrefix("[face]").trim().ifBlank { "人脸校验失败" })
        }
        if (body.startsWith("checkFace_")) {
            return SignOutcome.NeedFace(
                "服务端要求人脸识别",
                enc2 = body.removePrefix("checkFace_").trim().ifBlank { null }
            )
        }
        if (body.startsWith("faceFail_")) {
            val code = body.removePrefix("faceFail_").trim().toIntOrNull() ?: -1
            return SignOutcome.NeedFace("人脸校验失败（code=$code）", failCode = code)
        }
        if (body.contains("不允许重复签到")) return SignOutcome.Blocked(
            if (body.contains("同一设备")) "同一设备不允许重复签到" else "不允许重复签到"
        )
        captcha(body)?.let { return it }
        if (body in setOf("success", "success2", "签到成功", "签退成功", "签到成功！", "签退成功！")) {
            return SignOutcome.Done(if (body.startsWith("签退")) "签退成功" else "签到成功")
        }
        if (body.contains("已签到过") || body.contains("已签退过") || body == "已签到" || body == "已签退") {
            return SignOutcome.Done("已经签过了", alreadySigned = true)
        }
        if (body.contains("请重新扫描")) {
            return SignOutcome.Failed("服务端要求重新扫描二维码")
        }
        if (body.contains("不在可签到范围内")) return SignOutcome.Failed("不在可签到范围内")
        if (lower.startsWith("errorlocation2")) {
            // 米数在 errorLocation2 后面，不能直接扫全串的数字（2 本身也是数字）
            val meters = Regex("errorlocation2[_:\\-]?(\\d+)", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.getOrNull(1)
            return SignOutcome.Failed(if (meters != null) "超出签到范围 $meters 米" else "超出签到范围")
        }
        if (body.contains("已结束") || body.contains("已过期")) {
            return SignOutcome.Failed(body.take(80))
        }
        if (body.startsWith('<') || body.startsWith('{')) return SignOutcome.Failed("签到响应格式异常，请重新检测")
        return SignOutcome.Failed(body.take(120))
    }

    /** 优先显示预签到的终态，已签到或已签退时无需继续提交。 */
    fun preflight(status: String?, manualRequired: Boolean, verified: Boolean): SignOutcome? {
        if (!status.isNullOrBlank()) {
            val result = classify(status)
            return if (result is SignOutcome.Done) result.copy(alreadySigned = true) else result
        }
        if (manualRequired && !verified) return SignOutcome.NeedCaptcha("需要人机验证")
        return null
    }

    // 预签到和提交共用。错误页、验证码失效等说明文字不触发弹窗。
    private val challenge = Regex("validate(?:_([^\\s<>]+))?")
    private val prompt = Regex("(?:需要|请|请先|请完成|请先完成|需要完成)?(?:人机验证|滑块验证|图形验证码|验证码|滑块|captcha)[！。!]?")

    fun captcha(raw: String): SignOutcome.NeedCaptcha? {
        val text = raw.trim()
        val match = challenge.matchEntire(text)
        if (match != null) return SignOutcome.NeedCaptcha(text, match.groups[1]?.value)
        return if (prompt.matches(text)) SignOutcome.NeedCaptcha(text) else null
    }
}
