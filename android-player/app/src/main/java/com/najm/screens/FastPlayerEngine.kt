package com.najm.screens

import android.content.Context
import android.net.Uri
import android.util.Log
import android.util.LruCache
import android.webkit.WebResourceResponse
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.rtmp.RtmpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.smoothstreaming.SsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.FilterInputStream
import java.net.InetAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * محرك تشغيل أندرويد حقيقي (Google ExoPlayer / AndroidX Media3):
 * - يدعم HLS (.m3u8), MPEG-DASH (.mpd), SmoothStreaming (.ism), RTSP, RTMP, UDP/RTP,
 *   MPEG-TS (.ts/.m2ts), FLV, MP4, MKV, WEBM وروابط Xtream Codes
 * - يدعم ترويسات User-Agent و Referer و Origin و Cookie (الافتراضية والممررة عبر الرابط)
 * - يعالج التحويل بين .m3u8 و .ts وتبديل User-Agent تلقائياً عند فشل القنوات
 * - يضبط LiveConfiguration و DefaultLoadControl لتشغيل H265/HEVC والبث المباشر دون شاشة سوداء
 */
@OptIn(UnstableApi::class)
object FastPlayerEngine {

    private const val TAG = "NajmPlayerEngine"

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    const val FALLBACK_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"

    enum class StreamKind {
        HLS, DASH, SMOOTH_STREAMING, RTSP, PROGRESSIVE, UNKNOWN
    }

    enum class RecoveryAction {
        BEHIND_LIVE_WINDOW,
        FALLBACK_HLS,
        FALLBACK_ALT_URL,
        FALLBACK_ALT_UA,
        RECONNECT,
        FATAL
    }

    data class StreamRequest(
        val url: String,
        val userAgent: String,
        val headers: Map<String, String>
    )

    private data class CachedKind(val kind: StreamKind, val expiresAtMs: Long)

    private val ALLOWED_SCHEMES = setOf("http", "https", "rtsp", "rtmp", "udp", "rtp")
    private val formatRamCache = LruCache<String, CachedKind>(300)
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    const val MAX_AUTO_RECONNECTS = 3

    @Volatile
    private var prewarmCall: Call? = null

    private val sessionCookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val existing = store[url.host].orEmpty().associateBy { it.name }.toMutableMap()
            cookies.forEach { existing[it.name] = it }
            store[url.host] = existing.values.toList()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val list = store[url.host] ?: return emptyList()
            val valid = list.filter { it.expiresAt >= now && it.matches(url) }
            if (valid.size != list.size) {
                store[url.host] = valid
            }
            return valid
        }
    }

    val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(sessionCookieJar)
            .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
            .connectTimeout(12_000, TimeUnit.MILLISECONDS)
            .readTimeout(25_000, TimeUnit.MILLISECONDS)
            .writeTimeout(10_000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val smartLoadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(2) {
        override fun getMinimumLoadableRetryCount(dataType: Int): Int = 2

        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val ex = loadErrorInfo.exception
            if (ex is HttpDataSource.InvalidResponseCodeException) {
                val code = ex.responseCode
                if (code == 400 || code == 401 || code == 403 || code == 404 || code == 406 || code == 410) {
                    return C.TIME_UNSET
                }
            }
            return when (loadErrorInfo.errorCount) {
                1 -> 400L
                2 -> 900L
                else -> C.TIME_UNSET
            }
        }
    }

    fun parseStreamRequest(rawUrl: String?, overrideUserAgent: String? = null): StreamRequest {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return StreamRequest("", overrideUserAgent ?: DEFAULT_USER_AGENT, emptyMap())
        }

        val pipeIdx = trimmed.indexOf('|')
        val baseUrl = if (pipeIdx >= 0) trimmed.substring(0, pipeIdx).trim() else trimmed
        val headerPart = if (pipeIdx >= 0) trimmed.substring(pipeIdx + 1).trim() else ""

        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "*/*"
        headers["Connection"] = "keep-alive"

        var ua = overrideUserAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT

        if (headerPart.isNotEmpty()) {
            headerPart.split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val rawKey = decodeHeaderValue(pair.substring(0, eq)).trim()
                    val rawVal = decodeHeaderValue(pair.substring(eq + 1)).trim()
                    if (rawKey.isNotEmpty() && rawVal.isNotEmpty()) {
                        when {
                            rawKey.equals("user-agent", ignoreCase = true) -> {
                                if (overrideUserAgent.isNullOrBlank()) ua = rawVal
                            }
                            rawKey.equals("referer", ignoreCase = true) ||
                            rawKey.equals("referrer", ignoreCase = true) -> {
                                headers["Referer"] = rawVal
                                if (!headers.containsKey("Origin")) {
                                    deriveOrigin(rawVal)?.let { headers["Origin"] = it }
                                }
                            }
                            rawKey.equals("origin", ignoreCase = true) -> {
                                headers["Origin"] = rawVal
                            }
                            rawKey.equals("cookie", ignoreCase = true) -> {
                                headers["Cookie"] = rawVal
                            }
                            else -> {
                                headers[rawKey] = rawVal
                            }
                        }
                    }
                }
            }
        }

        return StreamRequest(baseUrl, ua, headers)
    }

    private fun decodeHeaderValue(v: String): String {
        return try {
            URLDecoder.decode(v, "UTF-8")
        } catch (_: Throwable) {
            v
        }
    }

    private fun deriveOrigin(referer: String): String? {
        return try {
            val uri = Uri.parse(referer)
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            val port = uri.port
            if (port != -1) "$scheme://$host:$port" else "$scheme://$host"
        } catch (_: Throwable) {
            null
        }
    }

    fun isAllowedStreamUrl(rawUrl: String?): Boolean {
        val base = parseStreamRequest(rawUrl).url
        if (base.isEmpty() || base.length > 4096) return false
        val scheme = Uri.parse(base).scheme?.lowercase().orEmpty()
        return scheme in ALLOWED_SCHEMES
    }

    fun buildAlternateXtreamUrl(rawUrl: String): String? {
        val req = parseStreamRequest(rawUrl)
        val base = req.url
        val pipeSuffix = rawUrl.indexOf('|').let { if (it >= 0) rawUrl.substring(it) else "" }
        val qIdx = base.indexOf('?')
        val path = if (qIdx >= 0) base.substring(0, qIdx) else base
        val query = if (qIdx >= 0) base.substring(qIdx) else ""
        val lower = path.lowercase()

        val swappedPath = when {
            lower.endsWith(".m3u8") -> path.dropLast(5) + ".ts"
            lower.endsWith(".ts") && lower.contains("/live/") -> path.dropLast(3) + ".m3u8"
            else -> null
        } ?: return null

        return swappedPath + query + pipeSuffix
    }

    fun classifyError(
        error: PlaybackException,
        currentKind: StreamKind,
        triedHlsFallback: Boolean,
        reconnectAttempt: Int,
        triedAltUrl: Boolean = false,
        triedAltUa: Boolean = false,
        hasAltUrl: Boolean = false
    ): RecoveryAction {
        Log.e(
            TAG,
            "classifyError code=${error.errorCodeName}(${error.errorCode}) kind=$currentKind " +
                "triedHls=$triedHlsFallback triedAltUrl=$triedAltUrl triedAltUa=$triedAltUa " +
                "attempt=$reconnectAttempt msg=${error.message}",
            error
        )

        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            return RecoveryAction.BEHIND_LIVE_WINDOW
        }

        val httpCode = findInvalidHttpStatus(error)
        if (httpCode != null) {
            Log.e(TAG, "HTTP status error from stream server: $httpCode")
            if ((httpCode == 403 || httpCode == 406) && !triedAltUa) {
                return RecoveryAction.FALLBACK_ALT_UA
            }
            if ((httpCode == 400 || httpCode == 403 || httpCode == 404 || httpCode == 406 || httpCode == 410) &&
                !triedAltUrl && hasAltUrl
            ) {
                return RecoveryAction.FALLBACK_ALT_URL
            }
            if (httpCode == 401 || httpCode == 403 || httpCode == 404 || httpCode == 410) {
                return RecoveryAction.FATAL
            }
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        ) {
            if (!triedHlsFallback && currentKind != StreamKind.HLS) {
                return RecoveryAction.FALLBACK_HLS
            }
            if (!triedAltUrl && hasAltUrl) {
                return RecoveryAction.FALLBACK_ALT_URL
            }
        }

        val isTransient = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> true
            else -> false
        }

        if (isTransient && reconnectAttempt < MAX_AUTO_RECONNECTS) {
            return RecoveryAction.RECONNECT
        }
        if (!triedAltUrl && hasAltUrl) {
            return RecoveryAction.FALLBACK_ALT_URL
        }
        return RecoveryAction.FATAL
    }

    private fun findInvalidHttpStatus(error: Throwable?): Int? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is HttpDataSource.InvalidResponseCodeException) {
                return cur.responseCode
            }
            cur = cur.cause
            depth++
        }
        return null
    }

    fun reconnectDelayMs(attemptIndex: Int): Long {
        return when (attemptIndex.coerceAtLeast(0)) {
            0 -> 700L
            1 -> 1400L
            else -> 2600L
        }
    }

    fun detectStreamKind(rawUrl: String): StreamKind {
        val url = parseStreamRequest(rawUrl).url
        val now = System.currentTimeMillis()
        formatRamCache.get(url)?.let { cached ->
            if (cached.expiresAtMs > now) return cached.kind
            formatRamCache.remove(url)
        }

        val clean = url.trim().substringBefore('#')
        val path = clean.substringBefore('?').lowercase()
        val query = clean.substringAfter('?', "").lowercase()
        val full = clean.lowercase()

        val kind = when {
            full.startsWith("rtsp://") -> StreamKind.RTSP
            path.endsWith(".m3u8") || path.endsWith(".m3u") ||
                path.contains("/hls/") ||
                query.contains("format=m3u8") || query.contains("type=m3u8") || query.contains("output=m3u8") ||
                full.contains(".m3u8") -> StreamKind.HLS
            path.endsWith(".mpd") || path.contains("/dash/") ||
                query.contains("format=mpd") || query.contains("type=dash") ||
                full.contains(".mpd") -> StreamKind.DASH
            path.endsWith(".ism") || path.contains(".ism/manifest") -> StreamKind.SMOOTH_STREAMING
            full.startsWith("rtmp://") || full.startsWith("udp://") || full.startsWith("rtp://") ||
                path.endsWith(".ts") || path.endsWith(".m2ts") || path.endsWith(".mts") ||
                path.endsWith(".flv") || path.endsWith(".mp4") || path.endsWith(".mkv") ||
                path.endsWith(".webm") || path.endsWith(".mov") || path.endsWith(".aac") ||
                path.endsWith(".mp3") || query.contains("output=ts") || query.contains("type=ts") -> StreamKind.PROGRESSIVE
            else -> StreamKind.UNKNOWN
        }

        if (kind != StreamKind.UNKNOWN) {
            formatRamCache.put(url, CachedKind(kind, now + CACHE_TTL_MS))
        }
        return kind
    }

    private fun detectKindFromResponse(contentType: String?, headBytes: ByteArray?): StreamKind {
        val ct = (contentType ?: "").lowercase()
        if (ct.contains("mpegurl") || ct.contains("x-mpegurl")) return StreamKind.HLS
        if (ct.contains("dash+xml")) return StreamKind.DASH
        if (ct.contains("mp2t") || ct.contains("flv") || ct.contains("video/mp4") || ct.contains("matroska") || ct.contains("webm")) {
            return StreamKind.PROGRESSIVE
        }
        if (headBytes != null && headBytes.isNotEmpty()) {
            val headText = String(headBytes, 0, minOf(headBytes.size, 64), Charsets.US_ASCII)
            if (headText.contains("#EXTM3U")) return StreamKind.HLS
            if (headText.contains("<MPD")) return StreamKind.DASH
            if (headBytes[0] == 0x47.toByte() || (headBytes.size >= 3 && headBytes[0] == 0x46.toByte() && headBytes[1] == 0x4c.toByte())) {
                return StreamKind.PROGRESSIVE
            }
        }
        return StreamKind.PROGRESSIVE
    }

    fun resolveStreamKindBlocking(rawUrl: String): StreamKind {
        val reqSpec = parseStreamRequest(rawUrl)
        val url = reqSpec.url
        val fast = detectStreamKind(url)
        if (fast != StreamKind.UNKNOWN) return fast
        if (!url.startsWith("http://") && !url.startsWith("https://")) return StreamKind.PROGRESSIVE

        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", reqSpec.userAgent)
            reqSpec.headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            okHttpClient.newCall(reqBuilder.build()).execute().use { res ->
                val finalUrl = res.request.url.toString()
                val redirectedKind = detectStreamKind(finalUrl)
                if (redirectedKind != StreamKind.UNKNOWN) {
                    formatRamCache.put(url, CachedKind(redirectedKind, System.currentTimeMillis() + CACHE_TTL_MS))
                    return redirectedKind
                }

                val ct = res.header("Content-Type")
                val ctLower = (ct ?: "").lowercase()
                if (ctLower.contains("mpegurl") || ctLower.contains("x-mpegurl")) {
                    formatRamCache.put(url, CachedKind(StreamKind.HLS, System.currentTimeMillis() + CACHE_TTL_MS))
                    return StreamKind.HLS
                }
                if (ctLower.contains("dash+xml")) {
                    formatRamCache.put(url, CachedKind(StreamKind.DASH, System.currentTimeMillis() + CACHE_TTL_MS))
                    return StreamKind.DASH
                }

                val bytes = res.body?.source()?.let { src ->
                    src.request(512)
                    val buf = src.buffer.clone()
                    val count = minOf(buf.size, 512L).toInt()
                    if (count > 0) buf.readByteArray(count.toLong()) else ByteArray(0)
                }
                val detected = detectKindFromResponse(ct, bytes)
                formatRamCache.put(url, CachedKind(detected, System.currentTimeMillis() + CACHE_TTL_MS))
                detected
            }
        } catch (t: Throwable) {
            Log.w(TAG, "resolveStreamKindBlocking fallback to PROGRESSIVE for $url: ${t.message}")
            StreamKind.PROGRESSIVE
        }
    }

    /**
     * تسخين DNS فقط بدون فتح اتصال بث حي حتى لا يستهلك حد الاتصالات المتزامنة في سيرفرات IPTV.
     */
    fun prewarm(rawUrl: String) {
        val url = parseStreamRequest(rawUrl).url
        if (!isAllowedStreamUrl(url)) return
        val host = Uri.parse(url).host ?: return
        Thread {
            try {
                Dns.SYSTEM.lookup(host)
                InetAddress.getByName(host)
            } catch (_: Throwable) {
            }
        }.start()
    }

    fun cancelActivePrewarm() {
        prewarmCall?.cancel()
        prewarmCall = null
    }

    fun clearTempMemory() {
        cancelActivePrewarm()
        formatRamCache.evictAll()
    }

    fun buildPlayer(context: Context, isLive: Boolean): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLive) 2500 else 5000,   // minBufferMs
                if (isLive) 15000 else 30000, // maxBufferMs
                if (isLive) 800 else 1000,    // bufferForPlaybackMs (ثابت لـ H265 و HLS/TS)
                if (isLive) 1500 else 2000    // bufferForPlaybackAfterRebufferMs
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(if (isLive) 3000 else 8000, false)
            .build()

        val trackSelector = DefaultTrackSelector(
            context,
            AdaptiveTrackSelection.Factory(
                2000,
                4000,
                4000,
                0.75f
            )
        ).apply {
            parameters = buildUponParameters()
                .setForceLowestBitrate(false)
                .setAllowVideoMixedMimeTypeSupport(true)
                .setAllowAudioMixedMimeTypeSupport(true)
                .build()
        }

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(2_500_000L)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(DefaultMediaSourceFactory(buildDataSourceFactory(context)))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .build()
    }

    private fun buildDataSourceFactory(
        context: Context,
        isRtmp: Boolean = false,
        userAgent: String = DEFAULT_USER_AGENT,
        extraHeaders: Map<String, String> = emptyMap()
    ): DataSource.Factory {
        if (isRtmp) {
            return RtmpDataSource.Factory()
        }
        val okHttpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(userAgent)
        if (extraHeaders.isNotEmpty()) {
            okHttpFactory.setDefaultRequestProperties(extraHeaders)
        }
        return DefaultDataSource.Factory(context, okHttpFactory)
    }

    fun buildMediaSource(
        context: Context,
        rawUrl: String,
        isLive: Boolean,
        resolvedKind: StreamKind = detectStreamKind(rawUrl.trim()),
        overrideUserAgent: String? = null
    ): MediaSource {
        cancelActivePrewarm()
        val req = parseStreamRequest(rawUrl, overrideUserAgent)
        val url = req.url
        val uri = Uri.parse(url)
        val kind = if (resolvedKind == StreamKind.UNKNOWN) StreamKind.PROGRESSIVE else resolvedKind
        val isRtmp = url.startsWith("rtmp://", ignoreCase = true)
        val dataSourceFactory = buildDataSourceFactory(
            context = context,
            isRtmp = isRtmp,
            userAgent = req.userAgent,
            extraHeaders = req.headers
        )

        Log.d(
            TAG,
            "buildMediaSource url=$url kind=$kind isLive=$isLive ua=${req.userAgent} headers=${req.headers.keys}"
        )

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(uri)

        return when (kind) {
            StreamKind.HLS -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                val hlsExtractorFactory = DefaultHlsExtractorFactory(
                    DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                        DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
                    true
                )
                HlsMediaSource.Factory(dataSourceFactory)
                    .setExtractorFactory(hlsExtractorFactory)
                    .setAllowChunklessPreparation(true)
                    .setLoadErrorHandlingPolicy(smartLoadErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.DASH -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
                DashMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(smartLoadErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.SMOOTH_STREAMING -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_SS)
                SsMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(smartLoadErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.RTSP -> {
                RtspMediaSource.Factory()
                    .setForceUseRtpTcp(true)
                    .setTimeoutMs(8000)
                    .setUserAgent(req.userAgent)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.PROGRESSIVE, StreamKind.UNKNOWN -> {
                val extractors = DefaultExtractorsFactory()
                    .setConstantBitrateSeekingEnabled(true)
                    .setTsExtractorFlags(
                        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                    )
                    .setTsExtractorMode(TsExtractor.MODE_MULTI_PMT)
                    .setTsExtractorTimestampSearchBytes(512 * 1024)

                ProgressiveMediaSource.Factory(dataSourceFactory, extractors)
                    .setLoadErrorHandlingPolicy(smartLoadErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
        }
    }

    fun interceptApiGet(url: String): WebResourceResponse? {
        val agents = arrayOf(DEFAULT_USER_AGENT, FALLBACK_USER_AGENT)
        for (attempt in agents.indices) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", agents[attempt])
                    .header("Accept", "application/json, text/plain, */*")
                    .build()
                val response = okHttpClient.newCall(req).execute()
                val body = response.body
                if (!response.isSuccessful || body == null) {
                    response.close()
                    if (attempt < agents.lastIndex) {
                        try { Thread.sleep(250L) } catch (_: InterruptedException) {}
                        continue
                    }
                    return null
                }
                val rawStream = body.byteStream()
                val wrappedStream = object : FilterInputStream(rawStream) {
                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            response.close()
                        }
                    }
                }
                val headers = mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Allow-Credentials" to "true",
                    "Cache-Control" to "no-store"
                )
                return WebResourceResponse(
                    "application/json",
                    "utf-8",
                    response.code,
                    response.message.ifBlank { "OK" },
                    headers,
                    wrappedStream
                )
            } catch (t: Throwable) {
                Log.w(TAG, "interceptApiGet attempt=$attempt failed for $url: ${t.message}")
                if (attempt < agents.lastIndex) {
                    try { Thread.sleep(250L) } catch (_: InterruptedException) {}
                }
            }
        }
        return null
    }

    fun fetchApiText(url: String): String {
        if (!isAllowedStreamUrl(url)) {
            return "{\"__error\":\"Invalid URL\"}"
        }
        val agents = arrayOf(DEFAULT_USER_AGENT, FALLBACK_USER_AGENT)
        var lastErr = "Connection failed"
        for (attempt in agents.indices) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", agents[attempt])
                    .header("Accept", "application/json, text/plain, */*")
                    .build()
                okHttpClient.newCall(req).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.isSuccessful && text.isNotBlank()) {
                        return text
                    }
                    lastErr = "HTTP ${response.code}"
                }
            } catch (t: Throwable) {
                lastErr = t.message ?: "Network error"
            }
            if (attempt < agents.lastIndex) {
                try { Thread.sleep(250L) } catch (_: InterruptedException) {}
            }
        }
        return "{\"__error\":${org.json.JSONObject.quote(lastErr)}}"
    }
}
