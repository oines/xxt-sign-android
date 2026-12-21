package com.xxt.sign.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xxt.sign.R
import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.Settings
import com.xxt.sign.databinding.DialogAccountBinding
import com.xxt.sign.databinding.FragmentAccountsBinding
import com.xxt.sign.net.CxSession
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.study.StudyCourseStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class AccountsFragment : Fragment() {

    private var _b: FragmentAccountsBinding? = null
    private val b get() = _b!!

    /** 人机验证回调：拿到 validate 后继续原来的动作 */
    private var onCaptchaValidate: ((String?) -> Unit)? = null
    private var loginDialog: AlertDialog? = null
    private val refreshing = mutableSetOf<String>()

    private val captchaLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val v = res.data?.getStringExtra(CaptchaActivity.RESULT_VALIDATE)
        val cb = onCaptchaValidate
        onCaptchaValidate = null
        cb?.invoke(v?.takeIf { res.resultCode == android.app.Activity.RESULT_OK && it.isNotBlank() })
    }

    private val webLoginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) toast("网页登录成功")
        else toast("未完成网页登录，原账号未变更")
    }

    private val adapter by lazy {
        AccountAdapter(
            onRefresh = { acc -> refresh(listOf(acc)) },
            onRelogin = { acc ->
                if (acc.id in refreshing) toast("正在刷新资料，请稍候")
                else if (acc.authType == Account.AUTH_WEB) openWebLogin(acc.phone, acc)
                else showAddDialog(acc)
            },
            onDelete = { acc ->
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("删除账号")
                    .setMessage("确定删除 ${acc.display} 吗？")
                    .setPositiveButton("删除") { _, _ ->
                        if (!AccountStore.remove(acc.id)) {
                            toast("删除未完成，请稍后重试")
                            return@setPositiveButton
                        }
                        if (Settings.studyAccountId == acc.id) {
                            Settings.studyAccountId = ""
                            com.xxt.sign.work.QuizRunManager.accountChanged("")
                            Settings.saveQuizSelection(acc.id, emptySet())
                            Settings.studySelectedChapters = emptySet()
                        }
                        StudyCourseStore.clear(acc.id)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            },
            onStudySelect = { acc ->
                Settings.studyAccountId = acc.id
                com.xxt.sign.work.QuizRunManager.accountChanged(acc.id)
                (b.recycler.adapter as? AccountAdapter)?.submit(AccountStore.accounts.value, acc.id)
                toast("已选择 ${acc.display} 用于刷课、测验和作业")
            }
        )
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, s: Bundle?): View {
        _b = FragmentAccountsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.recycler.layoutManager = LinearLayoutManager(requireContext())
        b.recycler.adapter = adapter
        b.btnAdd.setOnClickListener { showAddDialog() }
        b.btnRefreshAll.setOnClickListener { refresh(AccountStore.accounts.value) }
        if (AccountStore.locked) {
            b.btnAdd.isEnabled = false
            b.btnRefreshAll.isEnabled = false
            b.tvEmpty.text = "账号存储暂时不可用，原数据已保留。请解锁设备后重启应用。"
        }

        viewLifecycleOwner.lifecycleScope.launch {
            AccountStore.accounts.collect { list ->
                adapter.submit(list, Settings.studyAccountId)
                b.tvCount.text = "共 ${list.size} 个账号"
                b.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                b.recycler.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    override fun onDestroyView() {
        loginDialog?.dismiss()
        loginDialog = null
        onCaptchaValidate = null
        refreshing.clear()
        super.onDestroyView()
        _b = null
    }

    private fun refresh(accounts: List<Account>) {
        if (accounts.isEmpty()) return toast("请先添加账号")
        if (accounts.any { it.id in refreshing }) return toast("正在刷新资料，请稍候")
        val ids = accounts.map { it.id }.toSet()
        refreshing.addAll(ids)
        b.btnRefreshAll.isEnabled = false
        b.btnRefreshAll.text = "刷新中…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val results = withContext(Dispatchers.IO) { SignEngine.checkAll(accounts) }
                val unnamed = results.count { it.ok && AccountStore.get(it.accountId)?.name.isNullOrBlank() }
                toast(results.singleOrNull()?.detail ?: "登录有效 ${results.count { it.ok }}/${results.size}，缺姓名 $unnamed 个")
            } finally {
                refreshing.removeAll(ids)
                if (refreshing.isEmpty()) {
                    _b?.btnRefreshAll?.isEnabled = true
                    _b?.btnRefreshAll?.text = "刷新全部"
                }
            }
        }
    }

    private fun showAddDialog(original: Account? = null) {
        val d = DialogAccountBinding.inflate(layoutInflater)
        var mode = if (original?.authType == Account.AUTH_SMS) 1 else 0
        var loginJob: Job? = null
        var smsJob: Job? = null
        var sending = false
        if (original != null) {
            d.etPhone.setText(original.phone)
            d.etPhone.isEnabled = false
        }

        fun applyMode() {
            d.tilPassword.visibility = if (mode == 0) View.VISIBLE else View.GONE
            d.rowSmsCode.visibility = if (mode == 1) View.VISIBLE else View.GONE
            d.tvHint.text = when (mode) {
                1 -> "请使用发到此手机号的短信验证码。"
                2 -> "请在官方页面完成登录和人工验证。"
                else -> "密码加密保存在本机，可用于登录失效后重新认证。"
            }
        }

        d.toggleMode.check(if (mode == 1) R.id.btnModeSms else R.id.btnModePwd)
        d.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            mode = when (checkedId) {
                R.id.btnModeSms -> 1
                R.id.btnModeWeb -> 2
                else -> 0
            }
            applyMode()
        }
        applyMode()

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (original == null) "添加学习通账号" else "重新登录")
            .setView(d.root)
            .setPositiveButton("登录", null)
            .setNegativeButton("取消", null)
            .create()
        loginDialog = dialog
        dialog.setOnDismissListener {
            loginJob?.cancel()
            smsJob?.cancel()
            onCaptchaValidate = null
            if (loginDialog === dialog) loginDialog = null
        }
        dialog.show()
        val confirm = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        fun setBusy(busy: Boolean) {
            confirm.isEnabled = !busy
            confirm.text = if (busy) "登录中…" else "登录"
            d.etPhone.isEnabled = !busy && original == null
            d.etPassword.isEnabled = !busy
            d.etCode.isEnabled = !busy
            for (i in 0 until d.toggleMode.childCount) d.toggleMode.getChildAt(i).isEnabled = !busy
            d.btnSendCode.isEnabled = !busy && !sending && smsJob?.isActive != true
        }

        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )

        confirm.setOnClickListener {
            d.tilPhone.error = null
            d.tilPassword.error = null
            val phone = d.etPhone.text?.toString()?.trim().orEmpty()
            if (phone.isEmpty()) {
                d.tilPhone.error = "请输入手机号"
                d.etPhone.requestFocus()
                return@setOnClickListener
            }
            if (phone.length != 11 || !phone.all { it.isDigit() }) {
                d.tilPhone.error = "手机号应该是 11 位数字"
                d.etPhone.requestFocus()
                return@setOnClickListener
            }
            if (original == null && AccountStore.accounts.value.any { it.phone == phone }) {
                d.tilPhone.error = "该手机号已添加，请在原账号上点重新登录"
                return@setOnClickListener
            }
            if (sending || loginJob?.isActive == true) return@setOnClickListener
            val code = d.etCode.text?.toString()?.trim().orEmpty()
            val pwd = d.etPassword.text?.toString().orEmpty()
            if (mode == 1 && code.isEmpty()) return@setOnClickListener toast("请先获取并输入短信验证码")
            if (mode == 0 && pwd.isEmpty()) {
                d.tilPassword.error = "请输入密码"
                d.etPassword.requestFocus()
                return@setOnClickListener
            }

            if (mode == 2) {
                dialog.dismiss()
                openWebLogin(phone, original)
                return@setOnClickListener
            }
            val authType = if (mode == 1) Account.AUTH_SMS else Account.AUTH_PWD
            val acc = (original ?: Account(phone = phone, schild = Account.newSchild(),
                deviceModel = Account.newDeviceModel())).forLogin(authType, pwd)
            setBusy(true)
            loginJob = viewLifecycleOwner.lifecycleScope.launch {
                val session = CxSession(acc)
                val err = if (authType == Account.AUTH_SMS) session.loginBySmsCode(code) else session.login()
                if (!dialog.isShowing) return@launch
                val failure = err.ifBlank { AccountStore.saveLogin(original, acc) }
                if (failure.isEmpty()) {
                    val saved = AccountStore.get(acc.id)
                    toast(if (saved?.name.isNullOrBlank()) "登录成功，暂未读到真实姓名，可点刷新资料"
                        else "登录成功（${saved?.display}）")
                    dialog.dismiss()
                } else {
                    setBusy(false)
                    d.tvHint.text = failure
                    if (CxSession.requiresCaptcha(err)) {
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle("需要人工验证")
                            .setMessage("请在官方页面完成验证并登录。")
                            .setPositiveButton("网页登录") { _, _ ->
                                dialog.dismiss()
                                openWebLogin(phone, original)
                            }
                            .setNegativeButton("返回", null)
                            .show()
                    } else if (mode == 1) {
                        d.etCode.selectAll()
                        d.etCode.requestFocus()
                    }
                }
            }
        }

        d.btnSendCode.setOnClickListener {
            val phone = d.etPhone.text?.toString()?.trim().orEmpty()
            if (!Regex("[0-9]{11}").matches(phone)) return@setOnClickListener toast("请填写 11 位手机号")
            if (original == null && AccountStore.accounts.value.any { it.phone == phone })
                return@setOnClickListener toast("手机号已添加，请在原账号上点重新登录")
            if (sending || loginJob?.isActive == true) return@setOnClickListener
            fun resetSend() {
                sending = false
                d.btnSendCode.text = "获取验证码"
                d.btnSendCode.isEnabled = loginJob?.isActive != true
                d.etPhone.isEnabled = original == null && loginJob?.isActive != true
                confirm.isEnabled = loginJob?.isActive != true
            }
            val sms = CxSession((original ?: Account(phone = phone, schild = Account.newSchild(),
                deviceModel = Account.newDeviceModel())).forLogin(Account.AUTH_SMS))
            fun doSend(validate: String) {
                sending = true
                d.etPhone.isEnabled = false
                confirm.isEnabled = false
                d.btnSendCode.isEnabled = false
                d.btnSendCode.text = "发送中…"
                smsJob = viewLifecycleOwner.lifecycleScope.launch {
                    val err = sms.sendSmsCode(validate)
                    if (!dialog.isShowing) return@launch
                    if (err.startsWith("需要人机验证") && validate.isBlank()) {
                        d.btnSendCode.text = "需人机验证"
                        onCaptchaValidate = { v ->
                            if (dialog.isShowing) {
                                if (v == null) {
                                    resetSend()
                                    toast("未完成验证，可重新获取验证码")
                                } else doSend(v)
                            }
                        }
                        captchaLauncher.launch(
                            CaptchaActivity.intent(
                                requireContext(), null,
                                CaptchaActivity.CAPTCHA_LOGIN,
                                CaptchaActivity.TYPE_CLICK,
                                "发送短信验证码需要人机验证，按提示点选即可"
                            )
                        )
                        return@launch
                    }

                    if (err.isNotEmpty()) {
                        toast(err)
                        resetSend()
                        return@launch
                    }
                    sending = false
                    confirm.isEnabled = true
                    d.etPhone.isEnabled = original == null
                    toast("验证码已发送，请注意查收")
                    for (i in 60 downTo 1) {
                        if (!isAdded) return@launch
                        d.btnSendCode.text = "${i}s 后重发"
                        delay(1000)
                    }
                    resetSend()
                }
            }

            doSend("")
        }
    }

    private fun openWebLogin(phone: String, original: Account?) {
        webLoginLauncher.launch(WebAuthActivity.intent(requireContext(), phone, original?.id))
    }
}
