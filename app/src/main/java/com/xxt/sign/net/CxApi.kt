package com.xxt.sign.net

import com.xxt.sign.core.LogStore
import com.xxt.sign.core.SignTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

data class Course(val courseId: String, val classId: String, val name: String = "")

data class SignLocation(val address: String, val lat: String, val lon: String)

/** 一次签到的可选项，由 UI 传入 */
class SignOptions(
    var signCode: String? = null,
    var enc: String? = null,
    var aid: String? = null,
    var location: SignLocation? = null,
    /** 人机验证通过后拿到的 validate，签到时要回传 */
    var validate: String? = null,
    /**
     * 二维码签到的 rcode。
     * 格式就是扫到的那串：`SIGNIN:aid=<aid>&source=15&Code=<code>&enc=<enc>`
     * 服务端不会把 code/enc 下发（signDetail 里这两个字段不存在），
     * 所以必须把扫码原文传回去。
     */
    var rcode: String? = null,
    /** 限定只在这些 "courseId:classId" 里找签到活动；空集合 = 全部课程 */
    var courseFilter: Set<String> = emptySet(),
    /**
     * 提交时的 appType。真实 App 里课堂入口是 0、扫码入口是 15，
     * 服务端两者都接受，但带上正确的值更像官方客户端。
     */
    var appType: Int = CxApi.APP_TYPE_COURSE,
    /** 扫到 enc 的时刻，用来配合 ewmRefreshTime 判断这个 enc 还能不能用 */
    var encAt: Long = 0L
) {
    /** 派生一个只改了 validate 的副本 */
    fun withValidate(v: String?): SignOptions = SignOptions(
        signCode = signCode,
        enc = enc,
        aid = aid,
        location = location,
        validate = v,
        rcode = rcode,
        courseFilter = courseFilter,
        appType = appType,
        encAt = encAt
    )
}

/**
 * 会话已失效（HTTP 401/403）。
 *
 * 单独一个异常类型：403 的空白响应体绝不能当成「预签到成功」，
 * 否则一路走到提交才失败，最后报一个误导性的「签到无响应」。
 */
class CxSessionExpiredException(message: String) : Exception(message)

// ---------------------------------------------------------------- JSON 小工具

/** 按候选键名依次取整数：getPPTActiveInfo 的闸门字段是全小写，signDetail 里是驼峰 */
private fun JSONObject.intAny(vararg keys: String): Int {
    for (k in keys) {
        if (has(k) && !isNull(k)) return optInt(k, 0)
    }
    return 0
}

/** 按候选键名依次取非空字符串（跳过 JSON null 被转成的 "null"） */
private fun JSONObject.strAny(vararg keys: String): String {
    for (k in keys) {
        val v = optString(k).trim()
        if (v.isNotBlank() && v != "null") return v
    }
    return ""
}

/**
 * 学习通签到相关接口。所有请求都带该账号的 Cookie。
 */
class CxApi(private val s: CxSession) {

    /** 直接用该账号自己的客户端，保证 UA / Cookie 都一致 */
    val client: OkHttpClient get() = s.client

    private val c: OkHttpClient get() = s.client

    /** getPPTActiveInfo 的短缓存：一次签到里多个环节都要用同一份 */
    private val infoCache = HashMap<String, Pair<Long, JSONObject>>()
    private val infoLock = Any()

    // ---------------------------------------------------------------- 课程

    suspend fun getCourses(): List<Course> = withContext(Dispatchers.IO) {
        val uid = s.uid
        if (uid.isNotBlank()) {
            CourseCache.get(uid)?.let { return@withContext it }
        }
        val list = loadCourses()
        if (uid.isNotBlank() && list.isNotEmpty()) CourseCache.put(uid, list)
        list
    }

    private suspend fun loadCourses(): List<Course> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, Course>()

        // 主路径：backclazzdata 的结构是
        //   channelList[i].content.id                    -> clazzId
        //   channelList[i].content.cpi                   -> cpi
        //   channelList[i].content.course.data[0].id     -> courseId
        //   channelList[i].content.course.data[0].name   -> 课程名
        runCatching {
            val r = c.get("https://mooc1-api.chaoxing.com/mycourse/backclazzdata?view=json&rss=1")
            if (r.body.trimStart().startsWith("{")) parseBackclazz(JSONObject(r.body), out)
        }

        if (out.isEmpty()) {
            runCatching {
                val r = c.postForm(
                    "https://mooc1-1.chaoxing.com/visit/courselistdata",
                    mapOf("courseType" to "1", "courseFolderId" to "0", "courseFolderSize" to "0"),
                    mapOf("Accept" to "text/html, */*; q=0.01", "X-Requested-With" to "XMLHttpRequest")
                )
                val html = r.body.replace("&amp;", "&")
                Regex("course_(\\d+)_(\\d+)").findAll(html).forEach {
                    out[it.groupValues[1]] = Course(it.groupValues[1], it.groupValues[2])
                }
                Regex("courseid=(\\d+)&clazzid=(\\d+)").findAll(html).forEach {
                    out[it.groupValues[1]] = Course(it.groupValues[1], it.groupValues[2])
                }
                Regex("/visit/stucoursemiddle\\?courseid=(\\d+)[^\"']*clazzid=(\\d+)").findAll(html).forEach {
                    out[it.groupValues[1]] = Course(it.groupValues[1], it.groupValues[2])
                }
            }
        }
        out.values.toList()
    }

    /** 按 backclazzdata 的真实结构解析课程 */
    private fun parseBackclazz(json: JSONObject, out: MutableMap<String, Course>) {
        val channels = json.optJSONArray("channelList") ?: return
        for (i in 0 until channels.length()) {
            val content = channels.optJSONObject(i)?.optJSONObject("content") ?: continue
            val classId = content.optString("id")
            if (classId.isBlank() || !classId.all { it.isDigit() }) continue
            val className = content.optString("name")
            val data = content.optJSONObject("course")?.optJSONArray("data") ?: continue
            for (j in 0 until data.length()) {
                val co = data.optJSONObject(j) ?: continue
                val courseId = co.optString("id")
                if (courseId.isBlank() || !courseId.all { it.isDigit() }) continue
                out[courseId] = Course(
                    courseId = courseId,
                    classId = classId,
                    name = co.optString("name").ifBlank { className }
                )
            }
        }
    }

    // ------------------------------------------------------------ 活动查询

    /** 某课程下正在进行、且是签到 / 签退的活动 */
    suspend fun activeList(courseId: String, classId: String): List<JSONObject> = withContext(Dispatchers.IO) {
        val url = "https://mobilelearn.chaoxing.com/v2/apis/active/student/activelist" +
            "?fid=${s.schoolId.ifBlank { "0" }}&courseId=$courseId&classId=$classId&_=${System.currentTimeMillis()}"
        val j = runCatching { JSONObject(c.get(url).body) }.getOrNull()
            ?: return@withContext emptyList()
        val d = j.optJSONObject("data") ?: return@withContext emptyList()
        val a = d.optJSONArray("activeList") ?: return@withContext emptyList()
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            .filter {
                if (it.optInt("status", 0) != 1) return@filter false
                // 2 = 签到，74 = 签退。两者字段结构完全一致，只差一个 activeId。
                // 官方 IM 推送也是同时处理这两种（atype != 2 && atype != 74 才忽略）。
                val t = it.optInt("activeType", 2)
                t == TYPE_ACTIVITY_SIGN || t == TYPE_ACTIVITY_SIGN_OUT
            }
    }

    /** 活动详情：含 signCode / enc / code / ifRefreshEwm / 经纬度 等 */
    suspend fun signDetail(aid: String): JSONObject = withContext(Dispatchers.IO) {
        val url = "https://mobilelearn.chaoxing.com/newsign/signDetail?activePrimaryId=$aid&type=1"
        val j = JSONObject(tracedGet("signDetail", aid, url).body)
        j.optJSONObject("data") ?: j
    }

    /**
     * 活动详情（PPT 版）。位置签到用它拿地址、二维码签到用它拿刷新周期。
     *
     * 注意字段名：这个接口的闸门字段是**全小写**
     * （`otherId` `ifphoto` `ifrefreshewm` `ifopenAddress` `ewmRefreshTime` `locationRange` `locationText` `numberCount`），
     * 而 `signDetail` 里是驼峰（`ifPhoto` / `ifRefreshEwm`）。读的时候要分开对。
     *
     * 一次签到里会被好几个地方问到（闸门判断 / enc / 地址），所以做一个短 TTL 缓存。
     */
    suspend fun pptActiveInfo(aid: String, force: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        synchronized(infoLock) {
            val cached = infoCache[aid]
            if (!force && cached != null && System.currentTimeMillis() - cached.first < INFO_TTL_MS) {
                return@withContext cached.second
            }
        }
        val url = "https://mobilelearn.chaoxing.com/v2/apis/active/getPPTActiveInfo?activeId=$aid"
        val body = tracedGet("getPPTActiveInfo", aid, url).body
        val j = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
        val data = j.optJSONObject("data") ?: j
        synchronized(infoLock) {
            infoCache[aid] = System.currentTimeMillis() to data
        }
        data
    }

    /**
     * 问服务端要一次当前有效的二维码 enc（best-effort）。
     *
     * 真实二维码的 enc 只存在二维码图像里，`signDetail` 不下发这个字段；
     * 这个接口能拿到一份，拿不到（活动未开始 / 已结束 / 无权限）就返回 null，
     * 由上层退回「请扫码」。失败不影响原流程。
     */
    suspend fun refreshQRCode(aid: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://mobilelearn.chaoxing.com/v2/apis/sign/refreshQRCode?activeId=$aid"
            val body = tracedGet("refreshQRCode", aid, url).body
            val j = JSONObject(body)
            val ok = j.optBoolean("result") || j.optInt("result", 0) == 1
            if (!ok) {
                LogStore.add("[二维码] refreshQRCode 未拿到 enc：${j.optString("errorMsg").take(40)}", true)
                return@runCatching null
            }
            sequenceOf(
                j.strAny("enc"),
                j.optJSONObject("data")?.strAny("enc").orEmpty(),
                j.strAny("data")
            ).firstOrNull { it.isNotBlank() }
        }.getOrNull()
    }

    // -------------------------------------------------------------- 抓包落盘辅助

    private fun cookieNamesFor(url: String): List<String> = runCatching {
        val httpUrl = url.toHttpUrlOrNull() ?: return@runCatching emptyList()
        s.jar.loadForRequest(httpUrl).map { it.name }.distinct().sorted()
    }.getOrDefault(emptyList())

    private fun tracedGet(
        step: String,
        aid: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        saveHtml: Boolean = false
    ): Resp {
        val startedAt = System.currentTimeMillis()
        val sentHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", s.userAgent)
            putAll(headers)
        }
        val cookieNames = cookieNamesFor(url)
        return try {
            val r = c.get(url, headers)
            val statusContent = if (saveHtml) extractStatusContent(r.body) else null
            SignTrace.record(
                step = step,
                account = s.account.display,
                aid = aid,
                method = "GET",
                url = url,
                headers = sentHeaders,
                cookieNames = cookieNames,
                code = r.code,
                finalUrl = r.finalUrl,
                durationMs = System.currentTimeMillis() - startedAt,
                responseHeaders = r.headers,
                body = r.body,
                saveHtml = saveHtml,
                statusContent = statusContent
            )
            r
        } catch (e: Exception) {
            SignTrace.record(
                step = step,
                account = s.account.display,
                aid = aid,
                method = "GET",
                url = url,
                headers = sentHeaders,
                cookieNames = cookieNames,
                durationMs = System.currentTimeMillis() - startedAt,
                error = "${e.javaClass.simpleName}: ${e.message}"
            )
            throw e
        }
    }

    private fun tracedPostForm(
        step: String,
        aid: String,
        url: String,
        form: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): Resp {
        val startedAt = System.currentTimeMillis()
        val sentHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", s.userAgent)
            putAll(headers)
        }
        val cookieNames = cookieNamesFor(url)
        return try {
            val r = c.postForm(url, form, headers)
            SignTrace.record(
                step = step,
                account = s.account.display,
                aid = aid,
                method = "POST",
                url = url,
                headers = sentHeaders,
                cookieNames = cookieNames,
                form = form,
                code = r.code,
                finalUrl = r.finalUrl,
                durationMs = System.currentTimeMillis() - startedAt,
                responseHeaders = r.headers,
                body = r.body
            )
            r
        } catch (e: Exception) {
            SignTrace.record(
                step = step,
                account = s.account.display,
                aid = aid,
                method = "POST",
                url = url,
                headers = sentHeaders,
                cookieNames = cookieNames,
                form = form,
                durationMs = System.currentTimeMillis() - startedAt,
                error = "${e.javaClass.simpleName}: ${e.message}"
            )
            throw e
        }
    }

    // -------------------------------------------------------------- 预签到

    /**
     * 预签到。返回非空字符串表示预签到失败原因。
     *
     * 真实学生端是在 `newsign/preSign` 页面完成的：页面加载先带一遍参数请求，
     * 服务端把「本次签到上下文」记在这个会话上，之后提交才认。
     *
     * 这里拿不到 2xx 就抛 [CxSessionExpiredException]：403 的响应体是空的，
     * 当成成功会一路拖到提交阶段才失败，最后只报一句「签到无响应」。
     */
    private suspend fun preSign(
        url: String,
        aid: String,
        courseId: String,
        classId: String
    ): String? =
        withContext(Dispatchers.IO) {
            val r = tracedGet("preSign", aid, url, saveHtml = true)
            val status = extractStatusContent(r.body)
            LogStore.add(
                "[诊断] preSign(${r.code}) aid=$aid courseId=${courseId.ifBlank { "空" }} " +
                    "classId=${classId.ifBlank { "空" }} html=${r.body.length}B" +
                    (status?.let { " status=$it" } ?: ""),
                r.code in 200..299 && status == null
            )
            if (r.code == 401 || r.code == 403) {
                throw CxSessionExpiredException("预签到返回 HTTP ${r.code}")
            }
            com.xxt.sign.core.Jitter.betweenRequests()
            status
        }

    /**
     * 如果动态二维码刷新了 enc，同步更新预签到要带回的 rcode。
     * 普通结构化 QR 支持 SIGNIN:...、URL query 和裸 query；无法识别的原文保持不变。
     */
    private fun rcodeWithEnc(rawRcode: String?, newEnc: String): String? {
        if (rawRcode.isNullOrBlank()) return rawRcode
        val queryStart = when {
            rawRcode.startsWith("SIGNIN:", ignoreCase = true) -> rawRcode.indexOf(':') + 1
            rawRcode.contains('?') -> rawRcode.indexOf('?') + 1
            rawRcode.contains('=') -> 0
            else -> return rawRcode
        }
        val prefix = rawRcode.substring(0, queryStart)
        val queryAndFragment = rawRcode.substring(queryStart)
        val fragmentIndex = queryAndFragment.indexOf('#')
        val query = if (fragmentIndex >= 0) queryAndFragment.substring(0, fragmentIndex) else queryAndFragment
        val fragment = if (fragmentIndex >= 0) queryAndFragment.substring(fragmentIndex) else ""
        var replaced = false
        val pairs = query.split('&').map { pair ->
            val equals = pair.indexOf('=')
            val key = if (equals >= 0) dec(pair.substring(0, equals)) else dec(pair)
            if (key.equals("enc", ignoreCase = true)) {
                replaced = true
                val originalKey = if (equals >= 0) pair.substring(0, equals) else pair
                "$originalKey=${enc(newEnc)}"
            } else {
                pair
            }
        }.toMutableList()
        if (!replaced) pairs += "enc=${enc(newEnc)}"
        return prefix + pairs.joinToString("&") + fragment
    }

    // ------------------------------------------------------------ 签到动作

    /**
     * 提交签到：**POST 表单** 到 `/pptSign/stuSignajax`。
     *
     * 真实页面先把参数拼成 query（每项 encodeURIComponent），再 `urlParamsToObject`
     * 逐项 `decodeURIComponent` 后作为表单字段 POST 出去，所以服务端看到的 field 是原文。
     * 这里两种位置都带一份（值完全一致，服务端取哪个都一样），`locationResult` 只在 body 里。
     */
    private suspend fun stuSign(
        params: LinkedHashMap<String, String>,
        extraForm: Map<String, String> = emptyMap(),
        referer: String,
        aid: String
    ): SignOutcome = withContext(Dispatchers.IO) {
        val query = params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        val form = LinkedHashMap<String, String>(params).apply { putAll(extraForm) }

        val r = runCatching {
            tracedPostForm(
                step = "stuSignajax",
                aid = aid,
                url = "$URL_STUSIGN?$query",
                form = form,
                headers = mapOf(
                    "Referer" to referer,
                    "X-Requested-With" to "XMLHttpRequest"
                )
            )
        }.getOrElse { return@withContext SignOutcome.Failed("请求失败：${it.message}") }

        LogStore.add(
            "[诊断] stuSignajax(${r.code}) aid=$aid -> '${r.body.trim().take(120)}'",
            r.code in 200..299
        )

        if (r.code == 401 || r.code == 403) {
            throw CxSessionExpiredException("签到提交返回 HTTP ${r.code}")
        }
        SignResponse.classify(r.body)
    }

    /**`location` / `locationResult` 里那份 JSON，页面就是这么构造的 */
    private fun locationJson(loc: SignLocation): String = JSONObject().apply {
        put("result", "success")
        put("address", loc.address)
        put("longitude", loc.lon)
        put("latitude", loc.lat)
    }.toString()

    /**
     * 组装提交参数，顺序与真实页面一致。
     * `location` 与 `locationResult` 是同一份 JSON（页面里前者被 encode 过，解码后相同）。
     * 注意：**没有** `vpProbability` / `vpStrategy`，页面里根本不存在这两个参数。
     */
    private fun submitParams(
        detail: JSONObject,
        courseId: String?,
        signCode: String,
        opt: SignOptions,
        loc: SignLocation?
    ): LinkedHashMap<String, String> {
        val aid = detail.optString("id").ifBlank { detail.optString("activePrimaryId") }
        val m = linkedMapOf(
            "activeId" to aid,
            "courseId" to (courseId?.takeIf { it.isNotBlank() } ?: detail.strAny("courseId")),
            "uid" to s.uid,
            "clientip" to "",
            "latitude" to (loc?.lat ?: ""),
            "longitude" to (loc?.lon ?: ""),
            "appType" to opt.appType.toString(),
            "fid" to s.schoolId,
            "name" to s.realName,
            "signCode" to signCode,
            "deviceCode" to s.deviceCode,
            "location" to (loc?.let { locationJson(it) } ?: "")
        )
        if (!opt.validate.isNullOrBlank()) m["validate"] = opt.validate!!
        return m
    }

    /**
     * 按活动类型自动选择签到方式。
     *
     * 已经拿到过 validate（人工过完验证码）再调一次时会**跳过预签到**：
     * 页面就是对同一个提交追加 `validate` 重发，不需要重新预签一次。
     */
    suspend fun signActivity(
        detail: JSONObject,
        courseId: String,
        classId: String,
        opt: SignOptions
    ): SignOutcome {
        val aid = detail.optString("id").ifBlank { detail.optString("activePrimaryId") }
        if (aid.isBlank()) return SignOutcome.Blocked("活动 ID 缺失")

        val info = runCatching { pptActiveInfo(aid) }.getOrNull()
        val otherId = detail.optInt("otherId", -1).takeIf { it >= 0 }
            ?: info?.optInt("otherId", -1)?.takeIf { it >= 0 }
            ?: -1
        // signDetail 里叫 ifPhoto，getPPTActiveInfo 里叫 ifphoto
        val ifPhoto = detail.intAny("ifPhoto", "ifphoto")
            .takeIf { it != 0 } ?: (info?.intAny("ifphoto", "ifPhoto") ?: 0)
        // ifopenAddress 只在 getPPTActiveInfo 里，且是全小写
        val needAddress = requiresLocation(otherId, info, detail)
        // 二维码/手势/签到码/位置由 otherId 明确标识。ifPhoto 在这些活动中
        // 也可能被服务端置位，不能仅凭这个辅助字段覆盖活动类型。
        if (otherId != TYPE_QRCODE && otherId != TYPE_GESTURE && otherId != TYPE_CODE &&
            otherId != TYPE_LOCATION && ifPhoto == 1
        ) {
            return SignOutcome.Blocked("此活动要求本人现场拍照；图片代传功能已移除，请本人在学习通完成")
        }

        // 仅当活动需要位置校验（或调用方显式指定 opt.location）时才拉定位并附带位置字段：
        // 1) ifopenAddress=0 的二维码/普通/手势签到不该强传经纬度与空地址 JSON；
        // 2) 开启「使用当前位置」时若对不需要位置的二维码签到拉 15 秒定位，会直接拖爆 10 秒二维码窗口。
        // 地址校验类活动拿不到坐标就**不提交**，绝不用 -1,-1 硬发一次浪费机会。
        val loc = when {
            opt.location != null -> opt.location
            needAddress -> runCatching { locationOf(detail, aid) }.getOrNull()
            else -> null
        }
        if (loc == null && needAddress) {
            val msg = if (com.xxt.sign.core.Settings.useCurrentLocation) {
                "实时定位失败，无法签到：请到窗边重试、确认定位开关和权限已打开，或在「位置」里改用「固定坐标」"
            } else {
                "未设置有效坐标，无法签到：请在「位置」里获取当前坐标并填入或选择收藏位置"
            }
            return SignOutcome.Blocked(msg)
        }

        var qrEnc: String? = null
        var qrRefreshed = false
        if (otherId == TYPE_QRCODE) {
            val previousEnc = opt.enc?.takeIf { it.isNotBlank() }
            val ttlMs = (info?.optInt("ewmRefreshTime", 0) ?: 0) * 1000L
            val stale = ttlMs > 0 && opt.encAt > 0 &&
                System.currentTimeMillis() - opt.encAt > ttlMs
            val needsRefresh = previousEnc == null || stale
            val resolvedEnc = if (needsRefresh) refreshQRCode(aid) else previousEnc
            if (resolvedEnc.isNullOrBlank()) {
                val message = if (stale) {
                    "二维码已过期且无法刷新，请重新扫一次大屏二维码"
                } else {
                    "二维码签到拿不到 enc：请用「扫码签到」重新扫一次大屏二维码"
                }
                return SignOutcome.Blocked(message)
            }
            // Even if the server repeats the same value, a stale QR must establish a new preSign context.
            qrRefreshed = needsRefresh
            qrEnc = resolvedEnc
            opt.enc = resolvedEnc
            opt.encAt = System.currentTimeMillis()
            opt.rcode = rcodeWithEnc(opt.rcode, resolvedEnc)
        }

        val preSignUrl = buildPreSignUrl(courseId, classId, aid, s.uid, opt.appType, opt.rcode)

        // 动态二维码换了 enc 时，必须先用包含同一 enc 的 rcode 重做预签到；
        // 普通人工验证码重试仍复用原上下文，只有二维码本身过期并刷新时才重新预签。
        if (opt.validate.isNullOrBlank() || qrRefreshed) {
            val pre = preSign(preSignUrl, aid, courseId, classId)
            if (!pre.isNullOrBlank()) {
                return if (SignResponse.isCaptcha(pre)) SignOutcome.NeedCaptcha(pre)
                else SignOutcome.Failed("预签到失败：$pre")
            }
        }

        var signCode = ""
        val extras = LinkedHashMap<String, String>()

        when {
            otherId == TYPE_QRCODE -> {
                // 与 preSign 使用的 rcode 保持同一 enc，避免提交新 enc 却预签到旧 rcode。
                extras["enc"] = qrEnc.orEmpty()
            }

            otherId == TYPE_GESTURE || otherId == TYPE_CODE -> {
                signCode = opt.signCode?.takeIf { it.isNotBlank() }
                    ?: detail.strAny("signCode")
                if (signCode.isBlank()) return SignOutcome.Blocked("拿不到签到码，请手动输入")
                when (val chk = checkSignCode(aid, signCode)) {
                    is CodeCheck.Banned ->
                        return SignOutcome.Blocked("签到码已被封禁（尝试次数过多）：${chk.msg}")
                    is CodeCheck.Rejected ->
                        return SignOutcome.Blocked("签到码校验失败：${chk.msg}")
                    CodeCheck.Ok -> Unit
                }
                com.xxt.sign.core.Jitter.betweenRequests()
            }

        }

        val params = submitParams(detail, courseId, signCode, opt, loc)
        params.putAll(extras)
        val locJson = loc?.let { locationJson(it) }
        return stuSign(
            params = params,
            extraForm = if (locJson != null) mapOf("locationResult" to locJson) else emptyMap(),
            referer = preSignUrl,
            aid = aid
        )
    }

    /** 只签二维码（保留给外部直接调用） */
    suspend fun signQr(
        detail: JSONObject,
        qrEnc: String,
        validate: String? = null,
        courseId: String? = null
    ): SignOutcome {
        val aid = detail.optString("id").ifBlank { detail.optString("activePrimaryId") }
        val resolvedCourseId = courseId?.takeIf { it.isNotBlank() } ?: detail.strAny("courseId")
        val resolvedClassId = detail.strAny("clazzId", "classId")
        val opt = SignOptions(enc = qrEnc, validate = validate, appType = APP_TYPE_SCAN)
        val params = submitParams(detail, resolvedCourseId, "", opt, null)
        params["enc"] = qrEnc
        val referer = buildPreSignUrl(resolvedCourseId, resolvedClassId, aid, s.uid, opt.appType, null)
        return stuSign(params = params, referer = referer, aid = aid)
    }

    /** 签到码预校验的结果 */
    private sealed class CodeCheck {
        /** result == 1，通过 */
        object Ok : CodeCheck()

        /** 普通校验失败（签到码不对） */
        data class Rejected(val msg: String) : CodeCheck()

        /** result == -1：签到码被暴力破解封禁，要单独报出来 */
        data class Banned(val msg: String) : CodeCheck()
    }

    /**
     * 签到码预校验。真实页面提交前**真的会调**这个接口，不是多余的一步。
     * `result=1` 通过；`result=-1` 是暴力破解封禁，不能混进「签到码不正确」。
     */
    private suspend fun checkSignCode(aid: String, code: String): CodeCheck = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://mobilelearn.chaoxing.com/widget/sign/pcStuSignController/checkSignCode" +
                "?activeId=$aid&signCode=${enc(code)}"
            val body = tracedGet("checkSignCode", aid, url).body
            val j = runCatching { JSONObject(body) }.getOrNull() ?: return@runCatching CodeCheck.Ok
            when (j.optInt("result", 0)) {
                1 -> CodeCheck.Ok
                -1 -> CodeCheck.Banned(j.strAny("errorMsg", "msg").ifBlank { "签到码已被封禁" })
                else -> CodeCheck.Rejected(j.strAny("errorMsg", "msg").ifBlank { "签到码不正确" })
            }
        }.getOrElse { CodeCheck.Ok } // 预校验本身出错不应拦住真正的提交
    }

    /**
     * 位置签到的坐标。
     *
     * 官方学习通 Android App（`LocationUtils` + `CLIENT_USER_LOCATION`）使用百度定位 `bd09ll`，
     * 所以客户端统一向 `/pptSign/stuSignajax` 提交 **BD-09** 坐标，提交阶段不再做二次换算。
     *
     * 坐标来源按优先级：
     *  1. 服务端下发的教师坐标（过滤 `0,0` / `-1,-1` 占位值）—— 已经是平台坐标，原样用；
     *  2. 「使用当前位置」模式 —— 签到时实时取定位并按 `systemCoordSource` 转为 BD-09；
     *     实时定位失败时**绝不静默回退到旧固定坐标**（避免发错教学楼），直接报错提示重试或切模式；
     *  3. 「固定坐标」模式 —— 直接原样提交已保存的 BD-09 坐标。
     */
    suspend fun locationOf(detail: JSONObject, aid: String): SignLocation? {
        val info = runCatching { pptActiveInfo(aid) }.getOrNull()
        val address = info?.strAny("locationText").orEmpty()
            .ifBlank { detail.strAny("locationText") }

        val lat = info?.strAny("locationLatitude", "latitude").orEmpty()
            .ifBlank { detail.strAny("locationLatitude", "latitude") }
        val lon = info?.strAny("locationLongitude", "longitude").orEmpty()
            .ifBlank { detail.strAny("locationLongitude", "longitude") }
        val teacherLoc = resolveRawLocation(lat, lon, address)
        if (teacherLoc != null) {
            // 服务端给了教师标注点：直接用它，距离必然在范围内。
            LogStore.add("[签到] 位置：采用服务端返回的教师坐标 ${teacherLoc.lat},${teacherLoc.lon}", true)
            return teacherLoc
        }
        if (lat.isNotBlank() || lon.isNotBlank()) {
            // 服务端给了 0,0 / -1,-1 这类占位值：说清楚为什么没用它，否则日志会像“凭空换了个坐标”
            LogStore.add("[签到] 位置：服务端教师坐标不可用（$lat,$lon），改用本次设置", false)
        }

        val s = com.xxt.sign.core.Settings
        if (s.useCurrentLocation) {
            val fix = runCatching {
                com.xxt.sign.core.LocationHelper.currentBd09Shared(
                    com.xxt.sign.App.ctx,
                    timeoutMs = 15_000L
                )
            }.getOrNull()
            if (fix != null) {
                LogStore.add(
                    "[签到] 位置：提交 ${fix.latText},${fix.lonText}（BD-09 · 实时定位 · " +
                        "${fix.provider} 精度${fix.accuracy}m · ${fix.ageText} · ${fix.note}）" +
                        if (address.isNotBlank()) " 地址=$address" else "",
                    true
                )
                return SignLocation(address, fix.latText, fix.lonText)
            }
            LogStore.add("[签到] 位置：实时定位失败，未回退旧固定坐标（避免提交错误地点）", false)
            return null
        }

        val savedLoc = resolveRawLocation(s.latitude, s.longitude, address)
        if (savedLoc != null) {
            val favName = s.matchedFavoriteName(savedLoc.lat, savedLoc.lon)
            LogStore.add(
                "[签到] 位置：原样提交 ${savedLoc.lat},${savedLoc.lon}（固定坐标 · BD-09" +
                    (favName?.let { " · $it" } ?: "") + "）" +
                    if (address.isNotBlank()) " 地址=$address" else "",
                true
            )
            return savedLoc
        }
        return null
    }

    companion object {
        /** 课堂入口（课程列表 → 活动） */
        const val APP_TYPE_COURSE = 0

        /** 扫码入口（扫大屏二维码直接签） */
        const val APP_TYPE_SCAN = 15

        private const val URL_STUSIGN = "https://mobilelearn.chaoxing.com/pptSign/stuSignajax"
        private const val URL_PRESIGN = "https://mobilelearn.chaoxing.com/newsign/preSign"

        internal fun buildPreSignUrl(
            courseId: String,
            classId: String,
            aid: String,
            uid: String,
            appType: Int,
            rcode: String?
        ): String {
            var url = "$URL_PRESIGN" +
                "?courseId=${enc(courseId)}&classId=${enc(classId)}&activePrimaryId=$aid" +
                "&general=1&sys=1&ls=1&appType=$appType&uid=${enc(uid)}&isTeacherViewOpen=0"
            if (!rcode.isNullOrBlank()) url += "&rcode=" + enc(rcode)
            return url
        }

        internal fun extractStatusContent(html: String): String? =
            Regex("id=\"statuscontent\"[^>]*>(.*?)</", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.getOrNull(1)
                ?.replace(Regex("<[^>]+>"), "")
                ?.replace(Regex("\\s"), "")
                ?.takeIf { it.isNotBlank() }

        /** 是否需要获取并附带定位坐标（位置签到，或服务端明确开启 ifopenAddress=1） */
        internal fun requiresLocation(otherId: Int, info: JSONObject?, detail: JSONObject): Boolean =
            otherId == TYPE_LOCATION ||
                info?.intAny("ifopenAddress") == 1 ||
                (info == null && detail.intAny("ifGetRange") == 1)

        /** getPPTActiveInfo 的缓存时长：一次签到内多个环节共用，但不能让 enc / 闸门过期 */
        private const val INFO_TTL_MS = 60_000L

        const val TYPE_NORMAL = 0
        const val TYPE_QRCODE = 2
        const val TYPE_GESTURE = 3
        const val TYPE_LOCATION = 4
        const val TYPE_CODE = 5

        /** 活动大类：签到 */
        const val TYPE_ACTIVITY_SIGN = 2

        /** 活动大类：签退（教师单独发布的一个活动，字段结构与签到一致） */
        const val TYPE_ACTIVITY_SIGN_OUT = 74

        fun typeName(otherId: Int, ifPhoto: Int): String = when {
            otherId == TYPE_QRCODE -> "二维码签到"
            otherId == TYPE_GESTURE -> "手势签到"
            otherId == TYPE_LOCATION -> "位置签到"
            otherId == TYPE_CODE -> "签到码签到"
            ifPhoto == 1 -> "拍照签到"
            else -> "普通签到"
        }

        /** 完整标签：类型 + 是签到还是签退 */
        fun label(detail: JSONObject): String {
            val base = typeName(detail.optInt("otherId", -1), detail.optInt("ifPhoto", 0))
            val isSignOut = detail.optInt("activeType", TYPE_ACTIVITY_SIGN) == TYPE_ACTIVITY_SIGN_OUT
            return if (isSignOut) base.replace("签到", "") + "·签退" else base
        }

        /**
         * 校验并构造**原样使用**的定位坐标（教师坐标、或调用方已经换算好的值）。
         *
         * 过滤：空值、非数字、越界，以及服务端两种占位值 ——
         *  - `-1,-1`：教师端没填位置时的默认值
         *  - `0,0`（Null Island）：老师没在地图上标点时服务端下发的值；
         *    以前没挡，导致日志写「采用服务端返回的教师坐标 0,0」并把 0,0 提交上去，
         *    完全绕过了用户自己设置的坐标，必然报「超出签到范围」。
         */
        fun resolveRawLocation(latText: String, lonText: String, address: String = ""): SignLocation? {
            val cleanLat = latText.trim()
            val cleanLon = lonText.trim()
            val lat = cleanLat.toDoubleOrNull() ?: return null
            val lon = cleanLon.toDoubleOrNull() ?: return null
            if (!lat.isFinite() || !lon.isFinite()) return null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            if (lat == -1.0 && lon == -1.0) return null
            if (lat == 0.0 && lon == 0.0) return null
            return SignLocation(address, cleanLat, cleanLon)
        }

        /**
         * 智能解析粘贴的整串坐标，例如百度/高德拾取器复制的 `118.909803,31.895262`
         * 或 `31.895262, 118.909803`。返回 `(latText, lonText)`，无法解析返回 null。
         */
        fun parseCoordPair(text: String): Pair<String, String>? {
            val parts = text.trim().split(Regex("[,，\\s]+")).filter { it.isNotBlank() }
            if (parts.size != 2) return null
            val a = parts[0].toDoubleOrNull() ?: return null
            val b = parts[1].toDoubleOrNull() ?: return null
            if (!a.isFinite() || !b.isFinite()) return null
            if ((a == 0.0 && b == 0.0) || (a == -1.0 && b == -1.0)) return null
            // 国内坐标特征：经度 72..138，纬度 3..56，可准确区分「经度,纬度」和「纬度,经度」
            return when {
                a in 72.0..138.0 && b in 3.0..56.0 -> parts[1] to parts[0]
                a in -90.0..90.0 && b in -180.0..180.0 -> parts[0] to parts[1]
                b in -90.0..90.0 && a in -180.0..180.0 -> parts[1] to parts[0]
                else -> null
            }
        }

        /**
         * 把输入坐标按声明坐标系换算到 **BD-09（学习通官方 `bd09ll`）**。
         * 不需要换算时原样保留原始字符串；需要换算时统一保留 6 位小数。
         */
        fun resolveBd09Location(
            latText: String,
            lonText: String,
            source: String,
            address: String = ""
        ): SignLocation? {
            val base = resolveRawLocation(latText, lonText, address) ?: return null
            val lat = base.lat.toDouble()
            val lon = base.lon.toDouble()
            val bd = com.xxt.sign.core.GeoCoord.toBd09Target(lat, lon, source)
            val moved = kotlin.math.abs(bd.lat - lat) > 1e-9 || kotlin.math.abs(bd.lon - lon) > 1e-9
            if (!moved) return base
            return SignLocation(
                address,
                String.format(java.util.Locale.US, "%.6f", bd.lat),
                String.format(java.util.Locale.US, "%.6f", bd.lon)
            )
        }
    }
}

/**
 * 课程列表缓存。巡检频率高，每次都重新拉课程列表太浪费。
 */
object CourseCache {
    private const val TTL_MS = 10 * 60 * 1000L
    private val map = HashMap<String, Pair<Long, List<Course>>>()

    @Synchronized
    fun get(uid: String): List<Course>? {
        val e = map[uid] ?: return null
        if (System.currentTimeMillis() - e.first > TTL_MS) {
            map.remove(uid)
            return null
        }
        return e.second
    }

    @Synchronized
    fun put(uid: String, list: List<Course>) {
        map[uid] = System.currentTimeMillis() to list
    }

    @Synchronized
    fun clear() = map.clear()
}
