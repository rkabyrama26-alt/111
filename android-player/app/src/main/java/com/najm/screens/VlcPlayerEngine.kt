package com.najm.screens

import android.content.Context
import android.net.Uri
import android.util.Log
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * محرك VideoLAN LibVLC الأصلي المدمج داخل التطبيق:
 * - يدعم FFmpeg + MediaCodec Hardware/Software Fallback لتشغيل H265/HEVC و H264 و MPEG-TS و HLS و MKV و FLV و RTMP و RTSP و AC3/EAC3/DTS
 * - يعمل جنباً إلى جنب مع Google ExoPlayer (AndroidX Media3) مع تبديل تلقائي أو يدوي فوري
 */
object VlcPlayerEngine {

    private const val TAG = "NajmVlcEngine"
    private const val PREFS_NAME = "najm_player_prefs"
    private const val KEY_ENGINE_MODE = "native_engine_mode"

    enum class EngineMode(val id: String, val label: String) {
        AUTO("auto", "تلقائي"),
        LIBVLC("libvlc", "VLC"),
        EXOPLAYER("exoplayer", "ExoPlayer");

        companion object {
            fun fromString(raw: String?): EngineMode {
                return when (raw?.trim()?.lowercase()) {
                    "libvlc", "vlc" -> LIBVLC
                    "exoplayer", "exo" -> EXOPLAYER
                    else -> AUTO
                }
            }
        }
    }

    @Volatile
    private var sharedLibVlc: LibVLC? = null

    fun getPreferredMode(context: Context): EngineMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return EngineMode.fromString(prefs.getString(KEY_ENGINE_MODE, EngineMode.AUTO.id))
    }

    fun setPreferredMode(context: Context, rawMode: String?): EngineMode {
        val mode = EngineMode.fromString(rawMode)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENGINE_MODE, mode.id)
            .apply()
        return mode
    }

    fun initialEngineForMode(mode: EngineMode): EngineMode {
        // في الوضع التلقائي نبدأ بـ LibVLC لقوته في قنوات IPTV و H265/TS مع التحويل التلقائي لـ ExoPlayer عند الحاجة
        return when (mode) {
            EngineMode.EXOPLAYER -> EngineMode.EXOPLAYER
            EngineMode.LIBVLC, EngineMode.AUTO -> EngineMode.LIBVLC
        }
    }

    fun getOrCreateLibVlc(context: Context): LibVLC {
        sharedLibVlc?.let { existing ->
            if (!existing.isReleased) return existing
        }
        synchronized(this) {
            sharedLibVlc?.let { existing ->
                if (!existing.isReleased) return existing
            }
            val options = ArrayList<String>().apply {
                add("--network-caching=1200")
                add("--live-caching=1200")
                add("--file-caching=1000")
                add("--http-reconnect")
                add("--no-drop-late-frames")
                add("--no-skip-frames")
                add("--avcodec-fast")
                add("--no-stats")
            }
            return LibVLC(context.applicationContext, options).also { created ->
                created.setUserAgent("NajmScreens", FastPlayerEngine.DEFAULT_USER_AGENT)
                sharedLibVlc = created
            }
        }
    }

    fun createMediaPlayer(context: Context): MediaPlayer {
        val libVlc = getOrCreateLibVlc(context)
        return MediaPlayer(libVlc)
    }

    fun playStream(
        context: Context,
        mediaPlayer: MediaPlayer,
        rawUrl: String,
        isLive: Boolean,
        overrideUserAgent: String? = null
    ) {
        val libVlc = getOrCreateLibVlc(context)
        val req = FastPlayerEngine.parseStreamRequest(rawUrl, overrideUserAgent)
        libVlc.setUserAgent("NajmScreens", req.userAgent)

        val uri = Uri.parse(req.url)
        val media = Media(libVlc, uri)
        try {
            media.setHWDecoderEnabled(true, false)
            val cacheMs = if (isLive) 1200 else 1500
            media.addOption(":network-caching=$cacheMs")
            media.addOption(":live-caching=$cacheMs")
            media.addOption(":file-caching=$cacheMs")
            media.addOption(":http-reconnect")
            media.addOption(":http-user-agent=${req.userAgent}")
            req.headers["Referer"]?.let { ref ->
                media.addOption(":http-referrer=$ref")
            }
            if (req.url.startsWith("rtsp://", ignoreCase = true)) {
                media.addOption(":rtsp-tcp")
            }
            Log.d(TAG, "LibVLC playStream url=${req.url} isLive=$isLive ua=${req.userAgent}")
            mediaPlayer.media = media
        } finally {
            media.release()
        }
        mediaPlayer.play()
    }

    fun releaseShared() {
        synchronized(this) {
            try {
                sharedLibVlc?.release()
            } catch (_: Throwable) {
            }
            sharedLibVlc = null
        }
    }
}
