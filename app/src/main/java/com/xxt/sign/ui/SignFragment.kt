package com.xxt.sign.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import android.os.SystemClock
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
import com.xxt.sign.net.QrImageDecoder
import com.xxt.sign.net.QrPayload
import com.xxt.sign.net.QrParser
import com.xxt.sign.sign.ImPushManager
import com.xxt.sign.sign.SignEngine
import com.xxt.sign.sign.SignFlow
import com.xxt.sign.sign.SignPlanner
import com.xxt.sign.sign.SignPushService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * 签到页只通过“检测签到”启动：并发拉取已选账号的活动，按首个活动类型
 * 收集一次用户输入，再把同一活动和输入应用到全部已选账号。
 */
class SignFragment : Fragment() {

    private var _b: FragmentSignBinding? = null
    private val b get() = _b!!
    private val adapter = StatusAdapter()
    private var running = false
    private var detectionJob: Job? = null
    private var pendingLocationAction: (() -> Unit)? = null

    /** 程序化改「接收通知」开关时，不要触发真正的启停副作用 */
    private var updatingImSwitch = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) toast("没给通知权限：后台提醒不会出现，签到页的卡片不受影响")
    }

    /** 结果累积，供列表滚动展示 */
    private val results = mutableListOf<StatusItem>()

    private val tabVisible = MutableStateFlow(false)
    private var forceCourseRefresh = false

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val action = pendingLocationAction
        pendingLocationAction = null
        if (grants.values.any { it } || hasLocationPermission()) action?.invoke()
        else toast("没有定位权限；可改用手动坐标")
    }

    private var visiblePushAid: String? = null
    private var notificationAid: String? = null
    private var notificationOpenedAt = 0L
    private var expirePushJob: Job? = null


    // ------------------------------------------------------------ 生命周期

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, s: Bundle?): View {
        _b = FragmentSignBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        tabVisible.value = !isHidden
        b.recycler.layoutManager = LinearLayoutManager(requireContext())
        b.recycler.adapter = adapter

        b.btnSignAll.setOnClickListener { doSignAll() }
        b.btnPickAccounts.setOnClickListener { showAccountPicker() }
        b.btnPickCourses.setOnClickListener { showCoursePicker() }
        b.btnLocation.setOnClickListener { showLocationDialog(null) }

        b.swImPush.setOnCheckedChangeListener { _, checked ->
            if (updatingImSwitch) return@setOnCheckedChangeListener
            onToggleImPush(checked)
        }
        b.btnPushSign.setOnClickListener { signFromPushCard() }
        b.btnPushIgnore.setOnClickListener { dismissPushCard() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ImPushManager.status.collect { refreshImPushUi() }
                }
                launch {
                    // 这里只当「有变化」的触发器用：卡片内容从 peekPending() 读，
                    // 已被用户处理掉的推送不会再冒出来
                    ImPushManager.events.collect { event ->
                        if (event.receivedAt > notificationOpenedAt) notificationAid = null
                        refreshPushCard()
                    }
                }
            }
        }

        refreshHeader()
    }

    override fun onResume() {
        super.onResume()
        refreshHeader()
        reconnectPushIfNeeded()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        tabVisible.value = !hidden
        if (hidden) {
            notificationAid = null
            if (detectionJob?.isActive == true) {
                detectionJob?.cancel()
                showStatus("已离开签到页，请重新检测")
            }
        }
        if (!hidden && _b != null) {
            refreshHeader()
            reconnectPushIfNeeded()
        }
    }

    /** 刷课账号换了 / 上次连失败了：回到签到页时顺手重连一次 */
    private fun reconnectPushIfNeeded() {
        if (!Settings.imPushEnabled || !isAdded) return
        val account = ImPushManager.studyAccount() ?: return
        val st = ImPushManager.status.value
        if (st.accountId == account.id && st.state != ImPushManager.State.ERROR) return
        SignPushService.start(requireContext())
    }

    override fun onDestroyView() {
        super.onDestroyView()
        pendingLocationAction = null
        tabVisible.value = false
        expirePushJob?.cancel()
        running = false
        _b = null
    }

    companion object {
        private const val INPUT_WAIT_MS = 180_000L
    }

    private fun selectedAccounts(): List<Account> = SignPlanner.selectedAccounts()

    /**
     * 账号多选。
     *
     * 只影响「立即签到」这次按钮拉取哪些账号的签到任务，不改登录态、不改巡检。
     * 「全选」= 清空选择集合（等于老的「所有账号」）。
     */
    private fun showAccountPicker() {
        if (running) return toast("请等待本次操作完成")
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
            }
            .setNeutralButton("全选") { _, _ ->
                Settings.signAccountIds = emptySet()
                refreshHeader()
                showStatus("已选：全部账号")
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

    private fun doSignAll(requestedAid: String? = null) {
        val accounts = selectedAccounts()
        if (accounts.isEmpty()) return showStatus("没有可用的已选账号，请重新选择账号")
        if (running) return toast("上一个任务还在跑")
        val filter = Settings.courseFilter
        running = true
        b.progress.visibility = View.VISIBLE
        b.btnSignAll.text = "检测签到"
        adapter.clear()
        results.clear()
        showStatus("正在检测 ${accounts.size} 个账号的签到…")
        detectionJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = try {
                SignPlanner.detect(accounts, filter, forceCourses = forceCourseRefresh || requestedAid != null, requestedAid = requestedAid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showStatus("检测失败：${e.message}，请重试")
                b.btnSignAll.text = "重新检测"
                return@launch
            } finally {
                running = false
                _b?.progress?.visibility = View.GONE
            }
            val task = result.task
            forceCourseRefresh = task == null
            if (!isResumed || isHidden) {
                showStatus("签到页不在前台，请重新检测")
            } else if (filter != Settings.courseFilter || accounts.map { it.id }.toSet() != selectedAccounts().map { it.id }.toSet()) {
                showStatus("账号或课堂范围已变化，请重新检测")
            } else if (task != null) {
                showStatus("已检测到活动：${task.title}")
                handlePicked(task)
                return@launch
            } else if (result.failed > 0 || result.timedOut) {
                val scope = if (result.checked > 0) "部分查询失败" else "全部查询失败"
                val why = if (result.timedOut) "检测超时" else "请检查网络或账号登录状态"
                showStatus("$scope：$why，未确认是否有签到。点击重新检测。")
            } else {
                showStatus(if (requestedAid == null) "当前课堂范围内没有进行中的签到或签退" else "没有查到这条推送对应的进行中活动")
            }
            b.btnSignAll.text = "重新检测"
        }
    }

    private fun handlePicked(d: SignPlanner.Detected) {
        when (d.requirement) {
            SignPlanner.Requirement.QR_CODE -> requestQrInput(d)

            SignPlanner.Requirement.SIGN_CODE -> promptSignCode(d)
            SignPlanner.Requirement.LOCATION -> promptLocation(d)
            SignPlanner.Requirement.PHOTO, SignPlanner.Requirement.NONE -> executePlan(d, null, null)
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

    private fun requestQrInput(target: SignPlanner.Detected) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("提供签到二维码 · ${target.title}")
            .setItems(arrayOf("打开相机扫码", "从相册选择二维码")) { _, which ->
                readQr(target, camera = which == 0)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 请求目标只存在于本次协程。相机与相册均使用独立回调，解码完成前禁止发起新检测。 */
    private fun readQr(target: SignPlanner.Detected, camera: Boolean) {
        if (running) return toast("请等待当前操作完成")
        running = true
        b.progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val scannedAt: Long
            val payload: QrPayload
            try {
                val text = if (camera) {
                    if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) !=
                        PackageManager.PERMISSION_GRANTED &&
                        awaitInput(ActivityResultContracts.RequestPermission()) { Manifest.permission.CAMERA } != true) {
                        return@launch showStatus("没有相机权限，可以从相册选择二维码")
                    }
                    awaitInput(ScanContract()) {
                        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("对准教室大屏上的签到二维码，尽量让二维码占满取景框")
                            .setBeepEnabled(false).setOrientationLocked(false).setCameraId(0)
                            .setBarcodeImageEnabled(false).setCaptureActivity(QrCaptureActivity::class.java)
                    }?.contents
                } else {
                    val uri = awaitInput(ActivityResultContracts.GetContent()) { "image/*" }
                        ?: return@launch showStatus("已取消选择图片或等待超时")
                    showStatus("正在识别相册里的二维码…")
                    withContext(Dispatchers.IO) { runCatching { decodeQrFromUri(uri) }.getOrNull() }
                }
                if (text.isNullOrBlank()) return@launch showStatus("未取得二维码，请重新扫码或换一张图片")
                scannedAt = SystemClock.elapsedRealtime()
                payload = QrParser.parse(text)
                if (!payload.usable) return@launch showStatus("二维码内容无法识别，请重新扫描签到二维码")
                if (!payload.aid.isNullOrBlank() && payload.aid != target.aid) {
                    return@launch showStatus("二维码与所选活动不一致，请确认课堂范围后重新检测")
                }
                if (!awaitForeground()) return@launch showStatus("操作已超时，请重新扫码")
            } finally {
                running = false
                _b?.progress?.visibility = View.GONE
            }
            executePlan(target, payload, null, scannedAt)
        }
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
        signCode: String?,
        scannedAt: Long = 0L
    ) {
        if (d.fromPush && ImPushManager.peekPending(d.aid) == null) return showStatus("推送已过期，请重新检测")
        if (!d.inScope(Settings.courseFilter)) return showStatus("课堂范围已变化，请重新检测")
        val accounts = selectedAccounts()
        if (!d.matches(accounts)) return showStatus("勾选账号已改变，本次未提交，请重新检测")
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
                    scannedAt = scannedAt,
                    signCode = signCode,
                    onProgress = ::showStatus,
                    onResult = { o ->
                        results.add(StatusItem("${o.title} · ${o.status.label}", o.detail, o.ok,
                            uncertain = o.status == SignEngine.SignStatus.UNKNOWN))
                        adapter.submit(results.toList())
                        context?.let { ctx ->
                            SignRecordStore.add(ctx, SignRecord(o.title, System.currentTimeMillis(), o.ok, o.detail, o.status.label))
                        }
                    },
                    askHuman = { p -> askHumanCaptcha(p) },
                    askPhoto = { p -> askImage(p) },
                    askFace = { p -> askImage(p) }
                )
                if (rs.isNotEmpty() && rs.all { it.ok } && (d.fromPush || ImPushManager.peekPending(d.aid)?.detected?.matches(accounts) == true)) {
                    consumePush(d.aid)
                    refreshPushCard()
                }
                showStatus("${SignPlanner.summary(rs)}（${d.title}）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showStatus("出错：${e.message}")
            } finally {
                running = false
                _b?.progress?.visibility = View.GONE
            }
        }
    }

    // ---------------------------------------------------------- 设置

    /** 选择系统定位来源坐标系（默认 WGS-84 → 自动转 BD-09；模拟定位可按注入坐标系调整） */
    private fun showSystemCoordPicker(current: String, onPicked: (String) -> Unit) {
        val options = listOf(
            Settings.COORD_WGS84 to "WGS-84 · Android 原生定位（默认，自动转 BD-09）",
            Settings.COORD_GCJ02 to "GCJ-02 · 模拟定位注入高德/腾讯坐标（自动转 BD-09）",
            Settings.COORD_BD09 to "BD-09 · 模拟定位已直接注入百度坐标（原样使用）",
            Settings.COORD_NONE to "原样 · 不做任何转换（等价于 BD-09，历史配置兼容）"
        )
        val index = options.indexOfFirst { it.first == current }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("系统定位来源坐标系")
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), index) { dialog, which ->
                dialog.dismiss()
                onPicked(options[which].first)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showLocationDialog(then: (() -> Unit)?) {
        val form = DialogLocationBinding.inflate(layoutInflater)
        form.etLat.setText(Settings.latitude)
        form.etLon.setText(Settings.longitude)
        var selectedUseCurrent = Settings.useCurrentLocation
        var selectedSystemSource = Settings.systemCoordSource
        var lastFetchedFix: LocationHelper.Fix? = null
        var fetchJob: Job? = null
        var testJob: Job? = null

        fun renderPreview() {
            val latText = form.etLat.text?.toString()?.trim().orEmpty()
            val lonText = form.etLon.text?.toString()?.trim().orEmpty()
            val valid = CxApi.resolveRawLocation(latText, lonText)
            if (valid == null) {
                form.tvSubmitPreview.visibility = View.GONE
            } else {
                val fav = Settings.matchedFavoriteName(valid.lat, valid.lon)
                form.tvSubmitPreview.visibility = View.VISIBLE
                form.tvSubmitPreview.text = "将原样提交：${valid.lat}, ${valid.lon}" +
                    (fav?.let { " · $it" } ?: "") + "（不做换算，填什么发什么）"
            }
        }

        /** 老版本存的是 GCJ-02/WGS-84，直接原样发会偏一个百度偏移；提醒一次 */
        fun renderLegacyHint() {
            if (selectedUseCurrent) return
            val latText = form.etLat.text?.toString()?.trim().orEmpty()
            val lonText = form.etLon.text?.toString()?.trim().orEmpty()
            CxApi.resolveRawLocation(latText, lonText) ?: return
            if (Settings.coordSource == Settings.COORD_BD09) return
            form.tvLocStatus.visibility = View.VISIBLE
            form.tvLocStatus.text =
                "当前保存的是旧版坐标（${Settings.coordSourceLabel()}）。若它来自高德/腾讯地图，" +
                    "点「粘贴 / 坐标转换」转成 BD-09 再保存 —— 平台按 BD-09 比对，差约 900 米。"
        }

        fun renderSystemSource() {
            form.btnSystemCoordSource.text =
                "定位源坐标系：${Settings.coordSourceShortLabel(selectedSystemSource)}"
            val how = when (selectedSystemSource) {
                Settings.COORD_WGS84 -> "WGS-84 → BD-09"
                Settings.COORD_GCJ02 -> "GCJ-02 → BD-09"
                Settings.COORD_BD09 -> "BD-09 原样"
                else -> "原样（不转换）"
            }
            form.tvRealtimeHint.text =
                if (selectedUseCurrent) "签到时实时定位：$how"
                else "点「获取当前坐标并填入」时：$how"
        }

        fun renderMode() {
            form.groupFixed.visibility = if (selectedUseCurrent) View.GONE else View.VISIBLE
            form.groupRealtime.visibility = if (selectedUseCurrent) View.VISIBLE else View.GONE
            form.btnPasteOrConvert.visibility = if (selectedUseCurrent) View.GONE else View.VISIBLE
            renderSystemSource()
            renderPreview()
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("位置签到")
            .setView(form.root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()

        form.toggleLocationMode.check(
            if (selectedUseCurrent) R.id.btnModeRealtime else R.id.btnModeFixed
        )
        form.toggleLocationMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val nowRealtime = checkedId == R.id.btnModeRealtime
            if (selectedUseCurrent == nowRealtime) return@addOnButtonCheckedListener
            selectedUseCurrent = nowRealtime
            renderMode()
            if (nowRealtime) runWithLocationPermission { }
        }

        form.btnPickFavorite.setOnClickListener { showFavoriteLocations(form) { renderPreview() } }
        form.btnSaveFavorite.setOnClickListener { saveFavoriteLocation(form) { renderPreview() } }
        form.btnSystemCoordSource.setOnClickListener {
            showSystemCoordPicker(selectedSystemSource) { picked ->
                selectedSystemSource = picked
                renderSystemSource()
            }
        }
        form.btnFillCurrentLocation.setOnClickListener {
            runWithLocationPermission {
                if (!isAdded || !dialog.isShowing) return@runWithLocationPermission
                fetchJob?.cancel()
                fetchJob = fetchAndFillCurrentLocation(form, dialog, selectedSystemSource) { rawFix ->
                    lastFetchedFix = rawFix
                    renderPreview()
                }
            }
        }
        form.btnPasteOrConvert.setOnClickListener {
            showPasteOrConvertDialog(form, lastFetchedFix) { newSystemSource ->
                if (newSystemSource != null) {
                    selectedSystemSource = newSystemSource
                    renderSystemSource()
                }
                renderPreview()
            }
        }
        form.etLat.doAfterTextChanged { renderPreview() }
        form.etLon.doAfterTextChanged { renderPreview() }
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

        renderMode()
        renderLegacyHint()

        dialog.setOnDismissListener {
            fetchJob?.cancel()
            testJob?.cancel()
            pendingLocationAction = null
        }
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val latText = form.etLat.text?.toString()?.trim().orEmpty()
                val lonText = form.etLon.text?.toString()?.trim().orEmpty()
                if (!selectedUseCurrent) {
                    val lat = latText.toDoubleOrNull()
                    val lon = lonText.toDoubleOrNull()
                    val invalidLat = latText.isBlank() || lat == null || !lat.isFinite() || lat !in -90.0..90.0
                    val invalidLon = lonText.isBlank() || lon == null || !lon.isFinite() || lon !in -180.0..180.0
                    val placeholder = !invalidLat && !invalidLon &&
                        ((lat == 0.0 && lon == 0.0) || (lat == -1.0 && lon == -1.0))
                    form.tilLat.error = when {
                        invalidLat -> "请输入 -90 至 90 的纬度，或点击「获取当前坐标并填入」"
                        placeholder -> "0,0 / -1,-1 是无效占位坐标"
                        else -> null
                    }
                    form.tilLon.error = when {
                        invalidLon -> "请输入 -180 至 180 的经度，或点击「获取当前坐标并填入」"
                        placeholder -> "0,0 / -1,-1 是无效占位坐标"
                        else -> null
                    }
                    if (invalidLat || invalidLon || placeholder) return@setOnClickListener
                    Settings.latitude = latText
                    Settings.longitude = lonText
                    Settings.coordSource = Settings.COORD_BD09
                } else if (CxApi.resolveRawLocation(latText, lonText) != null) {
                    // 实时模式下如果框内有合法固定坐标，一并顺手保存，切回固定模式不丢
                    Settings.latitude = latText
                    Settings.longitude = lonText
                }
                Settings.useCurrentLocation = selectedUseCurrent
                Settings.systemCoordSource = selectedSystemSource
                dialog.dismiss()
                refreshHeader()
                showStatus(
                    if (selectedUseCurrent) {
                        "已切换为「使用当前位置」（${Settings.systemCoordLabel(selectedSystemSource)}）"
                    } else {
                        val fav = Settings.matchedFavoriteName(latText, lonText)
                        val label = fav?.let { "$it · $latText, $lonText" } ?: "$latText, $lonText"
                        "固定坐标已保存：$label（BD-09 原样提交）"
                    }
                )
                then?.invoke()
            }
        }
        dialog.show()
    }

    private fun showPasteOrConvertDialog(
        form: DialogLocationBinding,
        lastFetchedFix: LocationHelper.Fix?,
        onDone: (newSystemSource: String?) -> Unit
    ) {
        val items = mutableListOf(
            "从剪贴板粘贴坐标（自动识别 经度,纬度 / 纬度,经度）",
            "当前框内是高德/腾讯坐标 (GCJ-02) → 转为 BD-09",
            "当前框内是原生 GPS 坐标 (WGS-84) → 转为 BD-09"
        )
        val fetchedMock = lastFetchedFix?.let {
            LocationHelper.toBd09Fix(it, Settings.systemCoordSource)?.isMock
        } == true
        if (fetchedMock) {
            items += "刚才获取的定位是模拟定位：原样填入（不转换）"
            items += "刚才获取的定位是高德模拟定位：按 GCJ-02 → BD-09 重算"
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("粘贴与坐标转换（目标：BD-09）")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(requireContext())?.toString().orEmpty()
                        val pair = CxApi.parseCoordPair(clip)
                        if (pair == null) {
                            toast("剪贴板里没识别到经纬度（示例：118.909803,31.895262）")
                        } else {
                            form.etLat.setText(pair.first)
                            form.etLon.setText(pair.second)
                            form.tilLat.error = null
                            form.tilLon.error = null
                            toast("已填入：${pair.first}, ${pair.second}")
                            onDone(null)
                        }
                    }
                    1 -> convertInputsInPlace(form, Settings.COORD_GCJ02, "高德/腾讯 (GCJ-02)") { onDone(null) }
                    2 -> convertInputsInPlace(form, Settings.COORD_WGS84, "GPS (WGS-84)") { onDone(null) }
                    3 -> lastFetchedFix?.let { fix ->
                        applyLocationFix(form, fix, Settings.COORD_BD09)
                        onDone(Settings.COORD_BD09)
                    }
                    4 -> lastFetchedFix?.let { fix ->
                        applyLocationFix(form, fix, Settings.COORD_GCJ02)
                        onDone(Settings.COORD_GCJ02)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun convertInputsInPlace(
        form: DialogLocationBinding,
        fromSource: String,
        label: String,
        onDone: () -> Unit
    ) {
        val latText = form.etLat.text?.toString()?.trim().orEmpty()
        val lonText = form.etLon.text?.toString()?.trim().orEmpty()
        val converted = CxApi.resolveBd09Location(latText, lonText, fromSource)
        if (converted == null) {
            toast("先在框里填入有效经纬度，再转换")
            return
        }
        form.etLat.setText(converted.lat)
        form.etLon.setText(converted.lon)
        form.tilLat.error = null
        form.tilLon.error = null
        form.tvLocStatus.visibility = View.VISIBLE
        form.tvLocStatus.text = "已将 $label 换算为 BD-09：${converted.lat}, ${converted.lon}"
        toast("已换算为 BD-09")
        onDone()
    }

    private fun fetchAndFillCurrentLocation(
        form: DialogLocationBinding,
        dialog: AlertDialog,
        systemSource: String,
        onFilled: (LocationHelper.Fix) -> Unit
    ): Job = viewLifecycleOwner.lifecycleScope.launch {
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

        form.btnFillCurrentLocation.isEnabled = false
        form.btnFillCurrentLocation.text = "正在获取当前坐标…"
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
                if (applyLocationFix(form, fix, systemSource)) onFilled(fix)
                return@launch
            }

            val cached = withContext(Dispatchers.IO) {
                runCatching { LocationHelper.bestCached(lm) }.getOrNull()
            }
            if (!isAdded || !dialog.isShowing) return@launch
            if (cached != null) {
                val preview = LocationHelper.toBd09Fix(cached, systemSource)
                if (preview != null) {
                    form.tvLocStatus.text =
                        "未获取到实时定位；最近缓存（${preview.ageText} · ${preview.provider} · 精度 ${preview.accuracy} 米）：${preview.latText}, ${preview.lonText}"
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle("未获取到实时定位")
                        .setMessage(
                            "实时定位超时，但系统保留了一份 ${preview.ageText} 的缓存定位：\n" +
                                "BD-09：${preview.latText}, ${preview.lonText}（${preview.provider} · 精度 ${preview.accuracy} 米）\n\n" +
                                "是否将该缓存坐标填入输入框？"
                        )
                        .setPositiveButton("填入缓存坐标") { _, _ ->
                            if (isAdded && dialog.isShowing && applyLocationFix(form, cached, systemSource)) {
                                onFilled(cached)
                            }
                        }
                        .setNeutralButton("重试") { _, _ ->
                            if (isAdded && dialog.isShowing) form.btnFillCurrentLocation.performClick()
                        }
                        .setNegativeButton("手动填写", null)
                        .show()
                    return@launch
                }
            }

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
                    if (isAdded && dialog.isShowing) form.btnFillCurrentLocation.performClick()
                }
                .setNegativeButton("手动填写", null)
                .show()
        } finally {
            if (isAdded && dialog.isShowing) {
                form.btnFillCurrentLocation.isEnabled = true
                form.btnFillCurrentLocation.text = "获取当前坐标并填入"
            }
        }
    }

    private fun applyLocationFix(
        form: DialogLocationBinding,
        fix: LocationHelper.Fix,
        systemSource: String
    ): Boolean {
        val bd = LocationHelper.toBd09Fix(fix, systemSource)
        if (bd == null) {
            form.tvLocStatus.visibility = View.VISIBLE
            form.tvLocStatus.text = "获取到的坐标无效（可能是 0,0 / -1,-1 占位值），请重试或手动填写"
            toast("获取到的坐标无效")
            return false
        }
        form.etLat.setText(bd.latText)
        form.etLon.setText(bd.lonText)
        form.tilLat.error = null
        form.tilLon.error = null

        val src = if (bd.fromCache) "缓存" else "实时"
        val notes = buildList {
            if (bd.coarse) add("⚠ 精度较粗（约 ${bd.accuracy} 米），可能超出签到范围")
            if (fix.stale) add("⚠ 这是 ${bd.ageText} 的定位，请确认是否准确")
            if (bd.isMock) add("ℹ 检测到模拟定位；若模拟软件注入的不是 ${Settings.coordSourceShortLabel(systemSource)}，可在左下角「粘贴 / 坐标转换」重算")
        }
        form.tvLocStatus.visibility = View.VISIBLE
        form.tvLocStatus.text = buildString {
            append("已填入 BD-09（$src · ${bd.provider} · 精度 ${bd.accuracy} 米 · ${bd.ageText} · ${bd.note}）")
            notes.forEach { append('\n').append(it) }
        }
        LogStore.add(
            "[定位] 获取当前位置成功（$src · ${bd.provider} · 精度 ${bd.accuracy}m）",
            true
        )
        toast("已填入当前坐标（BD-09）")
        return true
    }

    private fun saveFavoriteLocation(form: DialogLocationBinding, onSaved: () -> Unit) {
        val latitude = form.etLat.text?.toString()?.trim().orEmpty()
        val longitude = form.etLon.text?.toString()?.trim().orEmpty()
        if (CxApi.resolveRawLocation(latitude, longitude) == null) {
            toast("先填写或获取有效的经纬度，再收藏")
            return
        }
        val input = android.widget.EditText(requireContext()).apply {
            hint = "收藏名称，例如：一教302 / 实验楼"
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("收藏当前坐标（BD-09）")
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
                Settings.favoriteLocations = favorites + Settings.FavoriteLocation(
                    name, latitude, longitude, Settings.COORD_BD09
                )
                toast("已收藏“$name”")
                onSaved()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showFavoriteLocations(form: DialogLocationBinding, onPicked: () -> Unit) {
        val favorites = Settings.favoriteLocations.toMutableList()
        if (favorites.isEmpty()) {
            toast("还没有收藏位置")
            return
        }
        fun labelOf(it: Settings.FavoriteLocation): String =
            if (it.coordSource == Settings.COORD_GCJ02 || it.coordSource == Settings.COORD_WGS84) {
                "${it.name} · ${it.latitude}, ${it.longitude}（旧 ${Settings.coordSourceShortLabel(it.coordSource)}，选用时转 BD-09）"
            } else {
                "${it.name} · ${it.latitude}, ${it.longitude}"
            }

        val list = android.widget.ListView(requireContext())
        val adapter = android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_list_item_1, android.R.id.text1,
            favorites.map(::labelOf)
        )
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("选择收藏位置（长按可删除）")
            .setView(list)
            .setNegativeButton("关闭", null)
            .create()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val favorite = favorites.getOrNull(position) ?: return@setOnItemClickListener
            val converted = if (favorite.coordSource == Settings.COORD_GCJ02 ||
                favorite.coordSource == Settings.COORD_WGS84
            ) {
                CxApi.resolveBd09Location(favorite.latitude, favorite.longitude, favorite.coordSource)
            } else null
            form.etLat.setText(converted?.lat ?: favorite.latitude)
            form.etLon.setText(converted?.lon ?: favorite.longitude)
            form.tilLat.error = null
            form.tilLon.error = null
            if (converted != null) {
                toast("已将旧收藏“${favorite.name}”换算为 BD-09 填入")
            }
            onPicked()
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
                        adapter.addAll(favorites.map(::labelOf))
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
        if (running) return toast("请等待当前操作完成")
        val accounts = selectedAccounts()
        if (accounts.isEmpty()) return showStatus("请先选择可用的签到账号")
        val ids = accounts.map { it.id }.toSet()
        showStatus("正在读取已选账号的课堂…")
        running = true
        b.progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val lists = try {
                accounts.map { acc ->
                    async(Dispatchers.IO) {
                        try {
                            val (session, _) = SignEngine.prepareSignAccount(acc)
                            session?.let { CxApi(it).catalog(force = true) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) { null }
                    }
                }.awaitAll()
            } finally {
                running = false
                _b?.progress?.visibility = View.GONE
            }
            if (isHidden || !isResumed) return@launch
            if (ids != selectedAccounts().map { it.id }.toSet()) return@launch showStatus("账号已变化，请重新选择课堂")
            val courses = lists.filterNotNull().flatMap { it.courses }.distinctBy { it.key }
            val failures = lists.count { it?.complete != true }
            if (courses.isEmpty()) {
                val why = if (failures > 0) "课堂读取不完整，可重新读取或切换到全部课堂" else "已选账号暂无课堂"
                showStatus(why)
                MaterialAlertDialogBuilder(requireContext()).setMessage(why)
                    .setPositiveButton("重新读取") { _, _ -> showCoursePicker() }
                    .setNeutralButton("全部课堂") { _, _ -> resetCourseFilter() }
                    .setNegativeButton("取消", null).show()
                return@launch
            }
            val previous = Settings.courseFilter
            val names = Settings.courseNames
            showStatus(if (failures > 0) "只读取了部分课堂，未读取的原选择会保留" else "已读取 ${courses.size} 个课堂")
            val keys = courses.map { "${it.courseId}:${it.classId}" }
            val labels = courses.map { "${it.name.ifBlank { it.courseId }} · 班级 ${it.classId}" }.toTypedArray()
            val checked = BooleanArray(courses.size) { keys[it] in previous }

            MaterialAlertDialogBuilder(requireContext())
                .setTitle(if (failures > 0) "仅显示已读取课堂，保留其他选择" else "选择要签到的课堂（都不勾 = 全部）")
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("保存") { _, _ ->
                    val retained = if (failures > 0) previous - keys.toSet() else emptySet()
                    val sel = keys.filterIndexed { i, _ -> checked[i] }.toSet() + retained
                    Settings.courseFilter = sel
                    Settings.courseNames = names.filterKeys { it in retained } + courses
                        .mapIndexed { i, c -> keys[i] to c.name.ifBlank { c.courseId } }
                        .filter { it.first in sel }
                        .toMap()
                    refreshHeader()
                    showStatus(if (sel.isEmpty()) "已选：全部课程" else "已选 ${sel.size} 个课堂")
                }
                .setNeutralButton("全部课堂") { _, _ -> resetCourseFilter() }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun resetCourseFilter() {
        Settings.courseFilter = emptySet()
        Settings.courseNames = emptyMap()
        forceCourseRefresh = true
        refreshHeader()
        showStatus("已选全部课堂")
    }

    private suspend fun awaitForeground(): Boolean = withTimeoutOrNull(INPUT_WAIT_MS) {
        while (true) {
            tabVisible.first { it }
            if (viewLifecycleOwner.lifecycle.withResumed { !isHidden }) break
        }
        true
    } == true

    /** 每次调用独立注册，超时、取消和页面销毁时解绑。旧页面的返回值不能进入后续请求。 */
    private suspend fun <I, O> awaitInput(contract: ActivityResultContract<I, O>, input: () -> I): O? =
        withContext(Dispatchers.Main.immediate) {
            if (!isAdded || _b == null || !awaitForeground()) return@withContext null
            val result = CompletableDeferred<O>()
            val launcher = requireActivity().activityResultRegistry.register(
                "sign-input-${java.util.UUID.randomUUID()}", contract
            ) { result.complete(it) }
            try {
                launcher.launch(input())
                withTimeoutOrNull(INPUT_WAIT_MS) { result.await() }
            } catch (e: android.content.ActivityNotFoundException) {
                toast("未找到可以处理该操作的应用")
                null
            } finally {
                launcher.unregister()
                result.cancel()
            }
        }

    private suspend fun askHumanCaptcha(p: SignFlow.CaptchaPrompt): String? {
        val res = awaitInput(ActivityResultContracts.StartActivityForResult()) {
            CaptchaActivity.intent(
                requireContext(), p.accountId, CaptchaActivity.CAPTCHA_SIGN, CaptchaActivity.TYPE_SLIDE,
                "${p.reason}，请完成拼图后继续签到", title = p.title,
                deadline = android.os.SystemClock.elapsedRealtime() + INPUT_WAIT_MS
            )
        }
        return res?.takeIf { it.resultCode == android.app.Activity.RESULT_OK }
            ?.data?.getStringExtra(CaptchaActivity.RESULT_VALIDATE)?.takeIf { it.isNotBlank() }
    }

    private suspend fun askImage(p: SignFlow.ImagePrompt): ByteArray? {
        val what = if (p.forFace) "人脸照片" else "签到照片"
        showStatus("${p.title} 请选择$what")
        val uri = awaitInput(ActivityResultContracts.GetContent()) { "image/*" } ?: return null
        val resolver = context?.contentResolver ?: return null
        val bytes = withContext(Dispatchers.IO) {
            runCatching { SignImage.readJpeg(resolver, uri) }.getOrNull()
        }
        if (bytes == null || bytes.isEmpty()) {
            throw com.xxt.sign.net.SignReadError("无法读取$what，请换用清晰的常规图片")
        }
        return bytes
    }

    private fun locSummary(): String = when {
        Settings.useCurrentLocation -> when (Settings.systemCoordSource) {
            Settings.COORD_WGS84 -> "使用当前位置（实时转 BD-09）"
            Settings.COORD_GCJ02 -> "使用当前位置（GCJ-02 转 BD-09）"
            else -> "使用当前位置（BD-09 原样）"
        }
        Settings.latitude.isNotBlank() && Settings.longitude.isNotBlank() -> {
            val fav = Settings.matchedFavoriteName()
            if (fav != null) "$fav（${Settings.latitude}, ${Settings.longitude}）"
            else "固定坐标 · ${Settings.latitude}, ${Settings.longitude}（BD-09）"
        }
        else -> "未设置"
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
        refreshImPushUi()
        refreshPushCard()
        b.btnPickAccounts.text = if (Settings.signAccountIds.isEmpty()) "选择账号" else "账号 ${picked.size}"
        b.btnPickCourses.text = if (Settings.courseFilter.isEmpty()) "全部课堂" else "课堂 ${Settings.courseFilter.size}"
    }

    // ------------------------------------------------------ 推送通道（环信 IM）

    /**
     * 「接收通知」开关。
     *
     * 通道只接**刷课页选中的那个账号**（[Settings.studyAccountId]）：
     * 一条环信长连接只能登一个 IM 账号，一个 IM 账号也只能收到自己课堂的推送。
     */
    private fun onToggleImPush(enabled: Boolean) {
        if (enabled) {
            val account = ImPushManager.studyAccount()
            if (account == null) {
                setImSwitchChecked(false)
                toast(
                    if (Settings.studyAccountId.isBlank()) {
                        "先在「刷课」页选一个账号，推送通道要用它登录环信"
                    } else {
                        "刷课账号已被删除，请重新选择"
                    }
                )
                return
            }
            if (!account.hasSession) {
                setImSwitchChecked(false)
                toast("刷课账号还没有登录态，先去「账号」页登录")
                return
            }
            Settings.imPushEnabled = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    requireContext(), Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            SignPushService.start(requireContext())
            showStatus("正在连接推送通道（${account.display}）…")
        } else {
            Settings.imPushEnabled = false
            SignPushService.stop(requireContext())
            ImPushManager.clearPending()
            showStatus("已关闭推送通道")
        }
        refreshImPushUi()
        refreshPushCard()
    }

    private fun setImSwitchChecked(checked: Boolean) {
        val binding = _b ?: return
        updatingImSwitch = true
        binding.swImPush.isChecked = checked
        updatingImSwitch = false
    }

    private fun refreshImPushUi() {
        val binding = _b ?: return
        val st = ImPushManager.status.value
        val enabled = Settings.imPushEnabled
        if (binding.swImPush.isChecked != enabled) setImSwitchChecked(enabled)
        val account = ImPushManager.studyAccount()
        binding.tvImPushState.text = when {
            !enabled -> "推送通道：未开启（用刷课账号收通知）"
            st.state != ImPushManager.State.STOPPED -> "推送通道：${st.detail}"
            account == null -> "推送通道：没有可用的刷课账号"
            else -> "推送通道：等待连接（${account.display}）"
        }
    }

    /** 推送卡片：只读 [ImPushManager.peekPending]，用户处理掉就自然消失 */
    private fun refreshPushCard() {
        val binding = _b ?: return
        expirePushJob?.cancel()
        val ev = ImPushManager.peekPending(notificationAid)
        visiblePushAid = ev?.detected?.aid
        if (ev == null) {
            binding.cardPush.visibility = View.GONE
            return
        }
        val d = ev.detected
        expirePushJob = viewLifecycleOwner.lifecycleScope.launch {
            delay((ev.receivedAt + ImPushManager.MAX_MSG_AGE_MS - System.currentTimeMillis()).coerceAtLeast(1))
            notificationAid = null
            refreshPushCard()
        }
        binding.cardPush.visibility = View.VISIBLE
        binding.tvPushTitle.text =
            (if (d.isSignOut) "新签退 · " else "新签到 · ") + d.courseName
        val time = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
            .format(java.util.Date(ev.receivedAt))
        binding.tvPushMeta.text = buildString {
            append(d.label)
            append(" · 来自 ").append(ev.sourceAccountName)
            append(" · ").append(time)
            if (ev.notice.subTitle.isNotBlank()) append(" · ").append(ev.notice.subTitle)
        }
        val names = d.accountNames
        val matched = d.matches(selectedAccounts()) && d.inScope(Settings.courseFilter)
        binding.btnPushSign.text = if (d.otherId < 0) "重新检测" else if (d.isSignOut) "立即签退" else "立即签到"
        binding.btnPushSign.isEnabled = matched
        binding.tvPushTargets.text = when {
            names.isEmpty() -> "还没有可签到的账号"
            !matched -> "账号或课堂已变化，请重新检测签到"
            names.size <= 3 -> "将对 ${names.joinToString("、")} 执行"
            else -> "将对 ${names.take(3).joinToString("、")} 等 ${names.size} 个账号执行"
        }
    }

    private fun signFromPushCard() {
        if (running) return toast("请等待当前操作完成")
        val aid = visiblePushAid ?: return
        val ev = ImPushManager.peekPending(aid)
        if (ev == null || !ev.detected.matches(selectedAccounts()) || !ev.detected.inScope(Settings.courseFilter)) {
            if (ev == null) notificationAid = null
            refreshPushCard()
            return showStatus("推送已过期或账号、课堂已变化，请重新检测签到")
        }
        if (ev.detected.otherId < 0) return doSignAll(aid)
        // 成功或明确忽略后再移除。取消输入、识别失败与待核实均保留原卡片。
        showStatus("推送触发：${ev.detected.title}")
        handlePicked(ev.detected)
    }

    private fun dismissPushCard() {
        consumePush(visiblePushAid ?: return)
        refreshPushCard()
        showStatus("已忽略这次推送")
    }

    private fun consumePush(aid: String) {
        ImPushManager.consumePending(aid)
        SignPushService.cancelAlert(requireContext(), aid)
        notificationAid = null
    }

    /** 从通知点进来时刷新一次卡片（MainActivity 在 onNewIntent 里调） */
    fun onPushIntentArrived(aid: String) {
        notificationOpenedAt = System.currentTimeMillis()
        notificationAid = aid
        refreshPushCard()
        if (visiblePushAid == null) {
            notificationAid = null
            showStatus("这条推送已过期或已处理，请重新检测签到")
        }
        refreshImPushUi()
    }

    private fun showStatus(text: String) {
        _b?.tvStatus?.text = text
    }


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
