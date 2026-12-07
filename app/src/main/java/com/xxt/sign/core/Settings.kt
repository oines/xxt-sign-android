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
     * 坐标原样提交，不做任何换算（默认）。
     *
     * 注意：**学习通服务端要的是 WGS-84**（它会自己转成 GCJ-02 再算距离）。
     * 所以如果你的坐标已经是 WGS-84，选这个就对了。
     */
    const val COORD_NONE = "none"

    /** 输入坐标是 WGS-84（GPS 原始）→ 原样提交（平台自己会转） */
    const val COORD_WGS84 = "wgs84"

    /**
     * 输入坐标是 GCJ-02（高德/腾讯/地图上看到的值）→ **反解成 WGS-84 再提交**。
     *
     * 平台拿到 WGS 后会转成 GCJ 去比对，转回来正好等于你在地图上选的点。
     * 若原样提交 GCJ，平台会再转一次 → 双重偏移（千米级）。
     */
    const val COORD_GCJ02 = "gcj02"

    /** 输入坐标是 BD-09（百度）→ 先转 GCJ-02，再反解成 WGS-84 提交 */
    const val COORD_BD09 = "bd09"

    // ---------------------------------------------------------- 提交坐标形式
    //
    // **当前签到流程已经不读这几个常量**：提交恒为「换算到 GCJ-02 后原样发出」。
    // 保留它们只是因为 [GeoCoord.applySubmitForm] 和它的单测还在（做坐标对照实验用），
    // 以后要么把这条链路接回 UI，要么连函数带单测一起删。

    /** 提交 WGS-84 */
    const val SUBMIT_WGS = "wgs"

    /** 提交 GCJ-02（地图坐标）。用于验证「平台不转换」的假设 */
    const val SUBMIT_GCJ = "gcj"

    /** 原样提交，一个数字都不动。纯排查用 */
    const val SUBMIT_RAW = "raw"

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
        val coordSource: String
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
                else FavoriteLocation(name, lat, lon, item.optString("coordSource", COORD_GCJ02))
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
            val arr = org.json.JSONArray(sp.getString("homeworkCourseFilter", "[]"))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit().putString("homeworkCourseFilter", org.json.JSONArray(v.toList()).toString()).apply()

    /** 已手动指定的签到码（留空表示用服务端活动里的签到码） */
    var manualSignCode: String
        get() = sp.getString("signCode", "") ?: ""
        set(v) = sp.edit().putString("signCode", v).apply()

    /**
     * 你填进去的那串数字（或系统给的定位）**是什么坐标系**。
     *
     * ## 现在的口径：统一换算到 GCJ-02，然后原样提交
     *
     * 学习通按「地图坐标」（GCJ-02）比对教师标注点，所以提交前统一换算到 GCJ-02：
     *
     * - [COORD_NONE] / [COORD_GCJ02]：认为已经是 GCJ-02，一个数字都不动
     * - [COORD_WGS84]：WGS→GCJ（真 GPS / 模拟定位注入 WGS 时选这个）
     * - [COORD_BD09]：BD→GCJ
     *
     * 换算只做一次。已经选对坐标系时，发出去的值和你填的**完全一致**。
     * 猜错就是偏移 531 米 —— 真机事故「实际差 100 米，学习通却提示超出 1015 米」正是这么来的。
     *
     * 「使用当前位置」也走同一条规则：见 [useCurrentLocation]。
     */
    var coordSource: String
        get() = sp.getString("coordSource", COORD_NONE) ?: COORD_NONE
        set(v) = sp.edit().putString("coordSource", v).apply()

    /** 坐标系的可读名字，给设置页和日志用 */
    fun coordSourceLabel(v: String = coordSource): String = when (v) {
        COORD_WGS84 -> "WGS-84（GPS 原始，提交前转 GCJ-02）"
        COORD_GCJ02 -> "GCJ-02（地图/高德，直接使用）"
        COORD_BD09 -> "BD-09（百度，提交前转 GCJ-02）"
        else -> "原样（认为已是 GCJ-02）"
    }

    /** Compact label for the location dialog; the picker title contains the full explanation. */
    fun coordSourceShortLabel(v: String = coordSource): String = when (v) {
        COORD_WGS84 -> "WGS-84"
        COORD_GCJ02 -> "GCJ-02"
        COORD_BD09 -> "BD-09"
        else -> "原样"
    }

    /**
     * 位置签到：签到时**实时获取当前位置**，不再用下面手填的经纬度。
     *
     * 系统给的值按 [systemCoordSource] 处理（**不是** [coordSource]，两者分开）：
     * - [COORD_WGS84]（默认）：WGS→GCJ-02 再发 —— 标准 Android 契约，真机四个 provider 都是 WGS-84
     * - [COORD_NONE]（原样）/ [COORD_GCJ02]：一个数字都不动（模拟定位注入的就是地图坐标时用这个）
     * - [COORD_BD09]：BD→GCJ-02 再发
     *
     * 取不到实时定位时会回退到手填坐标（[latitude] / [longitude]，按 [coordSource] 处理），
     * 并在日志里写明。
     */
    var useCurrentLocation: Boolean
        get() = sp.getBoolean("useCurrentLocation", false)
        set(v) = sp.edit().putBoolean("useCurrentLocation", v).apply()

    /**
     * **系统定位**给出来的坐标是什么坐标系（和手填的 [coordSource] 分开管）。
     *
     * 为什么必须分开：同一个人常常「手填地图上抄的 GCJ-02」+「系统定位给 WGS-84」，
     * 一个全局开关没法同时表达两件事。
     *
     * 默认 [COORD_WGS84]：标准 Android 契约就是 `gps`/`fused`/`network` 都返回 WGS-84
     * （真机实测四个 provider 全是 WGS-84），提交前转一次 GCJ-02 正好是平台要的值。
     *
     * 如果用的是「地图取点后原样注入」的模拟定位，系统里已经是 GCJ-02，
     * 就把它改成 [COORD_GCJ02] 或 [COORD_NONE]（两者都是不转换）。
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

    /**
     * 课堂白名单，元素形如 "courseId:classId"。
     * 为空 = 该账号全部课程。
     */
    var courseFilter: Set<String>
        get() = runCatching {
            val arr = org.json.JSONArray(sp.getString("courseFilter", "[]"))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit()
            .putString("courseFilter", org.json.JSONArray(v.toList()).toString())
            .apply()

    /** 白名单的展示名，key 同上，仅用于 UI */
    var courseNames: Map<String, String>
        get() = runCatching {
            val o = org.json.JSONObject(sp.getString("courseNames", "{}"))
            o.keys().asSequence().associateWith { o.optString(it) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit().putString("courseNames", org.json.JSONObject(v as Map<*, *>).toString()).apply()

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

    /**
     * 挂机模式总开关：默认开启。
     * 打开后前台服务会自动巡检课程、自动答题、自动交卷；关掉就只保留手动入口。
     */
    var quizAutoMode: Boolean
        get() = sp.getBoolean("quizAutoMode", true)
        set(v) = sp.edit().putBoolean("quizAutoMode", v).apply()

    /** 通用整型存取（巡检游标之类的小状态） */
    fun rawInt(key: String, def: Int): Int = sp.getInt(key, def)
    fun putRawInt(key: String, v: Int) = sp.edit().putInt(key, v).apply()

    /** 是否已经向用户解释过"挂机会替你交卷" */
    var quizAfkWarned: Boolean
        get() = sp.getBoolean("quizAfkWarned", false)
        set(v) = sp.edit().putBoolean("quizAfkWarned", v).apply()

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

    /** 自动巡检测验的间隔（分钟） */
    var quizPatrolMinutes: Int
        get() = sp.getInt("quizPatrolMin", 10).coerceIn(1, 240)
        set(v) = sp.edit().putInt("quizPatrolMin", v.coerceIn(1, 240)).apply()

    /** 上次自动巡检的时间戳，用来限速 */
    var quizLastPatrolAt: Long
        get() = sp.getLong("quizLastPatrol", 0L)
        set(v) = sp.edit().putLong("quizLastPatrol", v).apply()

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

    /** 已勾选要做题的章节，元素形如 "courseId:clazzId#chapterId" */
    var quizSelectedChapters: Set<String>
        get() = runCatching {
            val arr = org.json.JSONArray(sp.getString("quizChapters", "[]"))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }.getOrDefault(emptySet())
        set(v) = sp.edit()
            .putString("quizChapters", org.json.JSONArray(v.toList()).toString())
            .apply()

    /** 作业详情页：切到新题时是否自动问 AI（默认关，只有手动点按钮才问） */
    var homeworkAutoAi: Boolean
        get() = sp.getBoolean("homeworkAutoAi", false)
        set(v) = sp.edit().putBoolean("homeworkAutoAi", v).apply()
}
