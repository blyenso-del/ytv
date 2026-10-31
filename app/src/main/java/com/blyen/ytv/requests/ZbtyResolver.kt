package com.blyen.ytv.requests

import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

object ZbtyResolver {
    private const val TAG = "ZbtyResolver"
    private val DETAIL_REGEX = Regex("""360zbty\.com/detail/(\d+)/(\d+)/(\d+)""")
    private val LIVES_REGEX = Regex("""360zbty\.com/lives/(\d+)""")

    private val client by lazy {
        HttpClient.okHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 判断给定 URL 是否为 360 体育详情页或分类列表页地址
     */
    fun is360Url(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return DETAIL_REGEX.containsMatchIn(url) || LIVES_REGEX.containsMatchIn(url)
    }

    /**
     * 异步解析 360 体育地址，返回真实 M3U8 流地址。
     * 支持详情页（detail）和分类列表页（lives/2, lives/3, lives/99）。
     * 分类列表页根据 index（线路序号 0, 1, 2）返回对应前 3 场比赛的直播流。
     * 内置切换到 Dispatchers.IO 异步执行，绝不阻塞主线程。
     */
    suspend fun resolve(rawUrl: String, index: Int = 0): Result<String> = withContext(Dispatchers.IO) {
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
     * 解析分类列表（如足球2、篮球3、其他99），取前3场比赛中由 index 指定的直播流
     */
    private fun resolveLivesCategory(catId: String, index: Int): Result<String> {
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

            // 过滤提取具有可用流地址的比赛列表（取前 3 场）
            val validStreams = mutableListOf<String>()
            for (element in list) {
                if (element.isJsonObject) {
                    val item = element.asJsonObject
                    var s = if (item.has("stream")) item.get("stream").asString else null
                    if (s.isNullOrBlank() && item.has("screen_url_m3u8")) {
                        s = item.get("screen_url_m3u8").asString
                    }
                    if (s.isNullOrBlank() && item.has("url")) {
                        s = item.get("url").asString
                    }
                    if (!s.isNullOrBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                        validStreams.add(s)
                    }
                }
                if (validStreams.size >= 3) break
            }

            if (validStreams.isEmpty()) {
                return Result.failure(IOException("当前赛事暂无有效推流"))
            }

            // 按线路索引选择（超出循环取可用线路）
            val selectedStream = validStreams[index % validStreams.size]
            Log.i(TAG, "Resolved category $catId match stream (index=$index): $selectedStream")
            return Result.success(selectedStream)
        }
    }

    /**
     * 单个详情页解析
     */
    private fun resolveSingleDetail(sportType: String, matchId: String, memberId: String): Result<String> {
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

            if (data.has("detail") && data.get("detail").isJsonObject) {
                val detail = data.getAsJsonObject("detail")
                if (detail.has("stream")) {
                    val s = detail.get("stream").asString
                    if (s.isNotBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                        streamUrl = s
                    }
                }
            }

            if (streamUrl.isNullOrBlank() && data.has("more") && data.get("more").isJsonArray) {
                val moreArray = data.getAsJsonArray("more")
                for (item in moreArray) {
                    if (item.isJsonObject) {
                        val moreObj = item.asJsonObject
                        if (moreObj.has("stream")) {
                            val s = moreObj.get("stream").asString
                            if (s.isNotBlank() && (s.startsWith("http://") || s.startsWith("https://"))) {
                                streamUrl = s
                                break
                            }
                        }
                    }
                }
            }

            if (streamUrl.isNullOrBlank()) {
                return Result.failure(IOException("主播未开播或信号中断"))
            }

            Log.i(TAG, "Resolved live stream: $streamUrl")
            return Result.success(streamUrl)
        }
    }
}
