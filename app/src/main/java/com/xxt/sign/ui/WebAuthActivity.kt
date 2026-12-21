package com.xxt.sign.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.databinding.ActivityWebAuthBinding
import com.xxt.sign.net.CxSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 账号网页登录辅助页，用于账号认证和登录验证码处理。
 * 签到流程不调用此页面；签到的人机验证由独立的 CaptchaActivity 处理。
 */
class WebAuthActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebAuthBinding

    private var original: Account? = null
    private lateinit var candidate: Account

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebAuthBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val phone = intent.getStringExtra(EXTRA_PHONE).orEmpty()
        val accountId = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        original = accountId?.let { AccountStore.get(it) }
        if (!Regex("[0-9]{11}").matches(phone) || (accountId != null && original?.phone != phone)) {
            finish()
            return
        }
        candidate = (original ?: Account(phone = phone, schild = Account.newSchild(),
            deviceModel = Account.newDeviceModel())).forLogin(Account.AUTH_WEB)
        binding.toolbar.title = "网页登录 · ${candidate.maskedPhone}"
        binding.toolbar.setNavigationOnClickListener { finish() }

        val web = binding.web
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.databaseEnabled = true
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean = false
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)

        // 不沿用上次网页认证的身份。原账号只在验证通过且本人点完成后更新。
        binding.btnDone.isEnabled = false
        cm.removeAllCookies {
            if (!isFinishing && !isDestroyed) {
                web.loadUrl(URL_LOGIN)
                binding.btnDone.isEnabled = true
            }
        }
        binding.btnDone.setOnClickListener { confirmLogin() }
        binding.btnFail.setOnClickListener { finish() }
    }

    private fun confirmLogin() {
        binding.btnDone.isEnabled = false
        binding.tvTip.text = "正在核对登录状态…"
        lifecycleScope.launch {
            val acc = candidate.copy()
            val valid = withContext(Dispatchers.IO) { harvestAndCheck(acc) }
            if (isFinishing || isDestroyed) return@launch
            val error = if (valid) AccountStore.saveLogin(original, acc) else "登录未确认，请检查网络并在网页中完成登录"
            if (error.isNotEmpty()) {
                binding.tvTip.text = error
                binding.btnDone.isEnabled = true
                return@launch
            }
            setResult(RESULT_OK)
            finish()
        }
    }

    private suspend fun harvestAndCheck(acc: Account): Boolean {
        val session = CxSession(acc)
        val cm = CookieManager.getInstance()

        HOSTS.forEach { host ->
            val raw = runCatching { cm.getCookie("https://$host") }.getOrNull() ?: return@forEach
            raw.split(';').forEach { kv ->
                val i = kv.indexOf('=')
                if (i > 0) {
                    session.jar.set(kv.substring(0, i).trim(), kv.substring(i + 1).trim())
                }
            }
        }

        return session.adoptCookies()
    }

    companion object {
        private const val EXTRA_ACCOUNT_ID = "account_id"
        private const val EXTRA_PHONE = "phone"

        private val HOSTS = listOf(
            "chaoxing.com",
            "passport2.chaoxing.com",
            "i.chaoxing.com",
            "mobilelearn.chaoxing.com",
            "mooc1.chaoxing.com",
            "mooc1-api.chaoxing.com"
        )

        const val URL_LOGIN =
            "https://passport2.chaoxing.com/mlogin?fid=&newversion=true&refer=http%3A%2F%2Fi.chaoxing.com"

        fun intent(ctx: Context, phone: String, accountId: String?): Intent =
            Intent(ctx, WebAuthActivity::class.java)
                .putExtra(EXTRA_ACCOUNT_ID, accountId)
                .putExtra(EXTRA_PHONE, phone)
    }
}
