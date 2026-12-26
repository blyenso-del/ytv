package com.blyen.ytv.requests

import android.annotation.SuppressLint
import android.os.Build
import android.util.Log
import com.blyen.ytv.SP
import com.blyen.ytv.Utils.formatUrl
import okhttp3.ConnectionSpec
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.TlsVersion
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import androidx.core.net.toUri

object HttpClient {
    const val TAG = "HttpClient"

    private val clientCache = mutableMapOf<String?, OkHttpClient>()
    private val latestHuyaM3u8ByPath = ConcurrentHashMap<String, String>()

    val okHttpClient: OkHttpClient by lazy {
        getClientWithProxy()
    }

    internal val builder: OkHttpClient.Builder by lazy {
        createBuilder()
    }

    /**
     * 停掉所有在途请求，避免加载失败后仍狂拉分片拖死设备。
     *
     * 刻意**不** evictAll 连接池：狂拉分片来自 dispatcher 的在途请求，cancelAll 已完全覆盖；
     * 而 evictAll 关闭的是不产生流量的空闲连接，唯一实际效果是强制下次重新 TLS 握手。
     * 部分源站（如 iptv.852851.xyz）握手成功率仅约 60%，连接一旦建好却很稳定，
     * 主动清池会让每次换台/重试都撞上握手失败 → 单线路频道无源可换 → "加载失败"。
     * 复用不会用到坏连接：OkHttp 复用前会做健康检查，失效连接自动丢弃重建。
     */
    fun cancelAllCalls() {
        try {
            okHttpClient.dispatcher.cancelAll()
        } catch (e: Exception) {
            Log.w(TAG, "cancelAll dispatcher: ${e.message}")
        }
    }

    private fun getClientWithProxy(): OkHttpClient {
        clientCache[SP.proxy]?.let {
            return it
        }

        if (!SP.proxy.isNullOrEmpty()) {
            try {
                val proxyUri = formatUrl(SP.proxy!!).toUri()
                val proxyType = when (proxyUri.scheme) {
                    "http", "https" -> Proxy.Type.HTTP
                    "socks", "socks5" -> Proxy.Type.SOCKS
                    else -> null
                }
                proxyType?.let {
                    builder.proxy(Proxy(it, InetSocketAddress(proxyUri.host, proxyUri.port)))
                }
                Log.i(TAG, "apply proxy $proxyUri")
            } catch (e: Exception) {
                Log.e(TAG, "getClientWithProxy", e)
            }
        }

        val client = builder.build()
        clientCache[SP.proxy] = client
        return client
    }

    private fun createBuilder(): OkHttpClient.Builder {
        val trustManager = @SuppressLint("CustomX509TrustManager")
        object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(
                chain: Array<out java.security.cert.X509Certificate>?,
                authType: String?
            ) {
            }

            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(
                chain: Array<out java.security.cert.X509Certificate>?,
                authType: String?
            ) {
            }

            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> {
                return emptyArray()
            }
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), java.security.SecureRandom())

        return OkHttpClient.Builder()
            // 媒体流超时不宜过长，否则坏源会长时间占连接/内存；不设全局 callTimeout，避免 FLV/渐进式直播流被掐断
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .connectionSpecs(listOf(ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .dns(DnsCache())
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.header(HuyaResolver.PROBE_HEADER) != null) {
                    return@addInterceptor chain.proceed(
                        req.newBuilder().removeHeader(HuyaResolver.PROBE_HEADER).build()
                    )
                }
                val isHuyaM3u8 = req.url.host.contains("huya.com", ignoreCase = true) &&
                    req.url.encodedPath.endsWith(".m3u8", ignoreCase = true)
                val baseKey = if (isHuyaM3u8) "${req.url.scheme}://${req.url.host}${req.url.encodedPath}" else null
                var activeReq = req
                if (baseKey != null) {
                    val cachedLatest = latestHuyaM3u8ByPath[baseKey]
                    if (cachedLatest != null && cachedLatest != req.url.toString()) {
                        activeReq = req.newBuilder().url(cachedLatest).build()
                    }
                }
                val resp = chain.proceed(activeReq)
                if (isHuyaM3u8 && resp.code == 403) {
                    val refreshedUrl = HuyaResolver.refreshHlsUrlBlocking(activeReq.url.toString())
                    if (refreshedUrl != null) {
                        resp.close()
                        if (baseKey != null) {
                            latestHuyaM3u8ByPath[baseKey] = refreshedUrl
                        }
                        Log.i(TAG, "Huya HLS 403 silent renew -> ${refreshedUrl.substringBefore("?")}")
                        return@addInterceptor chain.proceed(activeReq.newBuilder().url(refreshedUrl).build())
                    }
                }
                val isHuyaFlv = (activeReq.url.host.contains("huya.com", ignoreCase = true) ||
                    activeReq.url.host.contains("huyagame.cn", ignoreCase = true)) &&
                    activeReq.url.encodedPath.endsWith(".flv", ignoreCase = true)
                if (isHuyaFlv && resp.isSuccessful && resp.body != null) {
                    return@addInterceptor patchHuyaFlvAudioFlag(resp)
                }
                resp
            }
            .apply { enableTls12OnPreLollipop() }
    }

    /**
     * 虎牙部分 FLV 流文件头第 5 字节（TypeFlags）误标为 0x01（仅视频），
     * 导致 Media3 FlvExtractor 跳过流内真实存在的 AAC 音轨。
     * 在前 5 字节修正 flags |= 0x04，随后零拷贝透传。
     */
    private fun patchHuyaFlvAudioFlag(resp: Response): Response {
        val rawBody = resp.body ?: return resp
        val originalSource = rawBody.source()
        val patchingSource = object : ForwardingSource(originalSource) {
            private val header = ByteArray(5)
            private var headerRead = 0
            private var headerEmitted = 0
            private var headerFinalized = false
            private var hitEof = false

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (byteCount <= 0L) return 0L
                if (headerFinalized && headerEmitted >= headerRead) {
                    return super.read(sink, byteCount)
                }
                if (!headerFinalized) {
                    val temp = Buffer()
                    while (headerRead < header.size && !hitEof) {
                        val n = super.read(temp, (header.size - headerRead).toLong())
                        if (n == -1L) {
                            hitEof = true
                            break
                        }
                        val readBytes = temp.readByteArray(n)
                        System.arraycopy(readBytes, 0, header, headerRead, readBytes.size)
                        headerRead += readBytes.size
                    }
                    if (headerRead == 5 &&
                        header[0] == 'F'.code.toByte() &&
                        header[1] == 'L'.code.toByte() &&
                        header[2] == 'V'.code.toByte() &&
                        header[3] == 1.toByte() &&
                        (header[4].toInt() and 0x04) == 0 &&
                        (header[4].toInt() and 0x01) != 0
                    ) {
                        val oldFlags = header[4].toInt() and 0xFF
                        header[4] = (oldFlags or 0x04).toByte()
                        Log.i(TAG, "Huya FLV header patched flags=0x%02x -> 0x%02x".format(oldFlags, header[4].toInt() and 0xFF))
                    }
                    headerFinalized = true
                }
                val remaining = headerRead - headerEmitted
                if (remaining > 0) {
                    val toWrite = minOf(byteCount, remaining.toLong()).toInt()
                    sink.write(header, headerEmitted, toWrite)
                    headerEmitted += toWrite
                    return toWrite.toLong()
                }
                return if (hitEof) -1L else super.read(sink, byteCount)
            }
        }
        val wrappedBody = object : ResponseBody() {
            private val buffered: BufferedSource = patchingSource.buffer()
            override fun contentType(): MediaType? = rawBody.contentType()
            override fun contentLength(): Long = rawBody.contentLength()
            override fun source(): BufferedSource = buffered
            override fun close() = rawBody.close()
        }
        return resp.newBuilder().body(wrappedBody).build()
    }

    private fun OkHttpClient.Builder.enableTls12OnPreLollipop() {
        if (Build.VERSION.SDK_INT < 22) {
            try {
                val sslContext = SSLContext.getInstance("TLSv1.2")
                sslContext.init(null, null, java.security.SecureRandom())

                val trustManagerFactory = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm()
                )
                trustManagerFactory.init(null as KeyStore?)
                val trustManagers = trustManagerFactory.trustManagers
                val trustManager = trustManagers[0] as X509TrustManager

                sslSocketFactory(Tls12SocketFactory(sslContext.socketFactory), trustManager)
                connectionSpecs( listOf(
                    ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                        .tlsVersions(TlsVersion.TLS_1_2)
                        .build(),
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT
                )
                )
            } catch (e: Exception) {
                Log.e(TAG, "enableTls12OnPreLollipop", e)
            }
        }
    }
}