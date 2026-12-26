package com.blyen.ytv.requests

import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object ZbtyResolver {
    private const val TAG = "ZbtyResolver"
    private const val BLACKLIST_URL = "https://ytv1.ccwu.cc/output/zbty_blacklist.txt"
    private const val CACHE_EXPIRE_MS = 10 * 60 * 1000L
    private const val STREAM_CACHE_EXPIRE_MS = 60 * 1000L

    private val DETAIL_REGEX = Regex("""360zbty\.com/detail/(\d+)/(\d+)/(\d+)""")
    private val LIVES_REGEX = Regex("""360zbty\.com/lives/(\d+)""")

    // 本地内置黑名单关键词（覆盖绝大部分跳舞/擦边女主播昵称特征）
    private val DEFAULT_BLOCKED_KEYWORDS = listOf(
        "奶", "黑丝", "翘臀", "舞", "妻", "妹", "猫", "妈", "宝贝",
        "慧", "妍", "豆", "桃", "喜", "柒", "哈妹", "闪闪", "北北",
        "雨沫", "貂蝉", "媛媛"
    )

    // 本地内置已知跳舞/擦边女主播 ID 库（member_id / uid）
    private val DEFAULT_BLOCKED_IDS = setOf(
        "1245274", // 热舞恩慧
        "2747586", // 奶茶妹🥤
        "1301456", // 闪闪✨
        "2769211", // 妍儿
        "1245367", // 红豆吖
        "1981713", // 大奶冰冰
        "2735707", // 翘臀桃桃
        "1245511", // 北北
        "1862142", // 雨沫11
        "1245265", // 貂蝉
        "160873",  // 大奶诗诗
        "1301189", // 舞动多多
        "1245548", // 黑丝媳妇。
        "1245318", // 小野猫
        "1245284", // 酥妻
        "2743470", // 小妈
        "1245218", // 大橙子🍊
        "1300921", // 喜宝
        "2739290", // 柒柒
        "2131339", // 舞动给给
        "1245311", // 桃子宝贝
        "1244133"  // 哈妹
    )

    data class BlacklistRules(
        val blockedIds: Set<String>,
        val blockedKeywords: Set<String>
    )

    data class MatchStream(
        val streamUrl: String,
        val matchName: String,
        val homeTeam: String
    )

    data class ResolvedResult(
        val streamUrl: String,
        val matchName: String
    )

    @Volatile
    private var cachedRules: BlacklistRules? = null
    private var lastFetchTime: Long = 0L

    private val categoryStreamsCache = ConcurrentHashMap<String, Pair<Long, List<MatchStream>>>()

    private val client by lazy {
        HttpClient.okHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 获取黑名单规则。若远程获取失败（404、网络错误等），返回 Failure，调用方不再去获取直播源。
     */
    private fun getBlacklistRules(): Result<BlacklistRules> {
        val now = System.currentTimeMillis()
        val cached = cachedRules
        if (cached != null && (now - lastFetchTime) < CACHE_EXPIRE_MS) {
            return Result.success(cached)
        }

        val request = Request.Builder()
            .url(BLACKLIST_URL)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36")
            .header("Accept", "text/plain, */*")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    cachedRules = null
                    return Result.failure(IOException("未获取到黑名单配置 (HTTP ${response.code})"))
                }
                val body = response.body?.string()
                    ?: return Result.failure(IOException("黑名单响应为空"))

                val ids = mutableSetOf<String>()
                val keywords = mutableSetOf<String>()

                for (rawLine in body.lines()) {
                    val clean = rawLine.substringBefore("#").trim()
                    if (clean.isEmpty()) continue

                    // 纯数字归为主播 ID，其余归为昵称包含字
                    if (clean.all { it.isDigit() }) {
                        ids.add(clean)
                    } else {
                        keywords.add(clean)
                    }
                }

                val rules = BlacklistRules(
                    blockedIds = DEFAULT_BLOCKED_IDS + ids,
                    blockedKeywords = (DEFAULT_BLOCKED_KEYWORDS + keywords).toSet()
                )
                cachedRules = rules
                lastFetchTime = now
                Log.i(TAG, "已成功获取黑名单: ${rules.blockedIds.size} 个ID, ${rules.blockedKeywords.size} 个关键词")
                Result.success(rules)
            }
        } catch (e: Exception) {
            cachedRules = null
            Log.e(TAG, "获取黑名单失败: ${e.message}", e)
            Result.failure(IOException("获取黑名单失败: ${e.message}", e))
        }
    }

    /**
     * 判断主播是否在黑名单中（ID匹配 或 昵称包含黑名单关键字）
     */
    private fun isBlacklisted(memberId: String?, nickname: String?, blockedIds: Set<String>, blockedKeywords: Set<String>): Boolean {
        if (!memberId.isNullOrBlank() && blockedIds.contains(memberId)) {
            return true
        }
        if (!nickname.isNullOrBlank()) {
            for (keyword in blockedKeywords) {
                if (nickname.contains(keyword, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * 判断给定 URL 是否为 360 体育详情页或分类列表页地址
     */
    fun is360Url(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return DETAIL_REGEX.containsMatchIn(url) || LIVES_REGEX.containsMatchIn(url)
    }

    /**
     * 同步从内存缓存中获取指定分类/线路的对阵名称
     */
    fun getCachedMatchName(rawUrl: String?, index: Int): String? {
        if (rawUrl.isNullOrBlank()) return null
        val match = LIVES_REGEX.find(rawUrl) ?: return null
        val catId = match.groupValues[1]
        val list = categoryStreamsCache[catId]?.second ?: return null
        if (list.isEmpty()) return null
        val item = list.getOrNull(index % list.size)
        return item?.matchName?.takeIf { it.isNotBlank() }
    }

    /**
     * 异步获取指定分类所有线路的对阵名称列表（若缓存有效直接返回，否则请求接口刷新）
     */
    suspend fun getMatchNames(rawUrl: String?): List<String> = withContext(Dispatchers.IO) {
        if (rawUrl.isNullOrBlank()) return@withContext emptyList()
        val match = LIVES_REGEX.find(rawUrl) ?: return@withContext emptyList()
        val catId = match.groupValues[1]
        val cached = categoryStreamsCache[catId]
        val now = System.currentTimeMillis()
        if (cached != null && (now - cached.first) < STREAM_CACHE_EXPIRE_MS && cached.second.isNotEmpty()) {
            return@withContext cached.second.map { it.matchName }
        }
        val res = resolveLivesCategory(catId, 0)
        if (res.isSuccess) {
            val updated = categoryStreamsCache[catId]?.second ?: emptyList()
            return@withContext updated.map { it.matchName }
        }
        emptyList()
    }

    /**
     * 异步解析 360 体育地址，返回真实 M3U8 流地址与赛事对阵名称。
     */
    suspend fun resolveWithInfo(rawUrl: String, index: Int = 0): Result<ResolvedResult> = withContext(Dispatchers.IO) {
        try {
            // 1. 分类列表处理（如 lives/2, lives/3, lives/99）
            val livesMatch = LIVES_REGEX.find(rawUrl)
            if (livesMatch != null) {
                val catId = livesMatch.groupValues[1]
                return@withContext resolveLivesCategory(catId, index)
            }

            // 2. 单个详情页处理（如 detail/1/3000515/2737514）
            val detailMatch = DETAIL_REGEX.find(rawUrl)
            if (detailMatch != null) {
                val sportType = detailMatch.groupValues[1]
                val matchId = detailMatch.groupValues[2]
                val memberId = detailMatch.groupValues[3]
                return@withContext resolveSingleDetail(sportType, matchId, memberId)
            }

            Result.failure(IllegalArgumentException("无法识别的360体育URL格式: $rawUrl"))
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to resolve 360 stream: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * 异步解析 360 体育地址，返回真实 M3U8 流地址（向下兼容旧调用）。
     */
    suspend fun resolve(rawUrl: String, index: Int = 0): Result<String> {
        return resolveWithInfo(rawUrl, index).map { it.streamUrl }
    }

    /**
     * 解析分类列表（如足球2、篮球3、其他99），取前10场比赛中由 index 指定的直播流
     */
    private fun resolveLivesCategory(catId: String, index: Int): Result<ResolvedResult> {
        val now = System.currentTimeMillis()
        val cached = categoryStreamsCache[catId]
        if (cached != null && (now - cached.first) < STREAM_CACHE_EXPIRE_MS && cached.second.isNotEmpty()) {
            val list = cached.second
            val selected = list[index % list.size]
            Log.d(TAG, "Using cached streams for cat $catId (index=$index): ${selected.streamUrl}, match=${selected.matchName}")
            return Result.success(ResolvedResult(selected.streamUrl, selected.matchName))
        }

        // 1. 如果获取不到黑名单，不去获取源
        val rulesResult = getBlacklistRules()
        if (rulesResult.isFailure) {
            val err = rulesResult.exceptionOrNull() ?: IOException("未获取到黑名单，已阻断获取源")
            Log.w(TAG, "未获取到黑名单，取消获取直播源: ${err.message}")
            return Result.failure(err)
        }
        val rules = rulesResult.getOrThrow()

        // 2. 成功获取黑名单后，才请求直播列表接口获取源
        val apiUrl = "https://m.360zbty.com/api/web/live_lists/$catId"
        Log.d(TAG, "Requesting lives list API: $apiUrl (line index: $index)")

        val request = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36")
            .header("Referer", "https://m.360zbty.com/lives/$catId")
            .header("Accept", "application/json, text/plain, */*")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (cached != null && cached.second.isNotEmpty()) {
                    val list = cached.second
                    val selected = list[index % list.size]
                    return Result.success(ResolvedResult(selected.streamUrl, selected.matchName))
                }
                return Result.failure(IOException("HTTP ${response.code}"))
            }
            val bodyStr = response.body?.string()
                ?: return Result.failure(IOException("响应体为空"))

            val json = try {
                JsonParser.parseString(bodyStr).asJsonObject
            } catch (e: Exception) {
                return Result.failure(IOException("JSON解析失败: ${e.message}", e))
            }

            if (json.has("code") && json.get("code").asInt != 200) {
                val msg = if (json.has("msg")) json.get("msg").asString else "接口返回异常"
                return Result.failure(IOException("接口错误: $msg"))
            }

            val data = if (json.has("data") && json.get("data").isJsonObject) {
                json.getAsJsonObject("data")
            } else {
                return Result.failure(IOException("接口数据为空"))
            }

            val list = when {
                data.has("data") && data.get("data").isJsonArray -> data.getAsJsonArray("data")
                data.has("list") && data.get("list").isJsonArray -> data.getAsJsonArray("list")
                else -> null
            }

            if (list == null || list.size() == 0) {
                return Result.failure(IOException("当前分类暂无正在直播的赛事"))
            }

            // 过滤提取未命中黑名单且具有可用流地址的候选主播列表
            val blockedIds = rules.blockedIds
            val blockedKeywords = rules.blockedKeywords

            val candidates = mutableListOf<MatchStream>()

            for (element in list) {
                if (element.isJsonObject) {
                    val item = element.asJsonObject

                    val memberId = when {
                        item.has("member_id") && !item.get("member_id").isJsonNull -> item.get("member_id").asString
                        item.has("uid") && !item.get("uid").isJsonNull -> item.get("uid").asString
                        item.has("center_member_id") && !item.get("center_member_id").isJsonNull -> item.get("center_member_id").asString
                        else -> null
                    }
                    val nickname = when {
                        item.has("nickname") && !item.get("nickname").isJsonNull -> item.get("nickname").asString
                        item.has("username") && !item.get("username").isJsonNull -> item.get("username").asString
                        else -> null
                    }

                    if (isBlacklisted(memberId, nickname, blockedIds, blockedKeywords)) {
                        Log.d(TAG, "跳过黑名单主播: $nickname ($memberId)")
                        continue
                    }

                    // 优先采用专为 TV 端设计的推流 screen_url_m3u8（无防盗链限制），其次再使用 stream / url
                    var s = if (item.has("screen_url_m3u8") && !item.get("screen_url_m3u8").isJsonNull) {
                        item.get("screen_url_m3u8").asString
                    } else null
                    if (s.isNullOrBlank() && item.has("stream") && !item.get("stream").isJsonNull) {
                        s = item.get("stream").asString
                    }
                    if (s.isNullOrBlank() && item.has("url") && !item.get("url").isJsonNull) {
                        s = item.get("url").asString
                    }
                    if (!s.isNullOrBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                        val homeTeam = if (item.has("home_team_zh") && !item.get("home_team_zh").isJsonNull) {
                            item.get("home_team_zh").asString.trim()
                        } else ""
                        val awayTeam = if (item.has("away_team_zh") && !item.get("away_team_zh").isJsonNull) {
                            item.get("away_team_zh").asString.trim()
                        } else ""

                        val matchName = when {
                            homeTeam.isNotEmpty() && awayTeam.isNotEmpty() -> "$homeTeam:$awayTeam"
                            homeTeam.isNotEmpty() -> homeTeam
                            awayTeam.isNotEmpty() -> awayTeam
                            else -> {
                                val league = if (item.has("league_name_zh") && !item.get("league_name_zh").isJsonNull) {
                                    item.get("league_name_zh").asString.trim()
                                } else ""
                                val nick = nickname?.trim().orEmpty()
                                if (league.isNotEmpty() && nick.isNotEmpty()) "$league-$nick"
                                else league.ifEmpty { nick }
                            }
                        }

                        candidates.add(MatchStream(s, matchName, homeTeam))
                    }
                }
            }

            // 组装10个源：主队(home_team_zh)尽量不重复
            val validStreams = mutableListOf<MatchStream>()
            val seenHomeTeams = mutableSetOf<String>()
            val duplicates = mutableListOf<MatchStream>()

            // 第1轮：优先收录不同主队的比赛流
            for (c in candidates) {
                if (c.homeTeam.isNotEmpty() && seenHomeTeams.add(c.homeTeam)) {
                    validStreams.add(c)
                    if (validStreams.size >= 10) break
                } else {
                    duplicates.add(c)
                }
            }

            // 第2轮：若不同比赛场次不足10场，用其他主播的备选流补充凑满10个
            if (validStreams.size < 10) {
                for (d in duplicates) {
                    if (!validStreams.any { it.streamUrl == d.streamUrl }) {
                        validStreams.add(d)
                        if (validStreams.size >= 10) break
                    }
                }
            }

            if (validStreams.isEmpty()) {
                return Result.failure(IOException("当前赛事暂无有效推流"))
            }

            categoryStreamsCache[catId] = Pair(now, validStreams)

            // 按线路索引选择（超出循环取可用线路）
            val selectedStream = validStreams[index % validStreams.size]
            Log.i(TAG, "Resolved category $catId match stream (index=$index): ${selectedStream.streamUrl}, match=${selectedStream.matchName}")
            return Result.success(ResolvedResult(selectedStream.streamUrl, selectedStream.matchName))
        }
    }

    /**
     * 单个详情页解析
     */
    private fun resolveSingleDetail(sportType: String, matchId: String, memberId: String): Result<ResolvedResult> {
        // 1. 如果获取不到黑名单，不去获取源
        val rulesResult = getBlacklistRules()
        if (rulesResult.isFailure) {
            val err = rulesResult.exceptionOrNull() ?: IOException("未获取到黑名单，已阻断获取源")
            Log.w(TAG, "未获取到黑名单，取消获取直播源: ${err.message}")
            return Result.failure(err)
        }
        val rules = rulesResult.getOrThrow()

        if (rules.blockedIds.contains(memberId)) {
            return Result.failure(IOException("主播已被拉黑，禁止播放"))
        }

        // 2. 校验通过后，才请求详情接口获取源
        val apiUrl = "https://m.360zbty.com/api/web/live_lists/$sportType/detail/$matchId?member_id=$memberId"
        Log.d(TAG, "Requesting detail API: $apiUrl")

        val request = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36")
            .header("Referer", "https://m.360zbty.com/detail/$sportType/$matchId/$memberId")
            .header("Accept", "application/json, text/plain, */*")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return Result.failure(IOException("HTTP ${response.code}"))
            }
            val bodyStr = response.body?.string()
                ?: return Result.failure(IOException("响应体为空"))

            val json = try {
                JsonParser.parseString(bodyStr).asJsonObject
            } catch (e: Exception) {
                return Result.failure(IOException("JSON解析失败: ${e.message}", e))
            }

            if (json.has("code") && json.get("code").asInt != 200) {
                val msg = if (json.has("msg")) json.get("msg").asString else "接口返回异常"
                return Result.failure(IOException("接口错误: $msg"))
            }

            val data = if (json.has("data") && json.get("data").isJsonObject) {
                json.getAsJsonObject("data")
            } else {
                return Result.failure(IOException("接口返回数据为空"))
            }

            var streamUrl: String? = null
            var homeTeam = ""
            var awayTeam = ""

            if (data.has("detail") && data.get("detail").isJsonObject) {
                val detail = data.getAsJsonObject("detail")
                if (detail.has("screen_url_m3u8") && !detail.get("screen_url_m3u8").isJsonNull) {
                    val s = detail.get("screen_url_m3u8").asString
                    if (s.isNotBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                        streamUrl = s
                    }
                }
                if (streamUrl.isNullOrBlank() && detail.has("stream") && !detail.get("stream").isJsonNull) {
                    val s = detail.get("stream").asString
                    if (s.isNotBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                        streamUrl = s
                    }
                }
                if (detail.has("home_team_zh") && !detail.get("home_team_zh").isJsonNull) {
                    homeTeam = detail.get("home_team_zh").asString.trim()
                }
                if (detail.has("away_team_zh") && !detail.get("away_team_zh").isJsonNull) {
                    awayTeam = detail.get("away_team_zh").asString.trim()
                }
            }

            if (streamUrl.isNullOrBlank() && data.has("more") && data.get("more").isJsonArray) {
                val moreArray = data.getAsJsonArray("more")
                for (item in moreArray) {
                    if (item.isJsonObject) {
                        val moreObj = item.asJsonObject
                        if (moreObj.has("screen_url_m3u8") && !moreObj.get("screen_url_m3u8").isJsonNull) {
                            val s = moreObj.get("screen_url_m3u8").asString
                            if (s.isNotBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                                streamUrl = s
                            }
                        }
                        if (streamUrl.isNullOrBlank() && moreObj.has("stream") && !moreObj.get("stream").isJsonNull) {
                            val s = moreObj.get("stream").asString
                            if (s.isNotBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                                streamUrl = s
                            }
                        }
                        if (!streamUrl.isNullOrBlank()) {
                            if (homeTeam.isEmpty() && moreObj.has("home_team_zh") && !moreObj.get("home_team_zh").isJsonNull) {
                                homeTeam = moreObj.get("home_team_zh").asString.trim()
                            }
                            if (awayTeam.isEmpty() && moreObj.has("away_team_zh") && !moreObj.get("away_team_zh").isJsonNull) {
                                awayTeam = moreObj.get("away_team_zh").asString.trim()
                            }
                            break
                        }
                    }
                }
            }

            if (streamUrl.isNullOrBlank()) {
                return Result.failure(IOException("主播未开播或信号中断"))
            }

            val matchName = if (homeTeam.isNotEmpty() && awayTeam.isNotEmpty()) "$homeTeam:$awayTeam" else homeTeam.ifEmpty { awayTeam }

            Log.i(TAG, "Resolved live stream: $streamUrl, match=$matchName")
            return Result.success(ResolvedResult(streamUrl, matchName))
        }
    }
}
