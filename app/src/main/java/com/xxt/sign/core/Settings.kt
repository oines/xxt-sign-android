package com.xxt.sign.core

import android.content.Context
import android.content.SharedPreferences

/** 全局可调参数：位置坐标和课堂范围 */
object Settings {
    const val QUIZ_NONE = "off"
    const val QUIZ_AUTO = "auto"
    const val QUIZ_TIKU_ADAPTER = "tikuadapter"
    const val QUIZ_YANXI = "yanxi"
    const val QUIZ_LEMON = "lemon"

    /**
     * 原样提交，不做任何换算。
     *
     * 学习通平台比对的是 **BD-09（百度 `bd09ll`）**，见 [COORD_BD09]；
     * 选「原样」等价于「我填的这串数字已经是平台要的那套坐标」。
     */
    const val COORD_NONE = "none"

    /** 输入坐标是 WGS-84（GPS 原始 / Android 原生定位）→ 换算成 BD-09 再提交 */
    const val COORD_WGS84 = "wgs84"

    /**
     * 输入坐标是 GCJ-02（高德/腾讯/地图上看到的值）→ 换算成 BD-09 再提交。
     *
     * GCJ-02 与 BD-09 在这个纬度相差约 **0.9 公里**：官方 App 用百度定位 `bd09ll`、
     * 原生桥把 BD-09 原样交给签到 H5，所以平台按 BD-09 比对。
     */
    const val COORD_GCJ02 = "gcj02"

    /** 输入坐标是 BD-09（百度，学习通平台用的就是这套）→ 原样提交 */
    const val COORD_BD09 = "bd09"

    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        sp = c.getSharedPreferences("xxt_prefs", Context.MODE_PRIVATE)
        // Clear preferences for sign features removed from the UI and request flow.
        sp.edit().remove("address").remove("photo").remove("auto").remove("interval")
            .remove("lastGoodLat").remove("lastGoodLon").apply()
    }

    var latitude: String
        get() = sp.getString("lat", "") ?: ""
        set(v) = sp.edit().putString("lat", v).apply()

    var longitude: String
        get() = sp.getString("lon", "") ?: ""
        set(v) = sp.edit().putString("lon", v).apply()


    data class FavoriteLocation(
        val name: String,
        val latitude: String,
        val longitude: String,
        val coordSource: String = COORD_BD09
    )

    var favoriteLocations: List<FavoriteLocation>
        get() = runCatching {
            val array = org.json.JSONArray(sp.getString("favoriteLocations", "[]"))
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val name = item.optString("name").trim()
                val lat = item.optString("lat").trim()
                val lon = item.optString("lon").trim()
                if (name.isBlank() || lat.isBlank() || lon.isBlank()) null
                else FavoriteLocation(name, lat, lon, item.optString("coordSource", COORD_BD09))
            }
        }.getOrDefault(emptyList())
        set(value) {
            val array = org.json.JSONArray()
            value.forEach { favorite ->
                array.put(org.json.JSONObject().apply {
                    put("name", favorite.name)
                    put("lat", favorite.latitude)
                    put("lon", favorite.longitude)
                    put("coordSource", favorite.coordSource)
                })
            }
            sp.edit().putString("favoriteLocations", array.toString()).apply()
        }

    /** 若当前保存的固定坐标匹配某个收藏地点，返回其名称供签到页卡片展示 */
    fun matchedFavoriteName(lat: String = latitude, lon: String = longitude): String? {
        val cleanLat = lat.trim()
        val cleanLon = lon.trim()
        if (cleanLat.isBlank() || cleanLon.isBlank()) return null
        return favoriteLocations.firstOrNull {
            it.latitude.trim() == cleanLat && it.longitude.trim() == cleanLon
        }?.name
    }

    // ------------------------------------------------------------ 人脸签到

    /**
     * 只在收到本次签到成功的结果后保存。再次要求人脸或移除账号时清除。
     */
    fun faceObjectId(accountId: String): String? =
        sp.getString("face_" + accountId, null)?.takeIf { it.isNotBlank() }

    fun setFaceObjectId(accountId: String, objectId: String) {
        sp.edit().putString("face_" + accountId, objectId).apply()
    }

    fun clearFaceObjectId(accountId: String) {
        sp.edit().remove("face_" + accountId).apply()
    }

    /**
     * 「立即签到」要处理的账号（多选）。
     *
     * 空集合 = 全部账号（保持老行为，避免升级后一按就什么都不签）。
     * 非空 = 只对这几个账号拉取签到任务。
     */
    var signAccountIds: Set<String>
        get() = runCatching {
            val arr = org.json.JSONArray(sp.getString("signAccountIds", "[]"))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit().putString("signAccountIds", org.json.JSONArray(v.toList()).toString()).apply()

    /**
     * 作业页「按课程过滤」选中的课程（多选，`courseId:clazzId`）。
     *
     * **持久化**：下次进来还是这几个课程，不用每次重选。
     * 空集合 = 全部课程（第一次用、或用户主动清空）。
     *
     * 同时决定刷新范围 —— 只刷新这些课程，不再把 14 门课全扫一遍（这就是慢的根源）。
     */
    var homeworkCourseFilter: Set<String>
        get() = runCatching {
            val key = "homeworkCourseFilter:$studyAccountId"
            if (!sp.contains(key) && sp.contains("homeworkCourseFilter") && studyAccountId.isNotBlank()) {
                sp.edit().putString(key, sp.getString("homeworkCourseFilter", "[]"))
                    .remove("homeworkCourseFilter").apply()
            }
            val arr = org.json.JSONArray(sp.getString(key, "[]"))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit().putString("homeworkCourseFilter:$studyAccountId", org.json.JSONArray(v.toList()).toString()).apply()

    /** 已手动指定的签到码（留空表示用服务端活动里的签到码） */
    var manualSignCode: String
        get() = sp.getString("signCode", "") ?: ""
        set(v) = sp.edit().putString("signCode", v).apply()

    /**
     * 固定坐标模式统一按 **BD-09 原样提交**，保留该属性仅兼容历史读取与单测。
     */
    var coordSource: String
        get() = sp.getString("coordSource", COORD_BD09) ?: COORD_BD09
        set(v) = sp.edit().putString("coordSource", v).apply()

    /** 系统定位来源坐标系的可读说明（最终统一转成 BD-09 提交给学习通） */
    fun systemCoordLabel(v: String = systemCoordSource): String = when (v) {
        COORD_WGS84 -> "WGS-84（系统 GPS，自动转 BD-09）"
        COORD_GCJ02 -> "GCJ-02（高德/腾讯，自动转 BD-09）"
        COORD_BD09 -> "BD-09（百度坐标，原样使用）"
        else -> "原样（不做转换）"
    }

    /** 坐标系的可读名字，给设置页和日志用 */
    fun coordSourceLabel(v: String = coordSource): String = when (v) {
        COORD_WGS84 -> "WGS-84（GPS 原始，转 BD-09）"
        COORD_GCJ02 -> "GCJ-02（高德/腾讯，转 BD-09）"
        COORD_BD09 -> "BD-09（百度坐标，原样提交）"
        else -> "原样（BD-09 直接提交）"
    }

    /** Compact label for dialogs and headers. */
    fun coordSourceShortLabel(v: String = coordSource): String = when (v) {
        COORD_WGS84 -> "WGS-84"
        COORD_GCJ02 -> "GCJ-02"
        COORD_BD09 -> "BD-09"
        else -> "原样"
    }

    /**
     * 位置签到模式：
     * - `false`（默认）：固定坐标模式 —— 使用弹窗里保存的 BD-09 坐标原样提交（支持「获取当前坐标并填入」与收藏）；
     * - `true`：使用当前位置模式 —— 每次位置签到实时取系统定位并按 [systemCoordSource] 转成 BD-09 提交。
     */
    var useCurrentLocation: Boolean
        get() = sp.getBoolean("useCurrentLocation", false)
        set(v) = sp.edit().putBoolean("useCurrentLocation", v).apply()

    /**
     * 系统定位（实时定位与「获取当前坐标并填入」）返回的坐标系。
     * Android 原生定位默认为 [COORD_WGS84]，获取后自动转为学习通接受的 BD-09。
     */
    var systemCoordSource: String
        get() = sp.getString("systemCoordSource", COORD_WGS84) ?: COORD_WGS84
        set(v) = sp.edit().putString("systemCoordSource", v).apply()

    /**
     * 位置签到：是否用刷课账号的环信长连接接收「秒弹」推送。
     *
     * 账号取自 [studyAccountId]（刷课页选的那个），因为环信一条长连接只能登一个 IM 账号，
     * 而一个 IM 账号只能收到它自己所在课堂的推送。
     */
    var imPushEnabled: Boolean
        get() = sp.getBoolean("imPushEnabled", false)
        set(v) = sp.edit().putBoolean("imPushEnabled", v).apply()

    /**
     * 签到抓包落盘（默认关）。
     *
     * 只保存请求摘要。查询参数、原始响应、预签到网页不落盘。
     */
    var signTraceEnabled: Boolean
        get() = sp.getBoolean("signTraceEnabled", false)
        set(v) = sp.edit().putBoolean("signTraceEnabled", v).apply()

    /**
     * 一次性清理历史配置。
     *
     * 旧版本只有「坐标纠偏 开/关」这一个布尔开关，且默认开 —— 正是它造成了双重偏移。
     * 现在统一「换算到 GCJ-02 后原样提交」，所以升级时把 `coordSource` 复位成
     * [COORD_NONE]，把老用户的 `coordShift` 遗留值彻底丢掉。
     */
    fun migrateCoordShiftOnce() {
        if (sp.getBoolean("coordShiftMigrated", false)) return
        sp.edit()
            .putString("coordSource", COORD_NONE)
            .remove("coordShift")
            .putBoolean("coordShiftMigrated", true)
            .apply()
    }

    /**
     * 是否假定所有账号在相同的课堂里。
     * 开启后只需一个「探针账号」遍历课程：没活动就整批跳过，省掉 (N-1)×K 次请求。
     */
    var sameCourses: Boolean
        get() = sp.getBoolean("sameCourses", true)
        set(v) = sp.edit().putBoolean("sameCourses", v).apply()

    /**
     * 账号之间的随机延尺上限（秒）。
     * 多账号在同一秒内齐刷刷签到是典型机器人特征，最容易招来验证码。
     */
    var jitterSeconds: Int
        get() = sp.getInt("jitter", 6).coerceIn(0, 60)
        set(v) = sp.edit().putInt("jitter", v.coerceIn(0, 60)).apply()

    /** 以实际账号集合隔离课堂范围，包括「全部账号」时的新增与删除。 */
    private fun signCourseKey(): String {
        val selected = signAccountIds
        val key = AccountStore.accounts.value.map { it.id }.filter { selected.isEmpty() || it in selected }
            .sorted().joinToString(",")
        if (key.isNotEmpty() && sp.contains("courseFilter")) {
            val editor = sp.edit()
            for (name in listOf("courseFilter", "courseNames")) {
                if (!sp.contains("$name:$key")) editor.putString("$name:$key", sp.getString(name, null))
                editor.remove(name)
            }
            editor.apply()
        }
        return key
    }

    var courseFilter: Set<String>
        get() = runCatching {
            val arr = org.json.JSONArray(sp.getString("courseFilter:${signCourseKey()}", "[]") ?: "[]")
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit().putString("courseFilter:${signCourseKey()}", org.json.JSONArray(v.toList()).toString()).apply()

    var courseNames: Map<String, String>
        get() = runCatching {
            val o = org.json.JSONObject(sp.getString("courseNames:${signCourseKey()}", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.optString(it) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit().putString("courseNames:${signCourseKey()}", org.json.JSONObject(v as Map<*, *>).toString()).apply()

    // ---------------------------------------------------------------- 刷课

    /** 用哪个账号刷课（Account.id），空 = 未选择 */
    var studyAccountId: String
        get() = sp.getString("studyAccount", "") ?: ""
        set(v) = sp.edit().putString("studyAccount", v).apply()

    /** 并发刷课的章节数 */
    var studyConcurrency: Int
        get() = sp.getInt("studyConcurrency", 4).coerceIn(1, 8)
        set(v) = sp.edit().putInt("studyConcurrency", v.coerceIn(1, 8)).apply()

    /** 视频倍速，1.0–2.0 */
    var studySpeed: Float
        get() = sp.getFloat("studySpeed", 1.0f).coerceIn(1.0f, 2.0f)
        set(v) = sp.edit().putFloat("studySpeed", v.coerceIn(1.0f, 2.0f)).apply()

    // -------------------------------------------------------- 章节测验

    /** 通用整型存取（巡检游标之类的小状态） */
    fun rawInt(key: String, def: Int): Int = sp.getInt(key, def)
    fun putRawInt(key: String, v: Int) = sp.edit().putInt(key, v).apply()

    /** 文档任务点要不要自动完成（一次 GET 就完成，默认做） */
    var studyDocuments: Boolean
        get() = sp.getBoolean("studyDocuments", true)
        set(v) = sp.edit().putBoolean("studyDocuments", v).apply()


    /** 正在跑的课程（course.key） */
    var runningCourses: Set<String>
        get() = sp.getStringSet("runningCourses", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("runningCourses", v).apply()

    /** 弹题取题接口模板（真机抓包后填；占位符见 ConfiguredPopQuizBridge） */
    var popQuizFetchUrl: String
        get() = sp.getString("popQuizFetchUrl", "") ?: ""
        set(v) = sp.edit().putString("popQuizFetchUrl", v).apply()

    /** 弹题提交接口模板 */
    var popQuizSubmitUrl: String
        get() = sp.getString("popQuizSubmitUrl", "") ?: ""
        set(v) = sp.edit().putString("popQuizSubmitUrl", v).apply()

    /** 题库来源：auto（内置免费源）/ tikuadapter / yanxi / lemon / off */
    var quizProvider: String
        get() = sp.getString("quizProvider", QUIZ_AUTO) ?: QUIZ_AUTO
        set(v) = sp.edit().putString("quizProvider", v).apply()

    /** 题库端点。tikuAdapter 填根地址，言溪/柠檬填域名 */
    var quizEndpoint: String
        get() = sp.getString("quizEndpoint", "") ?: ""
        set(v) = sp.edit().putString("quizEndpoint", v).apply()

    /** 题库 token（言溪/柠檬需要；tikuAdapter 一般不用） */
    var quizToken: String
        get() = sp.getString("quizToken", "") ?: ""
        set(v) = sp.edit().putString("quizToken", v).apply()

    /**
     * 只暂存（pyFlag=1）。**默认关闭**：挂机要的是「自己交完」，所以默认正式提交。
     * 想先看效果的人可以手动打开。
     */
    var quizStoreOnly: Boolean
        get() = sp.getBoolean("quizStoreOnly", false)
        set(v) = sp.edit().putBoolean("quizStoreOnly", v).apply()

    /** 命中率阈值：低于它仍然交，但日志/通知会标「低置信，建议回看」 */
    var quizHitThreshold: Float
        get() = sp.getFloat("quizHitRate", 0.8f).coerceIn(0f, 1f)
        set(v) = sp.edit().putFloat("quizHitRate", v.coerceIn(0f, 1f)).apply()

    /** 后台课程体检间隔（分钟） */
    var courseSweepMinutes: Int
        get() = sp.getInt("quizPatrolMin", 10).coerceIn(1, 240)
        set(v) = sp.edit().putInt("quizPatrolMin", v.coerceIn(1, 240)).apply()

    /** 上次后台课程体检时间，与测验运行状态分开限速。 */
    var courseSweepLastAt: Long
        get() = sp.getLong("courseSweepLastAt", 0L)
        set(v) = sp.edit().putLong("courseSweepLastAt", v).apply()

    /** 单题停留时间下限（秒），拟人节奏 */
    var quizPerQuestionMin: Int
        get() = sp.getInt("quizPerQMin", 8).coerceIn(1, 120)
        set(v) = sp.edit().putInt("quizPerQMin", v.coerceIn(1, 120)).apply()

    /** 单题停留时间上限（秒） */
    var quizPerQuestionMax: Int
        get() = sp.getInt("quizPerQMax", 20).coerceIn(1, 300)
        set(v) = sp.edit().putInt("quizPerQMax", v.coerceIn(1, 300)).apply()

    /** 答完到提交的等待下限（秒） */
    var quizSubmitWaitMin: Int
        get() = sp.getInt("quizSubmitMin", 30).coerceIn(0, 600)
        set(v) = sp.edit().putInt("quizSubmitMin", v.coerceIn(0, 600)).apply()

    /** 答完到提交的等待上限（秒） */
    var quizSubmitWaitMax: Int
        get() = sp.getInt("quizSubmitMax", 60).coerceIn(0, 900)
        set(v) = sp.edit().putInt("quizSubmitMax", v.coerceIn(0, 900)).apply()

    /** 两份卷子之间的最小间隔（秒），默认 90；下限可调到 0（用户自己承担风控风险） */
    var quizGapSeconds: Int
        get() = sp.getInt("quizGap", 90).coerceIn(0, 1800)
        set(v) = sp.edit().putInt("quizGap", v.coerceIn(0, 1800)).apply()

    // ------------------------------------------------------------ 大模型

    /**
     * 大模型做题总开关。**这是「用大模型答题」的主开关**，填了 key 并且打开才会调模型。
     * （和 [quizLlmFallback] 不是一回事：那个只管「字体识别不出来时要不要兜底」，默认关。）
     */
    var quizLlmEnabled: Boolean
        get() = sp.getBoolean("quizLlmEnabled", false)
        set(v) = sp.edit().putBoolean("quizLlmEnabled", v).apply()

    /** OpenAI 兼容接口的 key（DeepSeek 默认） */
    var quizLlmKey: String
        get() = sp.getString("quizLlmKey", "") ?: ""
        set(v) = sp.edit().putString("quizLlmKey", v).apply()

    /** baseUrl，DeepSeek 是 https://api.deepseek.com */
    var quizLlmBaseUrl: String
        get() = sp.getString("quizLlmBaseUrl", "https://api.deepseek.com") ?: "https://api.deepseek.com"
        set(v) = sp.edit().putString("quizLlmBaseUrl", v).apply()

    /** 模型名，DeepSeek 是 deepseek-chat */
    var quizLlmModel: String
        get() = sp.getString("quizLlmModel", "deepseek-chat") ?: "deepseek-chat"
        set(v) = sp.edit().putString("quizLlmModel", v).apply()

    /**
     * DeepSeek 推理强度（reasoning_effort）：low / medium / high。
     * 越低越快越省，但复杂题更容易只出推理、正文为空；默认 low。
     */
    var quizLlmEffort: String
        get() = sp.getString("quizLlmEffort", "low")
            ?.lowercase()
            ?.takeIf { it in setOf("low", "medium", "high") }
            ?: "low"
        set(v) = sp.edit()
            .putString("quizLlmEffort", v.lowercase().takeIf { it in setOf("low", "medium", "high") } ?: "low")
            .apply()

    /**
     * 大模型答题前是否先用 DeepSeek Search 联网找资料。
     * 搜索到结果后把摘要交给模型总结，能明显提高时政/教材类题的命中率。
     */
    var quizWebSearch: Boolean
        get() = sp.getBoolean("quizWebSearch", true)
        set(v) = sp.edit().putBoolean("quizWebSearch", v).apply()

    /** 字体反解的最低相似度，低于它算「待复核」，不采信 */
    var quizFontThreshold: Float
        get() = sp.getFloat("quizFontThreshold", 0.86f).coerceIn(0.5f, 0.99f)
        set(v) = sp.edit().putFloat("quizFontThreshold", v.coerceIn(0.5f, 0.99f)).apply()

    /**
     * **字体识别不出时的 LLM 兜底**（独立开关，默认关）。
     *
     * 和 [quizLlmEnabled] 完全独立：
     *  - [quizLlmEnabled] = 用大模型做题（主开关，用户按需开）
     *  - [quizLlmFallback] = 字体解不出来时，额外把题丢给大模型猜一把
     *
     * 默认关，因为大模型会按自己的理解改写题干/选项，把原本正确的题带偏
     * （用户实际踩过：题干全对，却被 LLM「纠错」改错）。
     */
    var quizLlmFallback: Boolean
        get() = sp.getBoolean("quizLlmFallback", false)
        set(v) = sp.edit().putBoolean("quizLlmFallback", v).apply()

    /** 已勾选要刷的章节，元素形如 "courseId:clazzId#chapterId" */
    var studySelectedChapters: Set<String>
        get() = runCatching {
            val arr = org.json.JSONArray(sp.getString("studyChapters", "[]"))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit()
            .putString("studyChapters", org.json.JSONArray(v.toList()).toString())
            .apply()

    /** 旧的全局勾选没有账号归属，不自动移交给当前账号。 */
    fun quizSelection(accountId: String): Set<String> =
        sp.getStringSet("quizChapters:$accountId", emptySet()).orEmpty().toSet()

    fun saveQuizSelection(accountId: String, selection: Set<String>) {
        if (accountId.isNotBlank()) sp.edit().putStringSet("quizChapters:$accountId", selection.toSet()).apply()
    }

    fun bankSettings(provider: String): Pair<String, String> {
        val current = quizProvider == provider
        return sp.getString("quizEndpoint:$provider", if (current) quizEndpoint else "").orEmpty() to
            sp.getString("quizToken:$provider", if (current) quizToken else "").orEmpty()
    }

    fun selectBank(provider: String, endpoint: String, token: String) {
        val old = quizProvider
        sp.edit().putString("quizEndpoint:$old", quizEndpoint).putString("quizToken:$old", quizToken)
            .putString("quizEndpoint:$provider", endpoint).putString("quizToken:$provider", token)
            .putString("quizProvider", provider).putString("quizEndpoint", endpoint)
            .putString("quizToken", token).apply()
    }

    /** 作业详情页：切到新题时是否自动问 AI（默认关，只有手动点按钮才问） */
    var homeworkAutoAi: Boolean
        get() = sp.getBoolean("homeworkAutoAi", false)
        set(v) = sp.edit().putBoolean("homeworkAutoAi", v).apply()
}
