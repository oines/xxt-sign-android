package com.xxt.sign.core

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * 取设备当前位置。
 *
 * 取法对齐地图 App（高德 / 百度 / 腾讯 SDK）：
 *  1. 先读各 provider 的 `getLastKnownLocation` —— 地图 App 一打开先显示的就是这份；
 *  2. 再 `requestLocationUpdates` 连续订阅，在时间窗口里挑最准的一份。
 *
 * **不要用 `LocationManager.getCurrentLocation()`**（API 30 新增的一次性接口）：
 * 它是新的 Binder 方法，很多「系统级 / 框架级定位模拟」（LSPosed 虚拟定位、KernelSU 模块）
 * 只拦老路径 `requestLocationUpdates` / `getLastKnownLocation`。走 getCurrentLocation
 * 会绕过模拟、拿到真实位置 —— 表现正是「别的 App 都显示模拟位置，只有这个 App 坐标不对」。
 *
 * 其它踩过的坑：
 *  - **优先用 `fused` provider**：比单独请求 GPS 快得多也准得多；只查 GPS 在室内基本拿不到。
 *  - **要"最准的"，不是"最先到的"**：WiFi/基站定位来得快但粗（几百米），先到就返回会拿到最粗的。
 *  - 多个 provider 并发订阅，不要只请求第一个。
 *  - 缓存不要卡「几分钟内」这种过严的条件，明明有可用定位也会被丢掉。
 */
object LocationHelper {

    /** `LocationManager.FUSED_PROVIDER` 是 API 31 才有的常量，低版本用字符串 */
    private const val FUSED = "fused"

    private val PROVIDERS = listOf(
        FUSED,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.GPS_PROVIDER,
        LocationManager.PASSIVE_PROVIDER
    )

    /** 精度好到这个程度就不必再等了（米） */
    private const val GOOD_ACCURACY_M = 30f

    /** 精度差到这个程度就当它是粗略定位，要提醒用户（米） */
    const val COARSE_ACCURACY_M = 200f

    data class Fix(
        val location: Location,
        val provider: String,
        val fromCache: Boolean,
        /**
         * 这个坐标是不是**已经是 GCJ-02（火星坐标）**。
         *
         * 国产 ROM 的 `fused` / `network` provider 有的会替应用做一次纠偏；
         * 真 `gps` provider 给的是 WGS-84。判错了就会双重偏移：
         * 一次约 531 米、**两次约 1063 米** —— 真机报过「实际差 100 米，
         * 学习通却提示超出 1015 米」，就是这里多转了一次。
         *
         * 由 [detectLooksGcj] 用「GPS 与其它 provider 的间距」反推。
         */
        val looksGcj: Boolean = false
    ) {
        val accuracy: Int get() = location.accuracy.toInt()

        /** 是否属于粗略定位（WiFi/基站） */
        val coarse: Boolean get() = location.accuracy > COARSE_ACCURACY_M

        /** 距现在已经多久。用 elapsedRealtimeNanos 算，不受墙钟校时影响 */
        val ageMs: Long
            get() = runCatching {
                (android.os.SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L
            }.getOrDefault(System.currentTimeMillis() - location.time)

        val ageText: String
            get() {
                val s = ageMs / 1000L
                val m = ageMs / 60_000L
                return when {
                    s < 60 -> "刚刚"
                    m < 60 -> "$m 分钟前"
                    else -> "${m / 60} 小时前"
                }
            }

        val stale: Boolean get() = ageMs > 5 * 60_000L
    }

    /** 新鲜到可以拿来就用 */
    private const val FRESH_MS = 2 * 60_000L

    /** 够新到值得直接秒回（免得用户干等实时定位） */
    private const val GOOD_ENOUGH_MS = 30 * 60_000L

    /**
     * 「直接采信缓存」的窗口 —— **只有 2 分钟**。
     *
     * 真机发现 `fused` 的缓存在关闭模拟定位后仍返回旧的模拟坐标和旧精度，
     * 窗口过大会把过期位置当当前位置提交。2 分钟对「人还在教室」足够。
     */
    private const val CACHE_FAST_MS = 2 * 60_000L

    /**
     * 缓存最多接受到多久（最后兜底用）。
     *
     * 只在「实时完全拿不到」时才走到这里，并且会明确打日志说明用的是多久以前的。
     */
    private const val CACHE_MAX_AGE_MS = 24 * 60 * 60_000L

    fun manager(ctx: Context): LocationManager? =
        ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun enabledProviders(lm: LocationManager): List<String> =
        PROVIDERS.filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }

    /** 系统「位置信息」总开关是否打开；判不出来时返回 null（不要拿它当门禁） */
    fun isLocationEnabled(ctx: Context): Boolean? {
        val lm = manager(ctx) ?: return null
        return runCatching {
            androidx.core.location.LocationManagerCompat.isLocationEnabled(lm)
        }.getOrNull()
    }

    /** 统一用 6 位小数、固定 `.` 小数点，不受系统 Locale 影响 */
    fun formatCoord(value: Double): String = String.format(Locale.US, "%.6f", value)

    /** 过滤非数字、越界以及 (-1,-1) / (0,0) 占位坐标 */
    fun isValidCoord(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return false
        if (lat == -1.0 && lon == -1.0) return false
        if (lat == 0.0 && lon == 0.0) return false
        return true
    }

    /**
     * 诊断：把「为什么拿不到 provider」一次说清。
     *
     * 真机踩过：日志只有一行 `[定位] 可用 provider:` 后面空白，完全看不出是
     * 权限没给、系统定位总开关关着、还是前台服务类型被限。
     */
    fun diagnose(ctx: Context): String {
        val sb = StringBuilder()
        val fine = runCatching {
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val coarse = runCatching {
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        sb.append("FINE=").append(fine).append(" COARSE=").append(coarse)

        val lm = manager(ctx)
        if (lm == null) {
            sb.append(" | LocationManager=null")
            return sb.toString()
        }
        // 系统定位总开关（Android 9+）
        val master = runCatching { lm.isLocationEnabled }.getOrNull()
        sb.append(" | 系统定位开关=").append(master ?: "?")

        sb.append(" | 各 provider: ")
        sb.append(
            PROVIDERS.joinToString(", ") { p ->
                val st = runCatching { lm.isProviderEnabled(p) }
                val v = st.getOrNull()
                val err = st.exceptionOrNull()?.javaClass?.simpleName
                "$p=${when {
                    err != null -> "异常($err)"
                    v == true -> "开"
                    else -> "关"
                }}"
            }
        )
        return sb.toString()
    }

    /**
     * 定位自检：逐个 provider **强制请求一次**，把结果原样返回给 UI。
     *
     * 用于排查「模拟定位到底有没有进系统」「为什么 provider 列表是空的」。
     * 与 [current] 的区别：
     *  - 不做任何优先级筛选、不提前返回，**所有 provider 都试一遍**
     *  - 把 `isProviderEnabled` 的原始返回值（含异常）都记下来
     *  - 同时读 `getLastKnownLocation`（模拟定位通常只写这一份）
     *
     * @return 多行文本，直接显示在弹窗里
     */
    @SuppressLint("MissingPermission")
    suspend fun selfTest(ctx: Context, timeoutMs: Long = 6_000L): String = coroutineScope {
        val sb = StringBuilder()
        sb.append(diagnose(ctx)).append('\n')
        val lm = manager(ctx) ?: run {
            sb.append("LocationManager = null（系统服务取不到）")
            return@coroutineScope sb.toString()
        }

        // 逐个 provider 读「上次位置」——模拟定位 hook 系统服务时，这里最先能看到
        for (p in providersToTry(lm)) {
            val enabledRaw = runCatching { lm.isProviderEnabled(p) }
            val last = runCatching { lm.getLastKnownLocation(p) }
            val lastTxt = last.getOrNull()?.let {
                String.format(
                    Locale.US, "%.6f,%.6f 精度%d  %s%s",
                    it.latitude, it.longitude, it.accuracy.toInt(),
                    ageTextOf(it), if (isMock(it)) " ·模拟" else ""
                )
            } ?: (last.exceptionOrNull()?.let { "读取异常(${it.javaClass.simpleName})" } ?: "null")

            sb.append("\n[$p] ")
                .append("isProviderEnabled=")
                .append(
                    when {
                        enabledRaw.isSuccess -> enabledRaw.getOrNull().toString()
                        else -> "异常(${enabledRaw.exceptionOrNull()?.javaClass?.simpleName})"
                    }
                )
                .append("  上次位置=").append(lastTxt)
        }

        // 再实时订阅一次，看有没有 provider 真能推数据进来
        val got = LinkedHashMap<String, Location>()
        val listeners = LinkedHashMap<String, LocationListener>()
        val looper = Looper.getMainLooper()
        for (p in providersToTry(lm)) {
            val l = object : LocationListener {
                override fun onLocationChanged(location: Location) { got[p] = location }
                @Deprecated("deprecated in API 29")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            val ok = runCatching { lm.requestLocationUpdates(p, 0L, 0f, l, looper) }.isSuccess
            if (ok) listeners[p] = l
            sb.append("\n订阅 $p：").append(if (ok) "成功" else "失败")
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && got.isEmpty()) {
            delay(200)
        }
        listeners.forEach { (_, l) -> runCatching { lm.removeUpdates(l) } }

        sb.append("\n\n实时结果：")
        if (got.isEmpty()) {
            sb.append("${timeoutMs / 1000} 秒内没有任何 provider 推送位置")
        } else {
            for ((p, l) in got) {
                sb.append("\n  $p → ").append(
                    String.format(
                        Locale.US, "%.6f,%.6f 精度%d%s",
                        l.latitude, l.longitude, l.accuracy.toInt(),
                        if (isMock(l)) " ·模拟" else ""
                    )
                )
            }
        }
        sb.toString()
    }

    /**
     * 取可用的 provider。
     *
     * ## 为什么不只看 `isProviderEnabled`
     *
     * 真机（小米 Android 14）实测：`dumpsys location` 里 gps / network / fused 三个
     * provider 都是 `enabled=true allowed=true`，但 `service: ProviderRequest[OFF]`
     * —— 因为还没人请求定位，系统按需才拉起。这种状态下 `isProviderEnabled()`
     * 有时会返回 false（或抛异常），于是 App 里「可用 provider」变成空，
     * 直接放弃取定位。
     *
     * **正确做法：不要靠状态查询当门禁，直接去订阅。** `requestLocationUpdates`
     * 成功就说明这个 provider 能用；失败再跳过。
     *
     * 返回顺序上 GPS 优先（最准），其余兜底。
     */
    private fun providersToTry(lm: LocationManager): List<String> = buildList {
        // API 31+ 的 fused 最省电也最快，放第一个试
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(FUSED)
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
        add(LocationManager.PASSIVE_PROVIDER)
    }.distinct()

    /**
     * 最佳缓存定位：在 24 小时内的缓存里**取精度最好的那个**。
     * （不是取最新的：同一时刻的 fused 和 gps 其实是同一次定位，
     *   取精度好的那个更有意义。）
     */
    @SuppressLint("MissingPermission")
    fun bestCached(lm: LocationManager, maxAgeMs: Long = CACHE_MAX_AGE_MS): Fix? =
        PROVIDERS
            .mapNotNull { p ->
                runCatching { lm.getLastKnownLocation(p) }.getOrNull()?.let { p to it }
            }
            .filter { (_, l) -> isValidCoord(l.latitude, l.longitude) }
            .map { (p, l) -> Fix(l, p, true) }
            .filter { it.ageMs in 0..maxAgeMs }
            // **最新优先，同年龄才比精度**。
            // 原实现是 `minByOrNull { accuracy }`：关闭模拟定位后 fused 会一直返回
            // 旧的模拟坐标、且精度很好看（30m），按精度排就会挑到那条过期数据。
            .sortedWith(compareBy({ it.ageMs }, { it.accuracy }))
            .firstOrNull()

    /**
     * 取一次当前位置，供位置签到弹窗「获取当前坐标并填入」使用。
     *
     * 并发订阅所有可用 provider，按精度择优；过滤 `(-1,-1)` / `(0,0)` 占位坐标。
     *
     * [useCache] = false 时**不秒回**、也不回退到「很旧的」系统缓存；
     * 但 2 分钟内刚到过的那份仍会当候选（地图 App 也是这么用的，模拟定位往往就走这条）。
     */
    @SuppressLint("MissingPermission")
    suspend fun current(
        ctx: Context,
        timeoutMs: Long = 12_000L,
        acceptCachedImmediately: Boolean = true,
        useCache: Boolean = true
    ): Fix? = coroutineScope {
        val lm = manager(ctx) ?: return@coroutineScope null

        LogStore.add("[定位] 诊断：${diagnose(ctx)}", true)
        // 不靠 isProviderEnabled 当门禁（它会在 provider 尚未启动时误报 false），
        // 直接拿候选列表去尝试；订阅失败会自动跳过。
        val enabled = providersToTry(lm)
        LogStore.add("[定位] 将尝试 provider: ${enabled.joinToString()}", true)
        if (enabled.isEmpty()) return@coroutineScope null

        // 1) 各 provider 的「上次位置」：地图 App 打开时先秒回这份，这里只做候选 + 日志
        val lastKnown = enabled.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
                ?.takeIf { isValidCoord(it.latitude, it.longitude) }
                ?.let { Fix(it, p, true) }
        }
        lastKnown.forEach {
            LogStore.add(
                "[定位] 上次位置 ${it.provider}：${describe(it.location)} ${it.ageText}${mockText(it.location)}",
                true
            )
        }

        val cached = if (useCache) bestCached(lm) else null
        LogStore.add(
            "[定位] 缓存：" + (
                cached?.let {
                    "${it.provider} ${describe(it.location)} ${it.ageText}${mockText(it.location)}"
                } ?: "无"
                ),
            true
        )
        // 快速通道：有足够新的「上次位置」就直接用，不再等实时订阅。
        //
        // ## 窗口为什么是 120 秒（而不是原来的 30 分钟）
        //
        // 真机发现：`fused` 的缓存在**关闭位置模拟之后仍持续返回旧的模拟坐标和旧精度**。
        // 原来这里接受 30 分钟内的缓存，等于可能把「上一次模拟出来的点」当成当前位置提交 ——
        // 人明明在别处，签到的却是旧位置。
        //
        // 120 秒对「人还站在教室里」完全够用，又能及时丢掉过期/残留值。
        if (useCache && acceptCachedImmediately && cached != null &&
            cached.ageMs < CACHE_FAST_MS && !cached.coarse
        ) {
            LogStore.add(
                "[定位] 采用缓存（${cached.ageMs / 1000} 秒前${if (isMock(cached.location)) " ·模拟" else ""}）",
                true
            )
            return@coroutineScope cached
        }

        val ch = Channel<Fix>(Channel.UNLIMITED)
        val fixes = ArrayList<Fix>()
        val listeners = LinkedHashMap<String, LocationListener>()
        val looper = Looper.getMainLooper()
        val startedAt = System.currentTimeMillis()

        fun start(pool: List<String>) {
            pool.forEach { p ->
                if (listeners.containsKey(p)) return@forEach
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (!isValidCoord(location.latitude, location.longitude)) {
                            LogStore.add(
                                "[定位] 忽略 $p 占位/非法坐标：${describe(location)}",
                                false
                            )
                            return
                        }
                        val base = Fix(location, p, false)
                        val f = if (base.ageMs > FRESH_MS) base.copy(fromCache = true) else base
                        LogStore.add(
                            "[定位] 收到 ${f.provider}：${describe(location)} ${f.ageText}${mockText(location)}",
                            true
                        )
                        ch.trySend(f)
                    }

                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

                    override fun onProviderEnabled(provider: String) {}

                    override fun onProviderDisabled(provider: String) {}
                }
                val ok = runCatching {
                    lm.requestLocationUpdates(p, 0L, 0f, listener, looper)
                }.isSuccess
                if (ok) listeners[p] = listener
                LogStore.add("[定位] 订阅 $p：${if (ok) "成功" else "失败"}", ok)
            }
        }

        fun stop() {
            listeners.forEach { (_, l) -> runCatching { lm.removeUpdates(l) } }
            listeners.clear()
        }

        suspend fun awaitFix(deadline: Long) {
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0L) return
                val f = withTimeoutOrNull(remain) { ch.receive() } ?: return
                fixes.add(f)
                if (f.accuracy <= GOOD_ACCURACY_M) return
            }
        }

        // 是否已有一份「够用」的上次位置：有的话就不必等满整个 timeout
        // useCache=false 时只把 FRESH_MS 内的新鲜缓存算作可用兜底，避免旧缓存把实时等待截断成 4 秒后又被过滤掉
        val usableFallback = (fixes + lastKnown).firstOrNull {
            it.ageMs in 0..CACHE_MAX_AGE_MS && !it.coarse && (useCache || it.ageMs < FRESH_MS)
        }

        try {
            // **所有 provider 并发订阅**，不再给 GPS 单独一个等待阶段。
            //
            // 原来先只订阅 gps、等 `timeout*3/5`（12 秒下就是 7.2 秒）才去试其它 provider。
            // 但室内 GPS 根本收不到卫星（真机日志：`[gps] 上次位置=null`），
            // 这 7.2 秒纯属白等 —— 对 10 秒一换的二维码是致命的。
            //
            // 现在大家一起订阅，谁能出值就用谁，按精度择优。
            start(enabled)
            val waitMs = if (usableFallback != null) minOf(timeoutMs, 4_000L) else timeoutMs
            awaitFix(startedAt + waitMs)
        } finally {
            stop()
        }

        // 逐 provider 记录这一轮到底谁出值了，日志里能直接看出 gps 有没有戏
        for (p in enabled) {
            val best = fixes.filter { it.provider == p && !it.fromCache }.minByOrNull { it.accuracy }
            LogStore.add(
                "[定位] $p 实时：" + (best?.let { "${describe(it.location)}" } ?: "无"),
                best != null
            )
        }

        // 优先这次实时收到的；没有实时结果才退回「上次位置」（够新，或调用方允许缓存）
        val realtime = fixes.filter { !it.fromCache }
        val gpsRealtime = realtime.filter { it.provider == LocationManager.GPS_PROVIDER }
            .minByOrNull { it.accuracy }
        var result = if (gpsRealtime != null && !gpsRealtime.coarse) {
            // GPS 不粗就认 GPS
            gpsRealtime
        } else {
            realtime.minByOrNull { it.accuracy }
        }
        if (result == null) {
            // 兜底：实时完全拿不到时才用缓存。
            // **排序改成「最新优先」**，而不是原来的「精度最好优先」——
            // 真机发现关闭模拟定位后 fused 仍返回旧的模拟坐标且精度很漂亮（30m），
            // 按精度排会把那条过期数据挑出来。
            val fallback = (fixes + lastKnown)
                .filter { it.ageMs in 0..CACHE_MAX_AGE_MS && (useCache || it.ageMs < FRESH_MS) }
                .sortedWith(compareBy({ it.ageMs }, { it.accuracy }))
                .firstOrNull()
            if (fallback != null) {
                LogStore.add(
                    "[定位] ⚠ 没有实时结果，退回 ${fallback.ageText} 的位置：" +
                        "${fallback.provider} ${describe(fallback.location)}" +
                        mockText(fallback.location) +
                        "（可能已过期，若要确保准确请到窗边重试）",
                    false
                )
            }
            result = fallback
        }

        // 反推坐标系（只能算一次，放这里统一做）
        result = result?.let { r ->
            val gcj = detectLooksGcj(fixes + lastKnown, r)
            if (gcj != null && gcj != r.looksGcj) r.copy(looksGcj = gcj) else r
        }

        LogStore.add(
            "[定位] 最终（耗时 ${System.currentTimeMillis() - startedAt}ms）：" + (
                result?.let {
                    "${it.provider} ${describe(it.location)} ${it.ageText}" +
                        (if (it.fromCache) "（上次位置）" else "") +
                        (if (it.coarse) "（粗略定位！）" else "") +
                        (if (it.looksGcj) "（疑似已是地图坐标）" else "")
                } ?: "无可用定位"
                ),
            result != null
        )
        result
    }

    /**
     * 已换算为学习通官方坐标系 **BD-09（`bd09ll`）** 的定位结果。
     * 同时保留系统原始坐标，供弹窗内切换模拟定位来源时无损重算。
     */
    data class Bd09Fix(
        val lat: Double,
        val lon: Double,
        val rawLat: Double,
        val rawLon: Double,
        val accuracy: Int,
        val provider: String,
        val ageText: String,
        val fromCache: Boolean,
        val isMock: Boolean,
        val source: String,
        val note: String
    ) {
        val latText: String get() = formatCoord(lat)
        val lonText: String get() = formatCoord(lon)
        val coarse: Boolean get() = accuracy > COARSE_ACCURACY_M
    }

    /** 把一份 [Fix] 按 [source] 转为 [Bd09Fix]（纯转换逻辑，便于单测） */
    fun toBd09Fix(fix: Fix, source: String = Settings.systemCoordSource): Bd09Fix? {
        val rawLat = fix.location.latitude
        val rawLon = fix.location.longitude
        if (!isValidCoord(rawLat, rawLon)) return null
        val out = GeoCoord.toBd09Target(rawLat, rawLon, source)
        val note = when (source) {
            Settings.COORD_WGS84 -> "WGS-84 → BD-09"
            Settings.COORD_GCJ02 -> "GCJ-02 → BD-09"
            Settings.COORD_BD09 -> "BD-09 原样"
            else -> "原样不转换"
        }
        return Bd09Fix(
            lat = out.lat,
            lon = out.lon,
            rawLat = rawLat,
            rawLon = rawLon,
            accuracy = fix.accuracy,
            provider = fix.provider,
            ageText = fix.ageText,
            fromCache = fix.fromCache,
            isMock = isMock(fix.location),
            source = source,
            note = note
        )
    }

    /** 取一次实时当前位置并转为 BD-09（用于「使用当前位置」模式） */
    suspend fun currentBd09(
        ctx: Context,
        source: String = Settings.systemCoordSource,
        timeoutMs: Long = 15_000L
    ): Bd09Fix? {
        val fix = current(
            ctx,
            timeoutMs = timeoutMs,
            acceptCachedImmediately = false,
            useCache = false
        ) ?: return null
        val converted = toBd09Fix(fix, source) ?: run {
            LogStore.add("[定位] 取到的坐标无效，已丢弃", false)
            return null
        }
        LogStore.add(
            "[定位] 实时当前位置：${converted.provider} ${formatCoord(converted.rawLat)},${formatCoord(converted.rawLon)} " +
                "精度${converted.accuracy}m ${converted.ageText} → BD-09 ${converted.latText},${converted.lonText}（${converted.note}）",
            true
        )
        return converted
    }

    private val bd09CacheLock = Mutex()

    @Volatile
    private var bd09Cached: Pair<Long, Bd09Fix>? = null

    @Volatile
    private var bd09CachedSource: String = ""

    /** 修改系统定位来源设置后立即清掉 90 秒单飞缓存 */
    fun invalidateBd09Cache() {
        bd09Cached = null
        bd09CachedSource = ""
    }

    /**
     * 带 90 秒并发单飞复用的 [currentBd09]（多账号并发签同一个位置活动时只定位一次）。
     */
    suspend fun currentBd09Shared(
        ctx: Context,
        maxAgeMs: Long = 90_000L,
        timeoutMs: Long = 15_000L
    ): Bd09Fix? {
        val declared = Settings.systemCoordSource
        bd09Cached?.let { (at, fix) ->
            if (bd09CachedSource == declared && System.currentTimeMillis() - at <= maxAgeMs) return fix
        }
        return bd09CacheLock.withLock {
            bd09Cached?.let { (at, fix) ->
                if (bd09CachedSource == declared && System.currentTimeMillis() - at <= maxAgeMs) {
                    return@withLock fix
                }
            }
            val fix = currentBd09(ctx, declared, timeoutMs) ?: return@withLock null
            bd09Cached = System.currentTimeMillis() to fix
            bd09CachedSource = declared
            fix
        }
    }

    /**
     * 反推「这个坐标看起来是不是 GCJ-02」，**仅用于日志提示，不参与任何换算决策**。
     * 换算已经完全交给用户在设置里选的坐标系（[Settings.coordSource]），默认不转。
     * 这里提供这条日志，是为了让排查时能一眼看出「本机 fused 和 gps 是不是同一套坐标系」。
     *
     * 依据：真 GPS 给 WGS-84；若同一物理位置的 `fused`/`network` 与它相差约 531 米，
     * 说明那个 provider 给的已经是 GCJ-02。
     */
    private fun detectLooksGcj(all: List<Fix>, chosen: Fix): Boolean? {
        if (isMock(chosen.location)) return false
        if (chosen.provider == LocationManager.GPS_PROVIDER) return false
        val gps = all.firstOrNull {
            it.provider == LocationManager.GPS_PROVIDER && !isMock(it.location) && !it.coarse
        } ?: return null
        // 只比较近乎同时采到的样本；设备移动或缓存年代差距较大时，不猜坐标系。
        if (kotlin.math.abs(gps.ageMs - chosen.ageMs) > 30_000L) return null
        val d = GeoCoord.distanceMeters(
            gps.location.latitude, gps.location.longitude,
            chosen.location.latitude, chosen.location.longitude
        )
        LogStore.add(
            String.format(
                Locale.US,
                "[定位] 参考：%s 与 gps 相距 %.0f 米 → %s",
                chosen.provider, d,
                when {
                    d in 300.0..800.0 -> "该 provider 给的应已是 GCJ-02（差一次偏移量）"
                    d < 150.0 -> "两者同坐标系（应为 WGS-84）"
                    else -> "间距异常，判不出坐标系"
                }
            ),
            true
        )
        return when {
            d in 300.0..800.0 -> true
            d < 150.0 -> false
            else -> null
        }
    }

    private fun describe(l: Location): String =
        String.format(Locale.US, "%.6f,%.6f 精度%dm", l.latitude, l.longitude, l.accuracy.toInt())

    /** 粗略定位（WiFi/基站，精度 > 200 米）不算好结果，签到容易超范围 */
    private fun isCoarse(l: Location): Boolean = l.accuracy > COARSE_ACCURACY_M

    /** 给自检文本用的简短时间描述 */
    private fun ageTextOf(l: Location): String {
        val ms = runCatching {
            (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000L
        }.getOrDefault(0L)
        val s = ms / 1000
        val m = ms / 60_000
        return when {
            s < 60 -> "刚刚"
            m < 60 -> "${m}分钟前"
            else -> "${m / 60}小时前"
        }
    }

    @Suppress("DEPRECATION")
    private fun isMock(l: Location): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) l.isMock else l.isFromMockProvider
    }.getOrDefault(false)

    private fun mockText(l: Location): String = if (isMock(l)) " ·模拟位置" else ""
}
