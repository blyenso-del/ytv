package com.blyen.ytv.requests

import android.net.Uri
import android.util.Base64
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 虎牙直播房间页/webview 源实时解码器：
 * 从房间号实时获取流信息并重算防盗链签名，在 HLS 与 FLV 中选择最高可用码率。
 */
object HuyaResolver {
    private const val TAG = "HuyaResolver"
    private const val STREAM_CACHE_EXPIRE_MS = 60_000L
    const val PROBE_HEADER = "X-Huya-Probe"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    private const val STREAM_USER_AGENT = "HYSDK(Android,30000002)"

    private val HUYA_URL_REGEX = Regex("""(?:^|://)(?:www\.|m\.)?huya\.com/([^/?#]+)""", RegexOption.IGNORE_CASE)
    private val ROOM_ID_IN_HTML_REGEX = Regex(""""lProfileRoom"\s*:\s*(\d+)""")
    private val FALLBACK_ROOM_ID_REGEX = Regex(""""lRoomId"\s*:\s*(\d+)""")
    private val STREAM_NAME_FROM_URL_REGEX = Regex("""/([^/?#]+)\.(?:m3u8|flv)(?:\?|$)""", RegexOption.IGNORE_CASE)

    private val streamCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val lastGoodCdnBySlug = ConcurrentHashMap<String, String>()
    private val streamNameToSlug = ConcurrentHashMap<String, String>()

    private val client by lazy {
        HttpClient.okHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** 判断 URL 是否为虎牙直播房间链接（兼容 webview:// 前缀）。 */
    fun isHuyaUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val cleaned = stripWebviewPrefix(url.trim())
        val slug = HUYA_URL_REGEX.find(cleaned)?.groupValues?.getOrNull(1) ?: return false
        return slug.isNotBlank() && slug.lowercase() !in setOf("g", "l", "v", "download", "favicon.ico")
    }

    /** 去掉 webview:// 前缀，保留标准 http(s):// 链接。 */
    fun stripWebviewPrefix(url: String): String {
        return if (url.startsWith("webview://", ignoreCase = true)) {
            url.substring("webview://".length)
        } else {
            url
        }
    }

    /** 清除指定链接的流缓存（如遇到 403/过期时重签）。 */
    fun invalidate(rawUrl: String) {
        val slug = extractSlug(rawUrl) ?: return
        streamCache.remove(slug)
    }

    /**
     * 供 OkHttp 拦截器在 HLS 刷新遇到 403 时同步无感续签。
     */
    fun refreshHlsUrlBlocking(failedM3u8Url: String): String? {
        val streamName = STREAM_NAME_FROM_URL_REGEX.find(failedM3u8Url)?.groupValues?.getOrNull(1)
            ?: return null
        val slug = streamNameToSlug[streamName] ?: return null
        streamCache.remove(slug)
        val refreshed = resolveSync("https://www.huya.com/$slug", forceRefresh = true, preferHlsOnly = true)
            .getOrNull() ?: return null
        return if (refreshed.contains(".m3u8", ignoreCase = true)) refreshed else null
    }

    /**
     * 实时解码虎牙直播流，返回可播放的 HLS 或 FLV 地址。
     */
    suspend fun resolve(rawUrl: String): Result<String> = withContext(Dispatchers.IO) {
        resolveSync(rawUrl, forceRefresh = false, preferHlsOnly = false)
    }

    private fun resolveSync(
        rawUrl: String,
        forceRefresh: Boolean,
        preferHlsOnly: Boolean
    ): Result<String> {
        return try {
            val slug = extractSlug(rawUrl)
                ?: return Result.failure(IllegalArgumentException("无法识别虎牙房间号: $rawUrl"))

            val now = System.currentTimeMillis()
            if (!forceRefresh) {
                streamCache[slug]?.let { (ts, cachedUrl) ->
                    if (now - ts < STREAM_CACHE_EXPIRE_MS) {
                        return Result.success(cachedUrl)
                    }
                }
            }

            val numericRoomId = if (slug.all { it.isDigit() }) {
                slug
            } else {
                resolveNumericRoomIdFromPage(slug)
                    ?: return Result.failure(IllegalStateException("未找到虎牙房间号: $slug"))
            }

            val apiUrl = "https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=$numericRoomId"
            val req = Request.Builder()
                .url(apiUrl)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://m.huya.com/$numericRoomId")
                .header(PROBE_HEADER, "1")
                .build()

            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("虎牙接口返回 HTTP ${resp.code}"))
                }
                resp.body?.string().orEmpty()
            }
            if (body.isBlank()) {
                return Result.failure(IllegalStateException("虎牙接口返回空响应"))
            }

            val root = JsonParser.parseString(body).asJsonObject
            val apiStatus = root.get("status")?.asInt ?: -1
            if (apiStatus != 200) {
                val msg = root.get("message")?.asString ?: "status=$apiStatus"
                return Result.failure(IllegalStateException("虎牙解析失败: $msg"))
            }

            val data = root.getAsJsonObject("data")
                ?: return Result.failure(IllegalStateException("虎牙数据为空"))
            val liveStatus = data.get("liveStatus")?.asString.orEmpty()
            if (liveStatus != "ON") {
                return Result.failure(IllegalStateException("主播当前未开播 ($liveStatus)"))
            }

            val streamObj = data.getAsJsonObject("stream")
                ?: return Result.failure(IllegalStateException("未获取到直播流信息"))
            val baseList = streamObj.getAsJsonArray("baseSteamInfoList")
                ?: return Result.failure(IllegalStateException("直播线路列表为空"))

            val flvMaxBitRate = maxBitRateOf(streamObj.getAsJsonObject("flv")?.getAsJsonArray("rateArray"))
            val hlsMaxBitRate = maxBitRateOf(streamObj.getAsJsonObject("hls")?.getAsJsonArray("rateArray"))

            val orderedBases = orderBaseInfos(baseList)
            if (orderedBases.isEmpty()) {
                return Result.failure(IllegalStateException("无可用虎牙 CDN 线路"))
            }

            val preferredCdn = lastGoodCdnBySlug[slug]
            val sortedBases = if (preferredCdn != null) {
                orderedBases.sortedBy { if (it.get("sCdnType")?.asString == preferredCdn) 0 else 1 }
            } else {
                orderedBases
            }

            // 按协议分组排序：优先尝试各 CDN 的 HLS（同码率或高于 FLV 时），全部不可用再试 FLV
            val hlsCandidates = mutableListOf<Triple<String, Boolean, String>>()
            val flvCandidates = mutableListOf<Triple<String, Boolean, String>>()
            for (baseInfo in sortedBases) {
                val cdn = baseInfo.get("sCdnType")?.asString.orEmpty()
                val streamName = baseInfo.get("sStreamName")?.asString.orEmpty()
                if (streamName.isBlank()) continue
                streamNameToSlug[streamName] = slug

                buildStreamUrl(
                    baseUrl = baseInfo.get("sHlsUrl")?.asString,
                    streamName = streamName,
                    suffix = baseInfo.get("sHlsUrlSuffix")?.asString ?: "m3u8",
                    rawAntiCode = baseInfo.get("sHlsAntiCode")?.asString,
                    ratio = hlsMaxBitRate
                )?.let { hlsCandidates.add(Triple(it, true, cdn)) }
                if (hlsMaxBitRate > 0) {
                    buildStreamUrl(
                        baseUrl = baseInfo.get("sHlsUrl")?.asString,
                        streamName = streamName,
                        suffix = baseInfo.get("sHlsUrlSuffix")?.asString ?: "m3u8",
                        rawAntiCode = baseInfo.get("sHlsAntiCode")?.asString,
                        ratio = 0
                    )?.let { hlsCandidates.add(Triple(it, true, cdn)) }
                }

                if (!preferHlsOnly) {
                    buildStreamUrl(
                        baseUrl = baseInfo.get("sFlvUrl")?.asString,
                        streamName = streamName,
                        suffix = baseInfo.get("sFlvUrlSuffix")?.asString ?: "flv",
                        rawAntiCode = baseInfo.get("sFlvAntiCode")?.asString,
                        ratio = flvMaxBitRate
                    )?.let { flvCandidates.add(Triple(it, false, cdn)) }
                    if (flvMaxBitRate > 0) {
                        buildStreamUrl(
                            baseUrl = baseInfo.get("sFlvUrl")?.asString,
                            streamName = streamName,
                            suffix = baseInfo.get("sFlvUrlSuffix")?.asString ?: "flv",
                            rawAntiCode = baseInfo.get("sFlvAntiCode")?.asString,
                            ratio = 0
                        )?.let { flvCandidates.add(Triple(it, false, cdn)) }
                    }
                }
            }

            // 同码率或 FLV 码率更高时优先 FLV（huya_tv 下 FLV 单连接可持续推流且无 HLS 限频）；仅 HLS 码率严格更高时先试 HLS
            val candidates = if (!preferHlsOnly && (flvMaxBitRate >= hlsMaxBitRate || hlsCandidates.isEmpty()) && flvCandidates.isNotEmpty()) {
                flvCandidates + hlsCandidates
            } else {
                hlsCandidates + flvCandidates
            }

            var finalUrl: String? = null
            for ((url, isHls, cdn) in candidates) {
                val skipTsProbe = isHls && cdn.isNotEmpty() && cdn == preferredCdn && !forceRefresh
                if (probePlayable(url, isHls, skipTsProbe)) {
                    finalUrl = url
                    if (cdn.isNotEmpty()) lastGoodCdnBySlug[slug] = cdn
                    break
                }
            }
            if (finalUrl == null) {
                finalUrl = candidates.firstOrNull()?.first
                    ?: return Result.failure(IllegalStateException("未拼接出有效的 HLS/FLV 链接"))
            }

            Log.i(
                TAG,
                "resolved room=$numericRoomId hlsMax=$hlsMaxBitRate flvMax=$flvMaxBitRate -> ${finalUrl.substringBefore("?")}"
            )
            streamCache[slug] = System.currentTimeMillis() to finalUrl
            Result.success(finalUrl)
        } catch (t: Throwable) {
            Log.e(TAG, "resolve failed: ${t.message}", t)
            Result.failure(t)
        }
    }

    private fun extractSlug(rawUrl: String): String? {
        val cleaned = stripWebviewPrefix(rawUrl.trim())
        return HUYA_URL_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun resolveNumericRoomIdFromPage(slug: String): String? {
        val req = Request.Builder()
            .url("https://m.huya.com/$slug")
            .header("User-Agent", USER_AGENT)
            .header(PROBE_HEADER, "1")
            .build()
        val html = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string().orEmpty()
        }
        return ROOM_ID_IN_HTML_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: FALLBACK_ROOM_ID_REGEX.find(html)?.groupValues?.getOrNull(1)
    }

    private fun orderBaseInfos(baseList: JsonArray): List<JsonObject> {
        val list = mutableListOf<JsonObject>()
        for (el in baseList) {
            val obj = el.asJsonObject ?: continue
            val sName = obj.get("sStreamName")?.asString.orEmpty()
            val hasHls = !obj.get("sHlsUrl")?.asString.isNullOrBlank()
            val hasFlv = !obj.get("sFlvUrl")?.asString.isNullOrBlank()
            if (sName.isNotBlank() && (hasHls || hasFlv)) {
                list.add(obj)
            }
        }
        val priority = mapOf("TX" to 0, "AL" to 1, "HS" to 2, "HW" to 3)
        return list.sortedBy { obj ->
            val cdn = obj.get("sCdnType")?.asString?.uppercase().orEmpty()
            priority[cdn] ?: 10
        }
    }

    /**
     * 快速探测候选流是否真实可用（HLS 需 m3u8 与首条 ts 分片均 200；FLV 需响应 200）。
     */
    private fun probePlayable(url: String, isHls: Boolean, skipTsProbe: Boolean = false): Boolean {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", STREAM_USER_AGENT)
                .header("Referer", "https://www.huya.com/")
                .header(PROBE_HEADER, "1")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "probe reject HTTP ${resp.code}: ${url.substringBefore("?")}")
                    return false
                }
                if (!isHls || skipTsProbe) return true

                val m3u8Text = resp.body?.string().orEmpty()
                val firstEntry = m3u8Text.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: return false
                var segUrl = resolveSegmentUrl(url, firstEntry)
                if (segUrl.contains(".m3u8", ignoreCase = true)) {
                    val subReq = Request.Builder()
                        .url(segUrl)
                        .header("User-Agent", USER_AGENT)
                        .header("Referer", "https://www.huya.com/")
                        .header(PROBE_HEADER, "1")
                        .build()
                    val subEntry = client.newCall(subReq).execute().use { subResp ->
                        if (!subResp.isSuccessful) {
                            Log.w(TAG, "probe sub-m3u8 reject HTTP ${subResp.code}: ${segUrl.substringBefore("?")}")
                            return false
                        }
                        subResp.body?.string().orEmpty().lineSequence()
                            .map { it.trim() }
                            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    } ?: return false
                    segUrl = resolveSegmentUrl(segUrl, subEntry)
                }
                val segReq = Request.Builder()
                    .url(segUrl)
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", "https://www.huya.com/")
                    .header(PROBE_HEADER, "1")
                    .build()
                client.newCall(segReq).execute().use { segResp ->
                    if (!segResp.isSuccessful) {
                        Log.w(TAG, "probe ts reject HTTP ${segResp.code}: ${segUrl.substringBefore("?")}")
                    }
                    segResp.isSuccessful
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "probe error: ${t.message}")
            false
        }
    }

    private fun resolveSegmentUrl(baseUrl: String, segment: String): String {
        if (segment.startsWith("http://", ignoreCase = true) || segment.startsWith("https://", ignoreCase = true)) {
            return segment
        }
        val parsed = Uri.parse(baseUrl)
        val basePath = parsed.path?.substringBeforeLast("/", "") ?: ""
        val path = if (segment.startsWith("/")) segment else "$basePath/$segment"
        return "${parsed.scheme}://${parsed.encodedAuthority}$path"
    }

    private fun maxBitRateOf(rateArray: JsonArray?): Int {
        if (rateArray == null) return 0
        var maxRate = 0
        for (el in rateArray) {
            val rate = el.asJsonObject?.get("iBitRate")?.asInt ?: 0
            if (rate > maxRate) maxRate = rate
        }
        return maxRate
    }

    private fun buildStreamUrl(
        baseUrl: String?,
        streamName: String,
        suffix: String,
        rawAntiCode: String?,
        ratio: Int
    ): String? {
        if (baseUrl.isNullOrBlank() || rawAntiCode.isNullOrBlank()) return null
        val signedQuery = recomputeAntiCode(rawAntiCode, streamName) ?: return null
        val cleanBase = baseUrl.trimEnd('/')
        val ratioSuffix = if (ratio > 0) "&ratio=$ratio" else ""
        return "$cleanBase/$streamName.$suffix?$signedQuery$ratioSuffix"
    }

    /**
     * 按虎牙 tars_mp 规则重算防盗链参数（使用随机 13 位 uid 与当前客户端版本 sv）。
     */
    private fun recomputeAntiCode(rawAntiCode: String, streamName: String): String? {
        val params = parseQueryParams(rawAntiCode)
        val fmEncoded = params["fm"] ?: return null
        val ctype = "huya_tv"
        val t = "100"
        val fs = params["fs"] ?: "bgct"

        val fmRaw = try {
            String(Base64.decode(fmEncoded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Throwable) {
            return null
        }
        val uPrefix = fmRaw.substringBefore("_")
        if (uPrefix.isBlank()) return null

        val uid = Random.nextLong(1_400_000_000_000L, 1_500_000_000_000L)
        val seqId = (System.currentTimeMillis() + uid).toString()
        val wsTime = ((System.currentTimeMillis() / 1000L) + 21600L).toString(16)
        val hash0 = md5Hex("$seqId|$ctype|$t")
        val wsSecret = md5Hex("${uPrefix}_${uid}_${streamName}_${hash0}_$wsTime")

        val out = linkedMapOf(
            "wsSecret" to wsSecret,
            "wsTime" to wsTime,
            "seqid" to seqId,
            "ctype" to ctype,
            "ver" to "1",
            "fs" to fs,
            "t" to t,
            "u" to uid.toString()
        )
        return out.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            result[k] = v
        }
        return result
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
