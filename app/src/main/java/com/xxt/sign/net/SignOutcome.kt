package com.xxt.sign.net

/**
 * 一次签到提交的结构化结果。
 *
 * 用密封类而不是字符串，是因为「服务端要求人机验证」必须被程序可靠识别出来——
 * 靠匹配字符串太脆弱，而这个分支要触发人工介入流程。
 */
sealed class SignOutcome {

    /** 成功（含"您已签到过了"） */
    data class Done(val msg: String, val alreadySigned: Boolean = false) : SignOutcome()

    /**
     * 服务端要求人机验证。需要人工过一遍拿到 validate，再带着它重试。
     * [raw] 是服务端原始返回，便于诊断。
     * [enc2] 服务端随 `validate_xxx` 下发的上下文，重发时必须原样带回。
     */
    data class NeedCaptcha(val raw: String, val enc2: String? = null) : SignOutcome()

    /**
     * 服务端要求人脸识别。
     *
     * [enc2] 来自 `checkFace_xxx`，[failCode] 来自 `faceFail_<n>`（n >= 0 时表示
     * 需要带 `faceFailConfirmed=1` 重发一次），[reason] 是给用户看的说明。
     */
    data class NeedFace(
        val reason: String,
        val enc2: String? = null,
        val failCode: Int = -1
    ) : SignOutcome()

    /** 活动要求拍照签到：需要先上传一张照片拿到 objectId 再提交 */
    data class NeedPhoto(val msg: String = "此活动需要拍照签到") : SignOutcome()

    /** 硬性阻塞，非人工/配置缺失不可解（缺坐标、缺签到码等） */
    data class Blocked(val msg: String) : SignOutcome()

    /** 其它失败（已结束、网络、服务端报错） */
    data class Failed(val msg: String) : SignOutcome()

    /** 请求发出后未能确认业务结果，不能自动重发。 */
    data class Unknown(val msg: String) : SignOutcome()

    val isDone: Boolean get() = this is Done
    val text: String
        get() = when (this) {
            is Done -> msg
            is NeedCaptcha -> "服务端要求人机验证"
            is NeedFace -> reason
            is NeedPhoto -> msg
            is Blocked -> msg
            is Failed -> msg
            is Unknown -> msg
        }
}
