package com.xxt.sign.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.xxt.sign.R
import com.xxt.sign.core.Account
import com.xxt.sign.core.AccountStore
import com.xxt.sign.core.LocationHelper
import com.xxt.sign.core.LogStore
import com.xxt.sign.core.Settings
import com.xxt.sign.core.SignRecord
import com.xxt.sign.core.SignRecordStore
import com.xxt.sign.databinding.DialogCodeBinding
import com.xxt.sign.databinding.DialogLocationBinding
import com.xxt.sign.databinding.FragmentSignBinding
import com.xxt.sign.net.CxApi
import com.xxt.sign.net.CxSession
import com.xxt.sign.net.QrImageDecoder
import com.xxt.sign.net.QrPayload
import com.xxt.sign.net.QrParser
import com.xxt.sign.sign.ImPushManager
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.sign.SignFlow
import com.xxt.sign.sign.SignPlanner
import com.xxt.sign.sign.SignPushService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 签到页只通过“检测签到”启动：并发拉取已选账号的活动，按首个活动类型
 * 收集一次用户输入，再把同一活动和输入应用到全部已选账号。
 */
class SignFragment : Fragment() {

    private var _b: FragmentSignBinding? = null
    private val b get() = _b!!
    private val adapter = StatusAdapter()
    private var running = false
    private var pendingLocationAction: (() -> Unit)? = null
    private var updatingImSwitch = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) toast("未授予通知权限，后台秒弹通知可能不显示（前台弹窗不受影响）")
    }

    /** 结果累积，供列表滚动展示 */
    private val results = mutableListOf<StatusItem>()

    /** 等扫码的活动 */
    private var pendingScanTarget: SignPlanner.Detected? = null

    /** 等人工过验证码的挂起点。**一次只能有一个**，并且要能分辨结果是不是属于它 */
    private class CaptchaWait(
        val prompt: SignFlow.CaptchaPrompt,
        val deferred: CompletableDeferred<String?>
    )

    private var pendingCaptcha: CaptchaWait? = null

    private val captchaLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val v = res.data?.getStringExtra(CaptchaActivity.RESULT_VALIDATE)
        val wait = pendingCaptcha
        pendingCaptcha = null
        val ok = res.resultCode == android.app.Activity.RESULT_OK && !v.isNullOrBlank()
        // 超时后自己已经撤掉的挂起点不会被后排的弹窗结果误伤
        wait?.deferred?.complete(if (ok) v else null)
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val action = pendingLocationAction
        pendingLocationAction = null
        if (grants.values.any { it } || hasLocationPermission()) action?.invoke()
        else toast("没有定位权限；可改用手动坐标")
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text.isNullOrBlank()) {
            pendingScanTarget = null
            // 区分「用户主动取消」和「扫不出来」：
            // ScanContract 两种情况都回 null，但 resultCode 不同（CANCELED vs 正常返回空）。
            showStatus("没有扫到二维码：请让取景框对准二维码、保持 10–20cm，或改用「从相册选择二维码」")
            LogStore.add("[扫码] 相机扫码未返回内容（取景框内没识别到二维码）", false)
        } else {
            LogStore.add("[扫码] 识别到二维码（${text.length} 字符）：${text.take(80)}", true)
            onQrContent(text)
        }
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchScanner() else {
            pendingScanTarget = null
            showStatus("没有相机权限，无法扫码")
        }
    }

    /** 相册里的二维码图：不用相机权限，选图后交给 ZXing 解 */
    private val galleryQrPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) {
            pendingScanTarget = null
            showStatus("已取消选择图片")
            return@registerForActivityResult
        }
        viewLifecycleOwner.lifecycleScope.launch {
            showStatus("正在识别相册里的二维码…")
            val text = withContext(Dispatchers.IO) {
                runCatching { decodeQrFromUri(uri) }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                showStatus("图片里没有识别到二维码，换一张试试")
            } else {
                onQrContent(text)
            }
        }
    }

    /** 本轮检测出来、还没处理的活动列表 */


    // ------------------------------------------------------------ 生命周期

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, s: Bundle?): View {
        _b = FragmentSignBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.recycler.layoutManager = LinearLayoutManager(requireContext())
        b.recycler.adapter = adapter

        b.btnSignAll.setOnClickListener { doSignAll() }
        b.btnPickAccounts.setOnClickListener { showAccountPicker() }
        b.btnPickCourses.setOnClickListener { showCoursePicker() }
        b.btnLocation.setOnClickListener { showLocationDialog(null) }
        b.swImPush.setOnCheckedChangeListener { _, isChecked ->
            if (updatingImSwitch) return@setOnCheckedChangeListener
            onToggleImPush(isChecked)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ImPushManager.status.collect { updateImPushUi(it) }
            }
        }
        refreshHeader()
    }

    override fun onResume() {
        super.onResume()
        refreshHeader()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // 页面没了就别让挂起点悬着，得让等待方立刻拿到 null
        pendingCaptcha?.deferred?.complete(null)
        pendingCaptcha = null
        pendingLocationAction = null
        _b = null
    }

    companion object {
        /** 一次人工滑块最多等多久，超时只把当前账号标成「需人工」，不影响其它账号 */
        private const val CAPTCHA_WAIT_MS = 180_000L
    }

    private fun selectedAccounts(): List<Account> {
        val all = AccountStore.accounts.value
        val ids = Settings.signAccountIds
        if (ids.isEmpty()) return all
        val picked = all.filter { it.id in ids }
        // 选中的账号全被删了 → 退回全部，否则按钮会变成「什么都没发生」
        return picked.ifEmpty { all }
    }

    /**
     * 账号多选。
     *
     * 只影响「立即签到」这次按钮拉取哪些账号的签到任务，不改登录态、不改巡检。
     * 「全选」= 清空选择集合（等于老的「所有账号」）。
     */
    private fun showAccountPicker() {
        val all = AccountStore.accounts.value
        if (all.isEmpty()) return showStatus("还没有添加账号")

        val labels = all.map { a ->
            val n = a.name.ifBlank { a.phone }
            if (a.hasSession) n else "$n（未登录）"
        }.toTypedArray()
        val current = Settings.signAccountIds
        // 空集合视为全选，勾选状态也要显示成全选
        val checked = BooleanArray(all.size) { current.isEmpty() || all[it].id in current }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("选择要签到的账号（全不勾 = 全部）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("确定") { _, _ ->
                val sel = all.filterIndexed { i, _ -> checked[i] }.map { it.id }.toSet()
                Settings.signAccountIds = if (sel.size == all.size) emptySet() else sel
                refreshHeader()
                showStatus(accountSummary())
                if (Settings.imPushEnabled) SignPushService.start(requireContext())
            }
            .setNeutralButton("全选") { _, _ ->
                Settings.signAccountIds = emptySet()
                refreshHeader()
                showStatus("已选：全部账号")
                if (Settings.imPushEnabled) SignPushService.start(requireContext())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun accountSummary(): String {
        val all = AccountStore.accounts.value
        val picked = selectedAccounts()
        return if (Settings.signAccountIds.isEmpty() || picked.size == all.size) {
            "签到账号：全部 ${all.size} 个"
        } else {
            "签到账号：${picked.size}/${all.size} 个（${picked.joinToString("、") { it.display }}）"
        }
    }

    private fun doSignAll() {
        val accounts = selectedAccounts()
        if (accounts.isEmpty()) return showStatus("还没有添加账号")
        if (running) return toast("上一个任务还在跑")

        running = true
        b.progress.visibility = View.VISIBLE
        adapter.clear()
        results.clear()
        showStatus(if (accounts.size == 1) "正在检测 ${accounts.first().display} 的签到…"
        else "正在检测 ${accounts.size} 个账号的签到…")

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val detected = SignPlanner.detect(accounts, Settings.courseFilter) { showStatus(it) }
                running = false
                b.progress.visibility = View.GONE

                when {
                    detected.isEmpty() -> {
                        showStatus("没有检测到进行中的签到 / 签退")
                        toast("没有进行中的签到")
                    }

                                        else -> {
                        val task = detected.first()
                        if (detected.size > 1) showStatus("检测到 ${detected.size} 个活动，按首个活动统一处理：${task.title}")
                        else showStatus("已检测到活动：${task.title}")
                        handlePicked(task)
                    }
                }
            } catch (e: Exception) {
                running = false
                b.progress.visibility = View.GONE
                showStatus("检测出错：${e.message}")
            }
        }
    }

    /** 供环信 IM 秒弹弹窗直接触发统一签到流程 */
    fun triggerPushedSign(d: SignPlanner.Detected) {
        if (!isAdded || _b == null) return
        showStatus("IM 秒弹触发：${d.title}")
        handlePicked(d)
    }

    private fun onToggleImPush(enabled: Boolean) {
        if (enabled) {
            val accounts = selectedAccounts()
            if (accounts.isEmpty()) {
                setImSwitchChecked(false)
                toast("请先在账号页添加并登录学习通账号")
                return
            }
            Settings.imPushEnabled = true
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    requireContext(), Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            SignPushService.start(requireContext())
            showStatus("正在启动环信 IM 秒弹监听…")
        } else {
            Settings.imPushEnabled = false
            SignPushService.stop(requireContext())
            showStatus("已关闭环信 IM 秒弹监听")
        }
    }

    private fun setImSwitchChecked(checked: Boolean) {
        val binding = _b ?: return
        updatingImSwitch = true
        binding.swImPush.isChecked = checked
        updatingImSwitch = false
    }

    private fun updateImPushUi(st: ImPushManager.Status) {
        val binding = _b ?: return
        binding.tvImPush.text = "IM 秒弹：${st.detail}"
        val shouldCheck = Settings.imPushEnabled && st.state != ImPushManager.State.STOPPED
        if (binding.swImPush.isChecked != shouldCheck) {
            setImSwitchChecked(shouldCheck)
        }
    }

    private fun handlePicked(d: SignPlanner.Detected) {
        when (d.requirement) {
            SignPlanner.Requirement.QR_CODE -> requestQrInput(d)

            SignPlanner.Requirement.SIGN_CODE -> promptSignCode(d)
            SignPlanner.Requirement.LOCATION -> promptLocation(d)
            SignPlanner.Requirement.PHOTO -> {
                val message = "此活动要求本人现场拍照；请在学习通完成，本次未提交。"
                showStatus(message)
                results.add(StatusItem(d.title, message, false))
                adapter.submit(results.toList())
            }

            SignPlanner.Requirement.NONE -> {
                executePlan(d, null, null)
            }
        }
    }

    private fun promptSignCode(d: SignPlanner.Detected) {
        // 手势签到画一遍就行，签到码是四位数字输入
        if (d.otherId == CxApi.TYPE_GESTURE) promptGesture(d) else promptNumericCode(d)
    }

    /** 手势签到：3×3 点阵上画一遍，直接得出 signCode */
    private fun promptGesture(d: SignPlanner.Detected) {
        val v = com.xxt.sign.databinding.DialogGestureBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("绘制手势 · ${d.title}")
            .setView(v.root)
            .setPositiveButton("签到", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.show()

        v.gestureLock.onComplete = { c ->
            v.tvGestureCode.text = "手势码：$c"
        }
        v.btnGestureReset.setOnClickListener {
            v.gestureLock.reset()
            v.tvGestureCode.text = "尚未绘制"
        }
        // 自取校验：没画就不让点确定，避免把空值提交上去
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val code = v.gestureLock.code
            if (code.isBlank()) {
                toast("请先在点阵上画出手势")
                return@setOnClickListener
            }
            dialog.dismiss()
            executePlan(d, null, code)
        }
    }

    /** 签到码签到：教室屏幕上那个四位数字 */
    private fun promptNumericCode(d: SignPlanner.Detected) {
        val v = DialogCodeBinding.inflate(layoutInflater)
        v.tvHint.text = "${d.title} 需要签到码（教室屏幕上那串数字）。服务端没有下发，只能手输。"
        MagicDialog.show(requireContext(), "输入签到码", v.root) {
            val code = v.etCode.text?.toString()?.trim().orEmpty()
            if (code.isBlank()) {
                showStatus("没有输入签到码，已取消")
                return@show
            }
            executePlan(d, null, code)
        }
    }

    private fun promptLocation(d: SignPlanner.Detected) {
        toast("位置签到需要坐标，先设置一次")
        showLocationDialog { executePlan(d, null, null) }
    }

    private fun onQrContent(text: String) {
        val payload = QrParser.parse(text)
        if (!payload.usable) {
            pendingScanTarget = null
            showStatus("二维码内容无法识别，请重新扫描签到二维码")
            return
        }
        val target = pendingScanTarget
        pendingScanTarget = null
        if (target == null) {
            showStatus("请先点击“检测签到”，再扫描对应活动的二维码")
            return
        }
        if (!payload.aid.isNullOrBlank() && payload.aid != target.aid) {
            showStatus("二维码对应的活动与已检测活动不一致，请重新检测后再扫")
            return
        }
        executePlan(target, payload, null)
    }

    private fun requestQrInput(target: SignPlanner.Detected) {
        pendingScanTarget = target
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("提供签到二维码 · ${target.title}")
            .setItems(arrayOf("打开相机扫码", "从相册选择二维码")) { _, which ->
                when (which) {
                    0 -> startCameraScan()
                    1 -> galleryQrPicker.launch("image/*")
                    else -> pendingScanTarget = null
                }
            }
            .setNegativeButton("取消") { _, _ -> pendingScanTarget = null }
            .show()
    }

    private fun startCameraScan() {
        val granted = ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) launchScanner() else cameraPermLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun launchScanner() {
        scanLauncher.launch(
            ScanOptions()
                // 只扫二维码。别加一维码格式：会让 ZXing 的扫描线走错分支，暗光下更难识别。
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("对准教室大屏上的签到二维码，尽量让二维码占满取景框")
                .setBeepEnabled(false)
                // 关掉方向锁定，交给自定义的 QrCaptureActivity 处理竖屏
                .setOrientationLocked(false)
                // 后置主摄（多摄机型必须显式指定）
                .setCameraId(0)
                // 扫完立刻返回
                .setBarcodeImageEnabled(false)
                // **关键**：用我们自己的扫码页。
                // 默认的 zxing CaptureActivity 是「单次对焦」，举着手机扫几米外的大屏时
                // 对焦很容易停在近处，画面看着清楚其实整片都是虚的 —— 表现就是
                // 「相机有画面、二维码对准了，但怎么都扫不上」。
                // QrCaptureActivity 里改成了连续对焦 + 条码场景模式 + 中心测光。
                .setCaptureActivity(QrCaptureActivity::class.java)
        )
    }

    /**
     * 从相册图片解二维码。先按最长边缩到 1600 以内，避免大图 OOM；
     * 解码失败再依次转 90/180/270 度试一次（相册图可能带方向信息）。
     */
    private fun decodeQrFromUri(uri: Uri): String? {
        val resolver = requireContext().contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val src = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null

        return try {
            decodeBitmap(src) ?: listOf(90f, 180f, 270f).firstNotNullOfOrNull { degrees ->
                val matrix = Matrix().apply { postRotate(degrees) }
                val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
                try {
                    decodeBitmap(rotated)
                } finally {
                    if (rotated !== src) rotated.recycle()
                }
            }
        } finally {
            src.recycle()
        }
    }

    private fun decodeBitmap(bitmap: Bitmap): String? {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return QrImageDecoder.decodePixels(pixels, bitmap.width, bitmap.height)
    }

    private fun executePlan(
        d: SignPlanner.Detected,
        qr: QrPayload?,
        signCode: String?
    ) {
        // 只签本次选中的账号。SignPlanner.execute 内部还会按 d.accountIds 再过滤一次，
        // 这里先传全量账号列表也不会把没选中的签上——但传选中集合更清晰、日志也少。
        val accounts = selectedAccounts()
        if (running) return toast("上一个任务还在跑")
        running = true
        b.progress.visibility = View.VISIBLE
        adapter.clear()
        results.clear()
        showStatus("开始统一签到：${d.title}（${accounts.size} 个已选账号）")

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val rs = SignPlanner.execute(
                    target = d,
                    accounts = accounts,
                    qr = qr,
                    signCode = signCode,
                    // 回调必须切主线程：execute 内部为了抢 10 秒二维码窗口改成了并发，
                    // onProgress/onResult 会在 Dispatchers.IO 工作线程上被调用，
                    // 直接更新 View 会抛
                    //   "Only the original thread that created a view hierarchy can touch its views"
                    onProgress = { msg ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) { showStatus(msg) }
                    },
                    onResult = { o ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                            results.add(StatusItem(o.title, o.detail, o.ok))
                            adapter.submit(results.toList())
                            context?.let { ctx ->
                                SignRecordStore.add(ctx, SignRecord(o.title, System.currentTimeMillis(), o.ok, if (o.ok) "" else o.detail))
                            }
                        }
                    },
                    askHuman = { p -> askHumanCaptcha(p) }
                )
                val ok = rs.count { it.ok }
                showStatus("完成：成功 $ok / ${rs.size}（${d.title}）")
            } catch (e: Exception) {
                showStatus("出错：${e.message}")
            } finally {
                running = false
                b.progress.visibility = View.GONE
            }
        }
    }

    // ---------------------------------------------------------- 设置

    private fun showLocationDialog(then: (() -> Unit)?) {
        val form = DialogLocationBinding.inflate(layoutInflater)
        form.etLat.setText(Settings.latitude)
        form.etLon.setText(Settings.longitude)
        var fetchJob: Job? = null
        var testJob: Job? = null
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("位置签到")
            .setView(form.root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        form.btnPickFavorite.setOnClickListener { showFavoriteLocations(form) }
        form.btnSaveFavorite.setOnClickListener { saveFavoriteLocation(form) }
        form.btnGetCurrentLocation.setOnClickListener {
            runWithLocationPermission {
                if (!isAdded || !dialog.isShowing) return@runWithLocationPermission
                fetchJob?.cancel()
                fetchJob = fetchAndFillCurrentLocation(form, dialog)
            }
        }
        form.btnTestLocation.setOnClickListener {
            runWithLocationPermission {
                if (!isAdded || !dialog.isShowing) return@runWithLocationPermission
                form.tvLocTest.visibility = View.VISIBLE
                form.tvLocTest.text = "正在检查定位服务…"
                testJob?.cancel()
                testJob = viewLifecycleOwner.lifecycleScope.launch {
                    val report = withContext(Dispatchers.IO) {
                        runCatching { LocationHelper.selfTest(requireContext().applicationContext) }
                            .getOrElse { "定位检查失败：${it.message ?: it.javaClass.simpleName}" }
                    }
                    if (isAdded && dialog.isShowing) {
                        form.tvLocTest.text = report
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            fetchJob?.cancel()
            testJob?.cancel()
            pendingLocationAction = null
        }
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val latText = form.etLat.text?.toString()?.trim().orEmpty()
                val lonText = form.etLon.text?.toString()?.trim().orEmpty()
                val lat = latText.toDoubleOrNull()
                val lon = lonText.toDoubleOrNull()
                val invalidLat = latText.isBlank() || lat == null || !lat.isFinite() || lat !in -90.0..90.0
                val invalidLon = lonText.isBlank() || lon == null || !lon.isFinite() || lon !in -180.0..180.0
                form.tilLat.error = if (invalidLat) "请输入 -90 至 90 的纬度" else null
                form.tilLon.error = if (invalidLon) "请输入 -180 至 180 的经度" else null
                if (invalidLat || invalidLon) return@setOnClickListener
                Settings.latitude = latText
                Settings.longitude = lonText
                dialog.dismiss()
                refreshHeader()
                showStatus("位置坐标已保存（原样提交）")
                then?.invoke()
            }
        }
        dialog.show()
    }

    private fun fetchAndFillCurrentLocation(form: DialogLocationBinding, dialog: AlertDialog): Job =
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context?.applicationContext ?: return@launch
            val lm = LocationHelper.manager(ctx)
            if (lm == null) {
                form.tvLocStatus.visibility = View.VISIBLE
                form.tvLocStatus.text = "设备不支持定位服务"
                toast("设备不支持定位服务")
                return@launch
            }
            if (LocationHelper.isLocationEnabled(ctx) == false) {
                form.tvLocStatus.visibility = View.VISIBLE
                form.tvLocStatus.text = "系统定位服务未开启，请先打开「位置信息」开关"
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("定位服务未开启")
                    .setMessage("请先在系统设置里打开「位置信息」，或直接手动填写经纬度。")
                    .setPositiveButton("去设置") { _, _ ->
                        runCatching {
                            startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                    }
                    .setNegativeButton("手动填写", null)
                    .show()
                return@launch
            }

            form.btnGetCurrentLocation.isEnabled = false
            form.btnGetCurrentLocation.text = "正在获取当前坐标…"
            form.tvLocStatus.visibility = View.VISIBLE
            form.tvLocStatus.text = "正在定位，请稍候（最多 12 秒）…"

            try {
                val fix = withContext(Dispatchers.IO) {
                    runCatching {
                        LocationHelper.current(
                            ctx,
                            timeoutMs = 12_000L,
                            acceptCachedImmediately = false,
                            useCache = false
                        )
                    }.getOrNull()
                }
                if (!isAdded || !dialog.isShowing) return@launch
                if (fix != null) {
                    applyLocationFix(form, fix)
                    return@launch
                }

                val cached = withContext(Dispatchers.IO) {
                    runCatching { LocationHelper.bestCached(lm) }.getOrNull()
                }
                if (!isAdded || !dialog.isShowing) return@launch
                if (cached != null) {
                    val cachedLat = LocationHelper.formatCoord(cached.location.latitude)
                    val cachedLon = LocationHelper.formatCoord(cached.location.longitude)
                    form.tvLocStatus.text =
                        "未获取到实时定位；最近缓存（${cached.ageText} · ${cached.provider} · 精度 ${cached.accuracy} 米）：$cachedLat, $cachedLon"
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle("未获取到实时定位")
                        .setMessage(
                            "实时定位超时，但系统保留了一份 ${cached.ageText} 的缓存定位：\n" +
                                "$cachedLat, $cachedLon（${cached.provider} · 精度 ${cached.accuracy} 米）\n\n" +
                                "是否将该缓存坐标填入输入框？"
                        )
                        .setPositiveButton("填入缓存坐标") { _, _ ->
                            if (isAdded && dialog.isShowing) applyLocationFix(form, cached)
                        }
                        .setNeutralButton("重试") { _, _ ->
                            if (isAdded && dialog.isShowing) form.btnGetCurrentLocation.performClick()
                        }
                        .setNegativeButton("手动填写", null)
                        .show()
                } else {
                    form.tvLocStatus.text = "未获取到当前坐标；请到窗边重试、确认定位已开启，或点「测试定位」排查"
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle("获取当前坐标失败")
                        .setMessage(
                            "没有获取到可用定位。\n\n" +
                                "· 请确认系统「位置信息」已打开\n" +
                                "· 室内信号较弱时可到窗边或室外重试\n" +
                                "· 也可点击「测试定位」查看各定位源状态，或直接手动填写"
                        )
                        .setPositiveButton("重试") { _, _ ->
                            if (isAdded && dialog.isShowing) form.btnGetCurrentLocation.performClick()
                        }
                        .setNegativeButton("手动填写", null)
                        .show()
                }
            } finally {
                if (isAdded && dialog.isShowing) {
                    form.btnGetCurrentLocation.isEnabled = true
                    form.btnGetCurrentLocation.text = "获取当前坐标并填入"
                }
            }
        }

    private fun applyLocationFix(form: DialogLocationBinding, fix: LocationHelper.Fix) {
        val rawLat = fix.location.latitude
        val rawLon = fix.location.longitude
        if (!rawLat.isFinite() || !rawLon.isFinite() || rawLat !in -90.0..90.0 || rawLon !in -180.0..180.0) {
            form.tvLocStatus.visibility = View.VISIBLE
            form.tvLocStatus.text = "获取到的坐标无效，请重试或手动填写"
            toast("获取到的坐标无效")
            return
        }
        val latText = LocationHelper.formatCoord(rawLat)
        val lonText = LocationHelper.formatCoord(rawLon)
        form.etLat.setText(latText)
        form.etLon.setText(lonText)
        form.tilLat.error = null
        form.tilLon.error = null
        val src = if (fix.fromCache) "缓存" else "实时"
        val warn = when {
            fix.coarse -> "\n⚠ 精度较粗（约 ${fix.accuracy} 米），可能超出签到范围"
            fix.stale -> "\n⚠ 这是 ${fix.ageText} 的定位，请确认是否准确"
            else -> ""
        }
        form.tvLocStatus.visibility = View.VISIBLE
        form.tvLocStatus.text =
            "已原样填入（$src · ${fix.provider} · 精度 ${fix.accuracy} 米 · ${fix.ageText}）$warn"
        LogStore.add(
            "[定位] 获取当前坐标并填入：$latText,$lonText（$src · ${fix.provider} · 精度 ${fix.accuracy}m · 固定原样提交）",
            true
        )
        toast("已填入当前坐标")
    }

    private fun saveFavoriteLocation(form: DialogLocationBinding) {
        val latitude = form.etLat.text?.toString()?.trim().orEmpty()
        val longitude = form.etLon.text?.toString()?.trim().orEmpty()
        val lat = latitude.toDoubleOrNull()
        val lon = longitude.toDoubleOrNull()
        if (latitude.isBlank() || longitude.isBlank() || lat == null || lon == null ||
            !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0
        ) {
            toast("先填写有效的经纬度，再收藏")
            return
        }
        val input = android.widget.EditText(requireContext()).apply {
            hint = "收藏名称，例如：学校 / 教室"
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("收藏当前坐标")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) {
                    toast("请输入收藏名称")
                    return@setPositiveButton
                }
                val favorites = Settings.favoriteLocations
                if (favorites.any { it.name.equals(name, ignoreCase = true) }) {
                    toast("已存在同名收藏，请换一个名称")
                    return@setPositiveButton
                }
                Settings.favoriteLocations = favorites + Settings.FavoriteLocation(name, latitude, longitude)
                toast("已收藏“$name”")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showFavoriteLocations(form: DialogLocationBinding) {
        val favorites = Settings.favoriteLocations.toMutableList()
        if (favorites.isEmpty()) {
            toast("还没有收藏位置")
            return
        }
        val list = android.widget.ListView(requireContext())
        val adapter = android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_list_item_1, android.R.id.text1,
            favorites.map { "${it.name} · ${it.latitude}, ${it.longitude}" }
        )
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("选择收藏位置（长按可删除）")
            .setView(list)
            .setNegativeButton("关闭", null)
            .create()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val favorite = favorites.getOrNull(position) ?: return@setOnItemClickListener
            form.etLat.setText(favorite.latitude)
            form.etLon.setText(favorite.longitude)
            form.tilLat.error = null
            form.tilLon.error = null
            dialog.dismiss()
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            val favorite = favorites.getOrNull(position) ?: return@setOnItemLongClickListener true
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("删除收藏位置？")
                .setMessage(favorite.name)
                .setPositiveButton("删除") { _, _ ->
                    favorites.removeAt(position)
                    Settings.favoriteLocations = favorites.toList()
                    if (favorites.isEmpty()) dialog.dismiss()
                    else {
                        adapter.clear()
                        adapter.addAll(favorites.map { "${it.name} · ${it.latitude}, ${it.longitude}" })
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }
        dialog.show()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun runWithLocationPermission(action: () -> Unit) {
        if (hasLocationPermission()) action() else {
            pendingLocationAction = action
            locationPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    private fun showCoursePicker() {
        val accounts = AccountStore.accounts.value
        if (accounts.isEmpty()) return showStatus("还没有添加账号")
        showStatus("正在拉取课程列表…")
        viewLifecycleOwner.lifecycleScope.launch {
            b.progress.visibility = View.VISIBLE
            val courses = withContext(Dispatchers.IO) {
                val acc = accounts.first().copy()
                val s = CxSession(acc)
                if (!s.hasCookies() || !s.checkSession()) {
                    if (s.login().isNotEmpty()) return@withContext emptyList()
                }
                AccountStore.upsert(acc)
                runCatching { CxApi(s).getCourses() }.getOrDefault(emptyList())
            }
            b.progress.visibility = View.GONE
            if (courses.isEmpty()) return@launch showStatus("没拉到课程（会话可能已失效）")

            val keys = courses.map { "${it.courseId}:${it.classId}" }
            val labels = courses.map { c -> "${c.name.ifBlank { "未命名课程" }}  ·  ${c.courseId}" }.toTypedArray()
            val checked = BooleanArray(courses.size) { keys[it] in Settings.courseFilter }

            MaterialAlertDialogBuilder(requireContext())
                .setTitle("选择要签到的课堂（都不勾 = 全部）")
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("保存") { _, _ ->
                    val sel = keys.filterIndexed { i, _ -> checked[i] }.toSet()
                    Settings.courseFilter = sel
                    Settings.courseNames = courses
                        .mapIndexed { i, c -> keys[i] to c.name.ifBlank { c.courseId } }
                        .filter { it.first in sel }
                        .toMap()
                    refreshHeader()
                    showStatus(if (sel.isEmpty()) "已选：全部课程" else "已选 ${sel.size} 个课堂")
                }
                .setNeutralButton("全部课程") { _, _ ->
                    Settings.courseFilter = emptySet()
                    Settings.courseNames = emptyMap()
                    refreshHeader()
                    showStatus("已选：全部课程")
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /**
     * 弹人工滑块并等结果。
     *
     * 调用方（[SignPlanner]）已经把多个账号的验证码排成队列，一次只会进来一个；
     * 这里再自己守一道：超时/取消就把挂起点撤掉，避免迟到的页面结果发给下一个账号。
     */
    private suspend fun askHumanCaptcha(p: SignFlow.CaptchaPrompt): String? {
        if (!isAdded) return null
        val d = CompletableDeferred<String?>()
        val wait = CaptchaWait(p, d)
        pendingCaptcha = wait
        showStatus("${p.title} 需要人机验证，请滑动拼图")
        withContext(Dispatchers.Main) {
            captchaLauncher.launch(
                CaptchaActivity.intent(
                    requireContext(), p.accountId,
                    CaptchaActivity.CAPTCHA_SIGN, CaptchaActivity.TYPE_SLIDE,
                    "${p.reason}，请完成拼图后继续签到",
                    title = p.title
                )
            )
        }
        val v = withTimeoutOrNull(CAPTCHA_WAIT_MS) { d.await() }
        if (pendingCaptcha === wait) pendingCaptcha = null
        if (v.isNullOrBlank()) {
            showStatus("${p.title} 人机验证未完成，这个账号先跳过")
            LogStore.add("[人机验证] ${p.title} 未完成，标记为需人工", false)
        }
        return v
    }

    private fun locSummary(): String = if (Settings.latitude.isNotBlank() && Settings.longitude.isNotBlank()) {
        "${Settings.latitude}, ${Settings.longitude} · 原样提交"
    } else {
        "未设置"
    }

    private fun courseSummary(): String =
        if (Settings.courseFilter.isEmpty()) "全部课堂" else "${Settings.courseFilter.size} 个课堂"

    private fun refreshHeader() {
        val all = AccountStore.accounts.value
        val picked = selectedAccounts()
        b.tvAccounts.text = when {
            all.isEmpty() -> "还没有添加账号"
            Settings.signAccountIds.isEmpty() || picked.size == all.size -> "签到账号：全部 ${all.size} 个"
            else -> "签到账号：${picked.size}/${all.size} 个 · ${picked.joinToString("、") { it.display }}"
        }
        b.tvCourses.text = "课堂范围：${courseSummary()}"
        b.tvLocation.text = "位置签到：${locSummary()}"
        updateImPushUi(ImPushManager.status.value)
        b.btnPickAccounts.text = if (Settings.signAccountIds.isEmpty()) "选择账号" else "账号 ${picked.size}"
        b.btnPickCourses.text = if (Settings.courseFilter.isEmpty()) "全部课堂" else "课堂 ${Settings.courseFilter.size}"
    }

    private fun showStatus(text: String) {
        _b?.tvStatus?.text = text
    }

    /**
     * 诊断：直接跑一遍自动解验证码。
     * 验证码服务与具体活动无关，所以不需要有进行中的签到也能测。
     */
}

/** 一行输入框的 MaterialDialog 小封装 */
object MagicDialog {
    fun show(
        ctx: android.content.Context,
        title: String,
        content: View,
        onOk: () -> Unit
    ) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(content)
            .setPositiveButton("确定") { _, _ -> onOk() }
            .setNegativeButton("取消", null)
            .show()
    }
}
