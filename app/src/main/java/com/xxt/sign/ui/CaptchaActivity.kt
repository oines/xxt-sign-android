package com.xxt.sign.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import android.os.SystemClock
import com.xxt.sign.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit
import com.xxt.sign.core.AccountStore
import com.xxt.sign.databinding.ActivityCaptchaBinding
import com.xxt.sign.net.CxSession
import com.xxt.sign.net.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 人机验证页：在 App 内直接跑官方的 captcha SDK（captcha.chaoxing.com/load.min.js），
 * 人在里面滑一下或点一下，SDK 回调给出 validate，我们把它带回业务请求。
 *
 * 这样做的好处：
 *  - 不需要复刻 SDK 的图片签名逻辑（captchaKey / iv 是 JS 算出来的）
 *  - 滑块（签到）和点选（登录）共用同一个页面，只换 captchaId 和 type
 *  - 完全不依赖学习通网页版能不能签到
 */
class CaptchaActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCaptchaBinding

    private var generation = 0
    private var loading: Job? = null
    private var watchdog: Job? = null
    private var deadline = 0L
    private var completed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCaptchaBinding.inflate(layoutInflater)
        setContentView(binding.root)

        deadline = intent.getLongExtra(EXTRA_DEADLINE, 0L)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnCancel.setOnClickListener { finish() }
        if (deadline > 0L) {
            if (expired()) return
            lifecycleScope.launch {
                delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                expired()
            }
        }

        val captchaId = intent.getStringExtra(EXTRA_CAPTCHA_ID).orEmpty()
        val type = intent.getStringExtra(EXTRA_TYPE) ?: TYPE_SLIDE
        val tip = intent.getStringExtra(EXTRA_TIP).orEmpty()
        val accountId = intent.getStringExtra(EXTRA_ACCOUNT_ID).orEmpty()
        // 标题里写清是哪个账号、哪个活动，多账号排队时不会滑错
        intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let {
            binding.toolbar.title = it
        }

        val web = binding.web
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        web.settings.setSupportMultipleWindows(false)

        // 验证码服务也会看会话，把账号 Cookie 注进去更稳
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)
        if (accountId.isNotBlank()) {
            runCatching {
                val acc = AccountStore.get(accountId)
                if (acc != null) {
                    CxSession(acc).jar.all().forEach { c ->
                        cm.setCookie("https://${c.domain.removePrefix(".")}", "${c.name}=${c.value}; path=/")
                    }
                }
            }
            cm.flush()
        }

        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun onReady(id: Int) = onCurrentPage(id) {
                watchdog?.cancel()
                binding.toolbar.subtitle = "请完成页面中的验证"
            }

            @JavascriptInterface
            fun onRejected(id: Int) = onCurrentPage(id) {
                binding.toolbar.subtitle = "验证未通过，请重试或重新加载"
            }

            @JavascriptInterface
            fun onVerify(id: Int, validate: String) = onCurrentPage(id) {
                if (validate.isNotBlank()) {
                    completed = true
                    setResult(RESULT_OK, Intent().putExtra(RESULT_VALIDATE, validate))
                    finish()
                }
            }

            @JavascriptInterface
            fun onError(id: Int) = onCurrentPage(id) { showLoadFailure() }
        }, "XxtCaptcha")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean =
                req?.isForMainFrame == true
        }
        val cfg = JSONObject().put("captchaId", captchaId).put("type", type).put("tip", tip)
        binding.btnReload.setOnClickListener { reload(cfg) }
        reload(cfg)
    }

    private fun expired(): Boolean {
        if (deadline <= 0L || SystemClock.elapsedRealtime() < deadline) return false
        if (!completed && !isFinishing) finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        expired()
    }

    private fun onCurrentPage(id: Int, action: () -> Unit) {
        runOnUiThread {
            if (id == generation && !completed && !isFinishing && !isDestroyed && !expired()) action()
        }
    }

    private fun showLoadFailure() {
        generation++
        watchdog?.cancel()
        loading?.cancel()
        binding.web.stopLoading()
        binding.web.visibility = android.view.View.INVISIBLE
        binding.toolbar.subtitle = "验证码加载失败，请重新加载或取消"
    }

    private fun reload(config: JSONObject) {
        if (expired()) return
        val id = ++generation
        loading?.cancel()
        watchdog?.cancel()
        binding.web.stopLoading()
        binding.web.visibility = android.view.View.INVISIBLE
        binding.toolbar.subtitle = "正在加载验证码…"
        val cfg = config.put("generation", id).toString().replace("<", "\\u003c")
        watchdog = lifecycleScope.launch {
            delay(25_000L)
            if (id == generation && !completed) showLoadFailure()
        }
        loading = lifecycleScope.launch {
            try {
                val html = withContext(Dispatchers.IO) {
                    val jquery = async { script(JQUERY_URL) }
                    val sdk = async { script(SDK_URL) }
                    val template = assets.open("captcha.html").bufferedReader().use { it.readText() }
                    template.replace("__CONFIG__", cfg).replace("<!--LIB-->", jquery.await() + sdk.await())
                }
                if (id != generation || expired() || isFinishing) return@launch
                binding.web.visibility = android.view.View.VISIBLE
                binding.web.loadDataWithBaseURL("https://captcha.chaoxing.com/", html, "text/html", "utf-8", null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (id == generation) showLoadFailure()
            }
        }
    }

    private fun script(url: String): String {
        val response = scriptClient.get(url)
        val js = response.body.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        check(response.code in 200..299 && js.isNotBlank() && !js.startsWith('<'))
        check(!response.headers["Content-Type"].orEmpty().contains("text/html", ignoreCase = true))
        return "<script>\n${js.replace("</script", "<\\/script", ignoreCase = true)}\n</script>"
    }

    override fun onDestroy() {
        generation++
        loading?.cancel()
        watchdog?.cancel()
        binding.web.apply {
            stopLoading()
            removeJavascriptInterface("XxtCaptcha")
            (parent as? android.view.ViewGroup)?.removeView(this)
            destroy()
        }
        super.onDestroy()
    }

    companion object {
        private val scriptClient by lazy { Http.base.newBuilder().callTimeout(12, TimeUnit.SECONDS).build() }
        private const val EXTRA_DEADLINE = "deadline"
        private const val EXTRA_CAPTCHA_ID = "captcha_id"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_TIP = "tip"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_ACCOUNT_ID = "account_id"

        const val RESULT_VALIDATE = "validate"

        /** 登录场景：点选 */
        const val CAPTCHA_LOGIN = "GcXX5vewqE7DezKGlyvleKCnkTglvGpL"

        /** 签到场景：滑块 */
        const val CAPTCHA_SIGN = "Qt9FIw9o4pwRjOyqM6yizZBh682qN2TU"

        const val TYPE_SLIDE = "slide"
        const val TYPE_CLICK = "textclick"

        /** SDK 依赖 jQuery，必须先加载它 */
        private const val JQUERY_URL = "https://passport2-static.chaoxing.com/js/jquery.min.js"
        private const val SDK_URL = "https://captcha.chaoxing.com/load.min.js"

        fun intent(
            ctx: Context,
            accountId: String?,
            captchaId: String,
            type: String,
            tip: String,
            title: String? = null,
            deadline: Long = 0L
        ): Intent = Intent(ctx, CaptchaActivity::class.java)
            .putExtra(EXTRA_ACCOUNT_ID, accountId.orEmpty())
            .putExtra(EXTRA_CAPTCHA_ID, captchaId)
            .putExtra(EXTRA_TYPE, type)
            .putExtra(EXTRA_TIP, tip)
            .putExtra(EXTRA_TITLE, title)
            .putExtra(EXTRA_DEADLINE, deadline)
    }
}
