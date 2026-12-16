package com.xxt.sign.sign

import com.xxt.sign.sign.SignEngine.SignStatus

object SignFlow {

    data class CaptchaPrompt(
        val accountId: String,
        val accountName: String,
        val activityLabel: String,
        val aid: String,
        /** 为什么弹窗，给用户看的文案 */
        val reason: String
    ) {
        /** 标题里要写清是哪个账号、哪个活动 */
        val title: String get() = "$accountName · $activityLabel"
    }

    /**
     * 需要用户选一张图片（拍照签到 / 自备人脸照片）。
     * [forFace] 为 true 时是给人脸识别用的。
     */
    data class ImagePrompt(
        val accountId: String,
        val accountName: String,
        val activityLabel: String,
        val aid: String,
        val reason: String,
        val forFace: Boolean
    ) {
        val title: String get() = "$accountName · $activityLabel"
    }

    fun needsInput(status: SignStatus): Boolean = when (status) {
        SignStatus.NEED_CAPTCHA, SignStatus.NEED_PHOTO, SignStatus.NEED_FACE -> true
        else -> false
    }

    /** 每个账号的单次签到中，同一种输入只发起一次，交替出现也不能重置次数。 */
    class Prompts {
        private val asked = mutableSetOf<SignStatus>()
        fun begin(status: SignStatus): Boolean = needsInput(status) && asked.add(status)
    }
}
