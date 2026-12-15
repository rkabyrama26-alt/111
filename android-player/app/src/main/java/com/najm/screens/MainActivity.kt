package com.najm.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "NajmMainActivity"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var inlineContainer: FrameLayout
    private lateinit var inlinePlayerView: PlayerView
    private lateinit var inlineVlcView: VLCVideoLayout
    private lateinit var inlineTouchLayer: View
    private lateinit var inlineLoadingGroup: LinearLayout
    private lateinit var inlineStatusText: TextView
    private lateinit var inlineErrorOverlay: LinearLayout
    private lateinit var inlineErrorText: TextView
    private lateinit var inlineBtnRetry: Button
    private lateinit var inlineBtnSwitchEngine: Button
    private lateinit var inlineOverlay: FrameLayout
    private lateinit var inlineTitle: TextView
    private lateinit var inlineBtnEngine: TextView
    private lateinit var inlineLiveBadge: TextView
    private lateinit var inlineBtnMute: ImageButton
    private lateinit var inlineBtnPlayPause: ImageButton
    private lateinit var inlineSeekRow: LinearLayout
    private lateinit var inlineBtnRew: ImageButton
    private lateinit var inlineSeekBar: SeekBar
    private lateinit var inlineBtnFwd: ImageButton
    private lateinit var inlineTimeText: TextView

    private var inlinePlayer: ExoPlayer? = null
    private var inlineVlcPlayer: MediaPlayer? = null
    private var vlcViewsAttached: Boolean = false
    private var currentEngine: VlcPlayerEngine.EngineMode = VlcPlayerEngine.EngineMode.LIBVLC
    private var triedCrossEngineFallback: Boolean = false
    private var vlcIsPlayingState: Boolean = false

    private var inlineUrl: String = ""
    private var inlineTitleText: String = "نجم الشاشات"
    private var inlineIsLive: Boolean = true
    private var inlineStretched: Boolean = false
    private var inlineMuted: Boolean = false
    private var inlineVolume: Float = 1.0f
    private var isSeekingVod: Boolean = false

    private var activeKind: FastPlayerEngine.StreamKind = FastPlayerEngine.StreamKind.UNKNOWN
    private var triedHlsFallback: Boolean = false
    private var triedAltUrl: Boolean = false
    private var triedAltUa: Boolean = false
    private var activeOverrideUa: String? = null
    private var reconnectAttempts: Int = 0
    private var waitingForNetworkRestore: Boolean = false

    @Volatile
    private var inlineSessionSeq: Long = 0L

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val hideOverlayRunnable = Runnable {
        if (isCurrentEnginePlaying() && inlineLoadingGroup.visibility != View.VISIBLE) {
            inlineOverlay.visibility = View.GONE
        }
    }
    private val reconnectRunnable = Runnable {
        if (inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty()) {
            loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = true)
        }
    }
    private val progressUpdater = object : Runnable {
        override fun run() {
            updateVodProgressUi()
            if (inlineOverlay.visibility == View.VISIBLE && !inlineIsLive) {
                inlineOverlay.postDelayed(this, 500)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        currentEngine = VlcPlayerEngine.initialEngineForMode(VlcPlayerEngine.getPreferredMode(this))

        rootContainer = findViewById(R.id.rootContainer)
        webView = findViewById(R.id.mainWebView)
        inlineContainer = findViewById(R.id.inlinePlayerContainer)
        inlinePlayerView = findViewById(R.id.inlinePlayerView)
        inlineVlcView = findViewById(R.id.inlineVlcView)
        inlineTouchLayer = findViewById(R.id.inlineTouchLayer)
        inlineLoadingGroup = findViewById(R.id.inlineLoadingGroup)
        inlineStatusText = findViewById(R.id.inlineStatusText)
        inlineErrorOverlay = findViewById(R.id.inlineErrorOverlay)
        inlineErrorText = findViewById(R.id.inlineErrorText)
        inlineBtnRetry = findViewById(R.id.inlineBtnRetry)
        inlineBtnSwitchEngine = findViewById(R.id.inlineBtnSwitchEngine)
        inlineOverlay = findViewById(R.id.inlineOverlay)
        inlineTitle = findViewById(R.id.inlineTitle)
        inlineBtnEngine = findViewById(R.id.inlineBtnEngine)
        inlineLiveBadge = findViewById(R.id.inlineLiveBadge)
        inlineBtnMute = findViewById(R.id.inlineBtnMute)
        inlineBtnPlayPause = findViewById(R.id.inlineBtnPlayPause)
        inlineSeekRow = findViewById(R.id.inlineSeekRow)
        inlineBtnRew = findViewById(R.id.inlineBtnRew)
        inlineSeekBar = findViewById(R.id.inlineSeekBar)
        inlineBtnFwd = findViewById(R.id.inlineBtnFwd)
        inlineTimeText = findViewById(R.id.inlineTimeText)

        setupInlineOverlayControls()
        updateEngineBadgeText()
        registerNetworkWatcher()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = true
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val req = request ?: return null
                if (!req.method.equals("GET", ignoreCase = true)) return null
                val uri = req.url ?: return null
                val host = uri.host?.lowercase().orEmpty()
                val path = uri.path.orEmpty()
                if (host == "305bo.xgek.codes" && path.contains("player_api.php")) {
                    return FastPlayerEngine.interceptApiGet(uri.toString())
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme == "file" || scheme == "data" || scheme == "about") return false
                return try {
                    val intent = if (scheme == "intent") {
                        Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                    } else {
                        Intent(Intent.ACTION_VIEW, uri)
                    }
                    startActivity(intent)
                    true
                } catch (_: Throwable) {
                    scheme != "http" && scheme != "https"
                }
            }
        }

        // ربط جسر المشغل الأصلي المزدوج (VideoLAN LibVLC + Google ExoPlayer / Media3) مع واجهة HTML/JS
        webView.addJavascriptInterface(AndroidPlayerBridge(), "AndroidPlayer")
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inlineContainer.visibility == View.VISIBLE) {
                    closeInlineFromNative()
                    return
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runOnUiThread {
                        if (waitingForNetworkRestore && inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty()) {
                            waitingForNetworkRestore = false
                            reconnectAttempts = 0
                            loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = true)
                        }
                    }
                }
            }
            networkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun isCurrentEnginePlaying(): Boolean {
        return if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            vlcIsPlayingState || inlineVlcPlayer?.isPlaying == true
        } else {
            inlinePlayer?.isPlaying == true
        }
    }

    private fun updateEngineBadgeText() {
        val isVlc = currentEngine == VlcPlayerEngine.EngineMode.LIBVLC
        inlineBtnEngine.text = if (isVlc) "VLC" else "EXO"
        inlineBtnSwitchEngine.text = if (isVlc) "تشغيل بـ ExoPlayer" else "تشغيل بـ VLC"
    }

    private fun toggleInlineOverlay() {
        if (inlineOverlay.visibility == View.VISIBLE) {
            inlineOverlay.visibility = View.GONE
            inlineOverlay.removeCallbacks(hideOverlayRunnable)
            inlineOverlay.removeCallbacks(progressUpdater)
        } else {
            showInlineOverlayTemporarily()
        }
    }

    private fun setupInlineOverlayControls() {
        inlineTouchLayer.setOnClickListener {
            toggleInlineOverlay()
        }

        inlineOverlay.setOnClickListener {
            toggleInlineOverlay()
        }

        findViewById<ImageButton>(R.id.inlineBtnBack).setOnClickListener {
            closeInlineFromNative()
        }

        inlineBtnEngine.setOnClickListener {
            val next = if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                VlcPlayerEngine.EngineMode.EXOPLAYER
            } else {
                VlcPlayerEngine.EngineMode.LIBVLC
            }
            switchInlineEngine(next, persistChoice = true)
        }

        inlineBtnSwitchEngine.setOnClickListener {
            val next = if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                VlcPlayerEngine.EngineMode.EXOPLAYER
            } else {
                VlcPlayerEngine.EngineMode.LIBVLC
            }
            switchInlineEngine(next, persistChoice = false)
        }

        inlineBtnRetry.setOnClickListener {
            if (inlineUrl.isNotEmpty()) {
                reconnectAttempts = 0
                triedHlsFallback = false
                triedAltUrl = false
                triedAltUa = false
                triedCrossEngineFallback = false
                activeOverrideUa = null
                waitingForNetworkRestore = false
                loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = false)
            }
        }

        inlineBtnMute.setOnClickListener {
            inlineMuted = !inlineMuted
            applyCurrentVolume()
            updateMuteIcon()
            showInlineOverlayTemporarily()
        }

        inlineBtnPlayPause.setOnClickListener {
            if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                val vlc = inlineVlcPlayer ?: return@setOnClickListener
                if (vlc.isPlaying) {
                    vlc.pause()
                    vlcIsPlayingState = false
                } else {
                    vlc.play()
                    vlcIsPlayingState = true
                }
                updatePlayPauseIcon(vlcIsPlayingState)
            } else {
                val exo = inlinePlayer ?: return@setOnClickListener
                if (exo.isPlaying) exo.pause() else exo.play()
                updatePlayPauseIcon(exo.isPlaying)
            }
            showInlineOverlayTemporarily()
        }

        inlineBtnRew.setOnClickListener {
            if (inlineIsLive) return@setOnClickListener
            if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                val vlc = inlineVlcPlayer ?: return@setOnClickListener
                vlc.time = (vlc.time - 10_000L).coerceAtLeast(0L)
            } else {
                val exo = inlinePlayer ?: return@setOnClickListener
                exo.seekTo((exo.currentPosition - 10_000L).coerceAtLeast(0L))
            }
            updateVodProgressUi()
            showInlineOverlayTemporarily()
        }

        inlineBtnFwd.setOnClickListener {
            if (inlineIsLive) return@setOnClickListener
            if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                val vlc = inlineVlcPlayer ?: return@setOnClickListener
                val dur = vlc.length
                val target = vlc.time + 10_000L
                vlc.time = if (dur > 0) target.coerceAtMost(dur) else target
            } else {
                val exo = inlinePlayer ?: return@setOnClickListener
                val dur = exo.duration
                val target = exo.currentPosition + 10_000L
                exo.seekTo(if (dur > 0) target.coerceAtMost(dur) else target)
            }
            updateVodProgressUi()
            showInlineOverlayTemporarily()
        }

        findViewById<ImageButton>(R.id.inlineBtnStretch).setOnClickListener {
            inlineStretched = !inlineStretched
            applyStretchMode()
            showInlineOverlayTemporarily()
        }

        findViewById<ImageButton>(R.id.inlineBtnQuality).setOnClickListener {
            showInlineQualityDialog()
            showInlineOverlayTemporarily()
        }

        findViewById<ImageButton>(R.id.inlineBtnFullscreen).setOnClickListener {
            if (inlineUrl.isNotEmpty()) {
                pauseBothEngines()
                startActivity(
                    PlayerActivity.createIntent(
                        this,
                        inlineUrl,
                        inlineTitleText,
                        inlineIsLive,
                        currentEngine.id
                    )
                )
            }
        }

        inlineSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = getCurrentDurationMs()
                if (dur > 0) {
                    val target = (dur * progress) / 1000L
                    inlineTimeText.text = "${formatMs(target)} / ${formatMs(dur)}"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeekingVod = true
                inlineOverlay.removeCallbacks(hideOverlayRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val dur = getCurrentDurationMs()
                if (dur > 0 && seekBar != null) {
                    seekCurrentEngineToMs((dur * seekBar.progress) / 1000L)
                }
                isSeekingVod = false
                showInlineOverlayTemporarily()
            }
        })
    }

    private fun switchInlineEngine(target: VlcPlayerEngine.EngineMode, persistChoice: Boolean = false) {
        currentEngine = if (target == VlcPlayerEngine.EngineMode.AUTO) {
            VlcPlayerEngine.initialEngineForMode(target)
        } else {
            target
        }
        if (persistChoice) {
            VlcPlayerEngine.setPreferredMode(this, currentEngine.id)
        }
        updateEngineBadgeText()
        if (inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty()) {
            reconnectAttempts = 0
            triedHlsFallback = false
            triedAltUrl = false
            triedAltUa = false
            activeOverrideUa = null
            waitingForNetworkRestore = false
            inlineStatusText.visibility = View.VISIBLE
            inlineStatusText.text = if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                "تشغيل عبر LibVLC..."
            } else {
                "تشغيل عبر ExoPlayer..."
            }
            loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = true)
        }
    }

    private fun applyCurrentVolume() {
        val vol = if (inlineMuted) 0f else inlineVolume
        inlinePlayer?.volume = vol
        try {
            inlineVlcPlayer?.volume = (vol * 100f).toInt().coerceIn(0, 100)
        } catch (_: Throwable) {
        }
    }

    private fun applyStretchMode() {
        inlinePlayerView.resizeMode = if (inlineStretched) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        try {
            inlineVlcPlayer?.videoScale = if (inlineStretched) {
                MediaPlayer.ScaleType.SURFACE_FILL
            } else {
                MediaPlayer.ScaleType.SURFACE_BEST_FIT
            }
        } catch (_: Throwable) {
        }
    }

    private fun getCurrentDurationMs(): Long {
        return if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            inlineVlcPlayer?.length ?: 0L
        } else {
            inlinePlayer?.duration ?: 0L
        }
    }

    private fun getCurrentPositionMs(): Long {
        return if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            inlineVlcPlayer?.time ?: 0L
        } else {
            inlinePlayer?.currentPosition ?: 0L
        }
    }

    private fun seekCurrentEngineToMs(posMs: Long) {
        val safe = posMs.coerceAtLeast(0L)
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            inlineVlcPlayer?.time = safe
        } else {
            inlinePlayer?.seekTo(safe)
        }
    }

    private fun pauseBothEngines() {
        try { inlinePlayer?.pause() } catch (_: Throwable) {}
        try { inlineVlcPlayer?.pause() } catch (_: Throwable) {}
        vlcIsPlayingState = false
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0) String.format("%d:%02d:%02d", hours, mins, secs)
        else String.format("%02d:%02d", mins, secs)
    }

    private fun updateVodProgressUi() {
        if (inlineIsLive || isSeekingVod) return
        val dur = getCurrentDurationMs()
        val pos = getCurrentPositionMs()
        if (dur > 0) {
            inlineSeekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            inlineTimeText.text = "${formatMs(pos)} / ${formatMs(dur)}"
        }
    }

    private fun updateMuteIcon() {
        inlineBtnMute.setImageResource(
            if (inlineMuted) android.R.drawable.ic_lock_silent_mode
            else android.R.drawable.ic_lock_silent_mode_off
        )
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        inlineBtnPlayPause.setImageResource(
            if (isPlaying) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play
        )
    }

    private fun showInlineOverlayTemporarily() {
        inlineOverlay.visibility = View.VISIBLE
        inlineOverlay.removeCallbacks(hideOverlayRunnable)
        inlineOverlay.removeCallbacks(progressUpdater)
        if (!inlineIsLive) {
            updateVodProgressUi()
            inlineOverlay.postDelayed(progressUpdater, 500)
        }
        inlineOverlay.postDelayed(hideOverlayRunnable, 4000)
    }

    private fun closeInlineFromNative() {
        stopInlinePlayer()
        webView.evaluateJavascript(
            "if(typeof closeVodPlayer==='function'&&document.getElementById('vodPlayerView')?.classList.contains('active')){closeVodPlayer();}else if(typeof closeChannels==='function'&&document.getElementById('channelsView')?.classList.contains('active')){closeChannels();}",
            null
        )
    }

    private fun showInlineQualityDialog() {
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            val vlc = inlineVlcPlayer ?: return
            val tracks = vlc.videoTracks?.filter { it.id != -1 }.orEmpty()
            if (tracks.isEmpty()) {
                Toast.makeText(this, "جودة تلقائية فقط", Toast.LENGTH_SHORT).show()
                return
            }
            val currentId = vlc.videoTrack
            val labels = tracks.map { it.name.ifBlank { "مسار ${it.id}" } }.toTypedArray()
            val checked = tracks.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("اختر الجودة (VLC)")
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    tracks.getOrNull(which)?.let { vlc.setVideoTrack(it.id) }
                    dialog.dismiss()
                }
                .show()
            return
        }

        val exo = inlinePlayer ?: return
        val videoGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (videoGroups.isEmpty()) {
            Toast.makeText(this, "جودة تلقائية فقط", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = mutableListOf("تلقائي")
        val actions = mutableListOf<() -> Unit>({
            exo.trackSelectionParameters = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .build()
        })

        var checkedIndex = 0
        val hasOverride = exo.trackSelectionParameters.overrides.keys.any { it.type == C.TRACK_TYPE_VIDEO }

        videoGroups.forEach { group ->
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val f = group.getTrackFormat(i)
                val label = when {
                    f.height > 0 -> "${f.height}p"
                    f.bitrate > 0 -> "${f.bitrate / 1000} kbps"
                    else -> "جودة ${labels.size}"
                }
                if (hasOverride && group.isTrackSelected(i)) checkedIndex = labels.size
                labels.add(label)
                actions.add {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle("اختر الجودة (ExoPlayer)")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIndex) { dialog, which ->
                actions.getOrNull(which)?.invoke()
                dialog.dismiss()
            }
            .show()
    }

    private fun startOrSwitchInline(url: String, title: String, isLive: Boolean, x: Int, y: Int, w: Int, h: Int) {
        runOnUiThread {
            Log.d(TAG, "startOrSwitchInline url=$url title=$title isLive=$isLive bounds=($x,$y,$w,$h)")
            inlineUrl = url
            inlineIsLive = isLive
            inlineTitleText = title.ifBlank { "نجم الشاشات" }
            inlineTitle.text = inlineTitleText
            inlineLiveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
            inlineSeekRow.visibility = if (isLive) View.GONE else View.VISIBLE
            inlinePlayerView.useController = false

            currentEngine = VlcPlayerEngine.initialEngineForMode(VlcPlayerEngine.getPreferredMode(this))
            updateEngineBadgeText()

            reconnectAttempts = 0
            triedHlsFallback = false
            triedAltUrl = false
            triedAltUa = false
            triedCrossEngineFallback = false
            activeOverrideUa = null
            waitingForNetworkRestore = false
            inlineContainer.removeCallbacks(reconnectRunnable)

            updateInlineLayout(x, y, w, h)
            inlineContainer.visibility = View.VISIBLE
            inlineContainer.bringToFront()
            showInlineOverlayTemporarily()
            loadStreamIntoInlinePlayer(url, isLive, forceHls = false, isReconnect = false)
        }
    }

    private fun attachPlayerListener(exo: ExoPlayer) {
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                updatePlayPauseIcon(isPlaying)
                if (!isPlaying && inlineContainer.visibility == View.VISIBLE) {
                    inlineOverlay.removeCallbacks(hideOverlayRunnable)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                Log.d(TAG, "Exo Inline onVideoSizeChanged: ${videoSize.width}x${videoSize.height}")
            }

            override fun onRenderedFirstFrame() {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                Log.d(TAG, "Exo Inline onRenderedFirstFrame for $inlineUrl")
                inlineLoadingGroup.visibility = View.GONE
                inlineStatusText.visibility = View.GONE
                inlineErrorOverlay.visibility = View.GONE
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                Log.d(TAG, "Exo Inline playbackState=$playbackState url=$inlineUrl")
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        inlineErrorOverlay.visibility = View.GONE
                        inlineLoadingGroup.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> {
                        reconnectAttempts = 0
                        waitingForNetworkRestore = false
                        inlineLoadingGroup.visibility = View.GONE
                        inlineStatusText.visibility = View.GONE
                        inlineErrorOverlay.visibility = View.GONE
                        webView.evaluateJavascript("window.__onNativePlayerReady && window.__onNativePlayerReady();", null)
                    }
                    Player.STATE_ENDED, Player.STATE_IDLE -> {
                        inlineLoadingGroup.visibility = View.GONE
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                handleInlinePlaybackError(exo, error)
            }
        })
    }

    private fun ensureInlineVlcPlayer(): MediaPlayer {
        inlineVlcPlayer?.let { return it }
        val vlc = VlcPlayerEngine.createMediaPlayer(this)
        val seqSnapshot = { inlineSessionSeq }
        vlc.setEventListener { event ->
            val capturedSeq = seqSnapshot()
            runOnUiThread {
                if (currentEngine != VlcPlayerEngine.EngineMode.LIBVLC || capturedSeq != inlineSessionSeq) {
                    return@runOnUiThread
                }
                when (event.type) {
                    MediaPlayer.Event.Opening -> {
                        inlineErrorOverlay.visibility = View.GONE
                        inlineLoadingGroup.visibility = View.VISIBLE
                    }
                    MediaPlayer.Event.Buffering -> {
                        if (event.buffering >= 100f) {
                            inlineLoadingGroup.visibility = View.GONE
                        } else if (!vlcIsPlayingState) {
                            inlineLoadingGroup.visibility = View.VISIBLE
                        }
                    }
                    MediaPlayer.Event.Vout -> {
                        if (event.voutCount > 0) {
                            reconnectAttempts = 0
                            waitingForNetworkRestore = false
                            inlineLoadingGroup.visibility = View.GONE
                            inlineStatusText.visibility = View.GONE
                            inlineErrorOverlay.visibility = View.GONE
                            applyCurrentVolume()
                            applyStretchMode()
                            webView.evaluateJavascript("window.__onNativePlayerReady && window.__onNativePlayerReady();", null)
                        }
                    }
                    MediaPlayer.Event.Playing -> {
                        vlcIsPlayingState = true
                        reconnectAttempts = 0
                        waitingForNetworkRestore = false
                        inlineLoadingGroup.visibility = View.GONE
                        inlineStatusText.visibility = View.GONE
                        inlineErrorOverlay.visibility = View.GONE
                        updatePlayPauseIcon(true)
                        applyCurrentVolume()
                        applyStretchMode()
                        webView.evaluateJavascript("window.__onNativePlayerReady && window.__onNativePlayerReady();", null)
                    }
                    MediaPlayer.Event.Paused -> {
                        vlcIsPlayingState = false
                        updatePlayPauseIcon(false)
                    }
                    MediaPlayer.Event.Stopped -> {
                        vlcIsPlayingState = false
                        inlineLoadingGroup.visibility = View.GONE
                        updatePlayPauseIcon(false)
                    }
                    MediaPlayer.Event.EndReached -> {
                        vlcIsPlayingState = false
                        inlineLoadingGroup.visibility = View.GONE
                        if (inlineIsLive && inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty()) {
                            scheduleReconnect("انتهت الجلسة - إعادة الاتصال...")
                        }
                    }
                    MediaPlayer.Event.EncounteredError -> {
                        vlcIsPlayingState = false
                        handleInlineVlcError()
                    }
                }
            }
        }
        inlineVlcPlayer = vlc
        return vlc
    }

    private fun loadStreamIntoInlinePlayer(url: String, isLive: Boolean, forceHls: Boolean, isReconnect: Boolean) {
        val seq = ++inlineSessionSeq
        inlineIsLive = isLive
        inlineErrorOverlay.visibility = View.GONE
        inlineLoadingGroup.visibility = View.VISIBLE
        if (!isReconnect) {
            inlineStatusText.visibility = View.GONE
        }
        updateEngineBadgeText()
        updateMuteIcon()
        updatePlayPauseIcon(true)

        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            inlinePlayerView.onPause()
            inlinePlayer?.stop()
            inlinePlayer?.clearMediaItems()
            inlinePlayerView.visibility = View.GONE
            inlineVlcView.visibility = View.VISIBLE

            val vlc = ensureInlineVlcPlayer()
            if (!vlcViewsAttached) {
                vlc.attachViews(inlineVlcView, null, false, true)
                vlcViewsAttached = true
            }
            vlcIsPlayingState = false
            applyCurrentVolume()
            applyStretchMode()
            VlcPlayerEngine.playStream(this, vlc, url, isLive, activeOverrideUa)
            return
        }

        // Google ExoPlayer (Media3)
        try { inlineVlcPlayer?.stop() } catch (_: Throwable) {}
        if (vlcViewsAttached) {
            try { inlineVlcPlayer?.detachViews() } catch (_: Throwable) {}
            vlcViewsAttached = false
        }
        inlineVlcView.visibility = View.GONE
        inlinePlayerView.visibility = View.VISIBLE
        inlinePlayerView.onResume()

        val existing = inlinePlayer
        val exo = if (existing != null && inlineIsLive == isLive) {
            if (inlinePlayerView.player !== existing) {
                inlinePlayerView.player = existing
            }
            existing
        } else {
            existing?.release()
            FastPlayerEngine.buildPlayer(this, isLive).also { newExo ->
                inlinePlayer = newExo
                inlinePlayerView.player = newExo
                attachPlayerListener(newExo)
            }
        }

        applyCurrentVolume()
        applyStretchMode()

        if (forceHls) {
            activeKind = FastPlayerEngine.StreamKind.HLS
            val source = FastPlayerEngine.buildMediaSource(
                this, url, isLive, FastPlayerEngine.StreamKind.HLS, activeOverrideUa
            )
            exo.setMediaSource(source)
            exo.prepare()
            exo.playWhenReady = true
            return
        }

        val fastKind = FastPlayerEngine.detectStreamKind(url)
        if (fastKind != FastPlayerEngine.StreamKind.UNKNOWN) {
            activeKind = fastKind
            val source = FastPlayerEngine.buildMediaSource(this, url, isLive, fastKind, activeOverrideUa)
            exo.setMediaSource(source)
            exo.prepare()
            exo.playWhenReady = true
        } else {
            Thread {
                val detected = FastPlayerEngine.resolveStreamKindBlocking(url)
                runOnUiThread {
                    if (seq != inlineSessionSeq || inlinePlayer !== exo || currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) {
                        return@runOnUiThread
                    }
                    activeKind = detected
                    val source = FastPlayerEngine.buildMediaSource(this, url, isLive, detected, activeOverrideUa)
                    exo.setMediaSource(source)
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }.start()
        }
    }

    private fun scheduleReconnect(message: String) {
        val delay = FastPlayerEngine.reconnectDelayMs(reconnectAttempts)
        reconnectAttempts++
        inlineLoadingGroup.visibility = View.VISIBLE
        inlineStatusText.visibility = View.VISIBLE
        inlineStatusText.text = message
        inlineContainer.removeCallbacks(reconnectRunnable)
        inlineContainer.postDelayed(reconnectRunnable, delay)
    }

    private fun handleInlineVlcError() {
        val altUrl = FastPlayerEngine.buildAlternateXtreamUrl(inlineUrl)
        val pref = VlcPlayerEngine.getPreferredMode(this)
        Log.e(TAG, "LibVLC EncounteredError url=$inlineUrl triedUa=$triedAltUa triedAltUrl=$triedAltUrl pref=$pref")

        if (!triedAltUa) {
            triedAltUa = true
            activeOverrideUa = FastPlayerEngine.FALLBACK_USER_AGENT
            inlineStatusText.visibility = View.VISIBLE
            inlineStatusText.text = "تبديل وضع التوافق..."
            loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = true)
            return
        }
        if (!triedAltUrl && altUrl != null) {
            triedAltUrl = true
            inlineUrl = altUrl
            reconnectAttempts = 0
            inlineStatusText.visibility = View.VISIBLE
            inlineStatusText.text = "تجربة المسار البديل..."
            loadStreamIntoInlinePlayer(altUrl, inlineIsLive, forceHls = false, isReconnect = true)
            return
        }
        if (pref == VlcPlayerEngine.EngineMode.AUTO && !triedCrossEngineFallback) {
            triedCrossEngineFallback = true
            inlineStatusText.visibility = View.VISIBLE
            inlineStatusText.text = "التبديل التلقائي إلى ExoPlayer..."
            switchInlineEngine(VlcPlayerEngine.EngineMode.EXOPLAYER, persistChoice = false)
            return
        }
        if (reconnectAttempts < FastPlayerEngine.MAX_AUTO_RECONNECTS) {
            scheduleReconnect("انقطع البث - إعادة الاتصال (${reconnectAttempts + 1}/${FastPlayerEngine.MAX_AUTO_RECONNECTS})...")
            return
        }

        waitingForNetworkRestore = true
        inlineOverlay.visibility = View.GONE
        inlineLoadingGroup.visibility = View.GONE
        inlineStatusText.visibility = View.GONE
        inlineErrorText.text = "تعذّر تشغيل البث (VLC)"
        inlineErrorOverlay.visibility = View.VISIBLE
        inlineErrorOverlay.bringToFront()
        webView.evaluateJavascript("window.__onNativePlayerError && window.__onNativePlayerError();", null)
    }

    private fun handleInlinePlaybackError(exo: ExoPlayer, error: PlaybackException) {
        val altUrl = FastPlayerEngine.buildAlternateXtreamUrl(inlineUrl)
        val action = FastPlayerEngine.classifyError(
            error = error,
            currentKind = activeKind,
            triedHlsFallback = triedHlsFallback,
            reconnectAttempt = reconnectAttempts,
            triedAltUrl = triedAltUrl,
            triedAltUa = triedAltUa,
            hasAltUrl = altUrl != null
        )
        when (action) {
            FastPlayerEngine.RecoveryAction.BEHIND_LIVE_WINDOW -> {
                exo.seekToDefaultPosition()
                exo.prepare()
                exo.playWhenReady = true
            }
            FastPlayerEngine.RecoveryAction.FALLBACK_HLS -> {
                triedHlsFallback = true
                loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = true, isReconnect = true)
            }
            FastPlayerEngine.RecoveryAction.FALLBACK_ALT_UA -> {
                triedAltUa = true
                activeOverrideUa = FastPlayerEngine.FALLBACK_USER_AGENT
                reconnectAttempts = 0
                loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = true)
            }
            FastPlayerEngine.RecoveryAction.FALLBACK_ALT_URL -> {
                if (altUrl != null) {
                    triedAltUrl = true
                    triedHlsFallback = false
                    reconnectAttempts = 0
                    inlineUrl = altUrl
                    Log.d(TAG, "Switching to alternate stream URL: $altUrl")
                    loadStreamIntoInlinePlayer(altUrl, inlineIsLive, forceHls = false, isReconnect = true)
                }
            }
            FastPlayerEngine.RecoveryAction.RECONNECT -> {
                scheduleReconnect("انقطع البث - إعادة الاتصال (${reconnectAttempts + 1}/${FastPlayerEngine.MAX_AUTO_RECONNECTS})...")
            }
            FastPlayerEngine.RecoveryAction.FATAL -> {
                val pref = VlcPlayerEngine.getPreferredMode(this)
                if (pref == VlcPlayerEngine.EngineMode.AUTO && !triedCrossEngineFallback) {
                    triedCrossEngineFallback = true
                    inlineStatusText.visibility = View.VISIBLE
                    inlineStatusText.text = "التبديل التلقائي إلى LibVLC..."
                    switchInlineEngine(VlcPlayerEngine.EngineMode.LIBVLC, persistChoice = false)
                    return
                }
                waitingForNetworkRestore = true
                inlineOverlay.visibility = View.GONE
                inlineLoadingGroup.visibility = View.GONE
                inlineStatusText.visibility = View.GONE
                inlineErrorText.text = "تعذّر تشغيل البث (ExoPlayer)"
                inlineErrorOverlay.visibility = View.VISIBLE
                inlineErrorOverlay.bringToFront()
                webView.evaluateJavascript("window.__onNativePlayerError && window.__onNativePlayerError();", null)
            }
        }
    }

    private fun updateInlineLayout(x: Int, y: Int, w: Int, h: Int) {
        val parentW = rootContainer.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val parentH = rootContainer.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels

        val safeX = x.coerceIn(0, (parentW - 10).coerceAtLeast(0))
        val safeY = y.coerceIn(0, (parentH - 10).coerceAtLeast(0))
        val rawW = if (w > 10) w else parentW
        val rawH = if (h > 10) h else (rawW * 9) / 16
        val safeW = rawW.coerceIn(10, (parentW - safeX).coerceAtLeast(10))
        val safeH = rawH.coerceIn(10, (parentH - safeY).coerceAtLeast(10))

        val params = (inlineContainer.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(safeW, safeH)
        params.gravity = Gravity.TOP or Gravity.LEFT
        params.width = safeW
        params.height = safeH
        params.leftMargin = safeX
        params.topMargin = safeY
        inlineContainer.layoutParams = params
    }

    private fun stopInlinePlayer() {
        inlineSessionSeq++
        runOnUiThread {
            inlineContainer.removeCallbacks(reconnectRunnable)
            inlineOverlay.removeCallbacks(hideOverlayRunnable)
            inlineOverlay.removeCallbacks(progressUpdater)
            inlineOverlay.visibility = View.GONE
            inlineErrorOverlay.visibility = View.GONE
            inlineLoadingGroup.visibility = View.GONE
            inlineStatusText.visibility = View.GONE
            inlinePlayerView.onPause()
            inlinePlayer?.stop()
            inlinePlayer?.clearMediaItems()
            try { inlineVlcPlayer?.stop() } catch (_: Throwable) {}
            if (vlcViewsAttached) {
                try { inlineVlcPlayer?.detachViews() } catch (_: Throwable) {}
                vlcViewsAttached = false
            }
            vlcIsPlayingState = false
            inlineVlcView.visibility = View.GONE
            inlinePlayerView.visibility = View.GONE
            inlineContainer.visibility = View.GONE
            inlineSeekBar.progress = 0
            inlineTimeText.text = "00:00 / 00:00"
            waitingForNetworkRestore = false
            reconnectAttempts = 0
            inlineUrl = ""
        }
    }

    inner class AndroidPlayerBridge {

        @JavascriptInterface
        fun isReady(): Boolean = true

        @JavascriptInterface
        fun fetchApiJson(url: String?): String = FastPlayerEngine.fetchApiText(url?.trim().orEmpty())

        @JavascriptInterface
        fun setEngine(mode: String?) {
            val pref = VlcPlayerEngine.setPreferredMode(this@MainActivity, mode)
            runOnUiThread {
                val targetEngine = VlcPlayerEngine.initialEngineForMode(pref)
                if (inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty() && currentEngine != targetEngine) {
                    triedCrossEngineFallback = false
                    switchInlineEngine(targetEngine, persistChoice = false)
                } else {
                    currentEngine = targetEngine
                    updateEngineBadgeText()
                }
            }
        }

        @JavascriptInterface
        fun getEngine(): String = VlcPlayerEngine.getPreferredMode(this@MainActivity).id

        @JavascriptInterface
        fun switchEngine(mode: String?) {
            setEngine(mode)
        }

        @JavascriptInterface
        fun openPlayer(url: String?, title: String?, isLive: Boolean) {
            val cleanUrl = url?.trim().orEmpty()
            Log.d(TAG, "Bridge.openPlayer url=$cleanUrl title=$title isLive=$isLive")
            if (!FastPlayerEngine.isAllowedStreamUrl(cleanUrl)) return
            runOnUiThread {
                pauseBothEngines()
                startActivity(
                    PlayerActivity.createIntent(
                        this@MainActivity,
                        cleanUrl,
                        title?.takeIf { it.isNotBlank() } ?: "نجم الشاشات",
                        isLive,
                        VlcPlayerEngine.getPreferredMode(this@MainActivity).id
                    )
                )
            }
        }

        @JavascriptInterface
        fun playInline(url: String?, title: String?, isLive: Boolean, x: Int, y: Int, w: Int, h: Int) {
            val cleanUrl = url?.trim().orEmpty()
            Log.d(TAG, "Bridge.playInline url=$cleanUrl title=$title isLive=$isLive bounds=($x,$y,$w,$h)")
            if (!FastPlayerEngine.isAllowedStreamUrl(cleanUrl)) {
                Log.e(TAG, "Bridge.playInline rejected invalid URL: $cleanUrl")
                return
            }
            startOrSwitchInline(cleanUrl, title.orEmpty(), isLive, x, y, w, h)
        }

        @JavascriptInterface
        fun updateInlineBounds(x: Int, y: Int, w: Int, h: Int) {
            runOnUiThread { updateInlineLayout(x, y, w, h) }
        }

        @JavascriptInterface
        fun stopInline() {
            stopInlinePlayer()
            FastPlayerEngine.clearTempMemory()
        }

        @JavascriptInterface
        fun prewarm(url: String?) {
            val cleanUrl = url?.trim().orEmpty()
            if (FastPlayerEngine.isAllowedStreamUrl(cleanUrl)) {
                FastPlayerEngine.prewarm(cleanUrl)
            }
        }

        @JavascriptInterface
        fun pauseInline() {
            runOnUiThread { pauseBothEngines() }
        }

        @JavascriptInterface
        fun resumeInline() {
            runOnUiThread {
                if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                    inlineVlcPlayer?.play()
                } else {
                    inlinePlayer?.play()
                }
            }
        }

        @JavascriptInterface
        fun seekTo(positionMs: Long) {
            runOnUiThread {
                if (!inlineIsLive) {
                    seekCurrentEngineToMs(positionMs)
                }
            }
        }

        @JavascriptInterface
        fun seekBy(deltaMs: Long) {
            runOnUiThread {
                if (!inlineIsLive) {
                    seekCurrentEngineToMs(getCurrentPositionMs() + deltaMs)
                }
            }
        }

        @JavascriptInterface
        fun retryInline() {
            runOnUiThread {
                if (inlineUrl.isNotEmpty()) {
                    reconnectAttempts = 0
                    triedHlsFallback = false
                    triedAltUrl = false
                    triedAltUa = false
                    triedCrossEngineFallback = false
                    activeOverrideUa = null
                    loadStreamIntoInlinePlayer(inlineUrl, inlineIsLive, forceHls = false, isReconnect = false)
                }
            }
        }

        @JavascriptInterface
        fun setMuted(muted: Boolean) {
            runOnUiThread {
                inlineMuted = muted
                applyCurrentVolume()
                updateMuteIcon()
            }
        }

        @JavascriptInterface
        fun setVolume(volume: Float) {
            runOnUiThread {
                val v = volume.coerceIn(0f, 1f)
                inlineVolume = if (v > 0f) v else inlineVolume
                inlineMuted = (v == 0f)
                applyCurrentVolume()
                updateMuteIcon()
            }
        }

        @JavascriptInterface
        fun toggleStretch(stretched: Boolean) {
            runOnUiThread {
                inlineStretched = stretched
                applyStretchMode()
            }
        }

        @JavascriptInterface
        fun getQualities(): String {
            val arr = JSONArray()
            val latch = CountDownLatch(1)
            runOnUiThread {
                try {
                    if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                        inlineVlcPlayer?.videoTracks
                            ?.filter { it.id != -1 }
                            ?.forEach { t ->
                                arr.put(JSONObject().apply {
                                    put("id", t.id)
                                    put("label", t.name)
                                    put("height", 0)
                                    put("bitrate", 0)
                                })
                            }
                    } else {
                        inlinePlayer?.currentTracks?.groups
                            ?.filter { it.type == C.TRACK_TYPE_VIDEO }
                            ?.forEach { group ->
                                for (i in 0 until group.length) {
                                    if (!group.isTrackSupported(i)) continue
                                    val f = group.getTrackFormat(i)
                                    arr.put(JSONObject().apply {
                                        put("height", f.height)
                                        put("bitrate", f.bitrate)
                                    })
                                }
                            }
                    }
                } finally {
                    latch.countDown()
                }
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
            return arr.toString()
        }

        @JavascriptInterface
        fun setQuality(index: Int) {
            runOnUiThread {
                if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                    val tracks = inlineVlcPlayer?.videoTracks?.filter { it.id != -1 }.orEmpty()
                    if (index in tracks.indices) {
                        inlineVlcPlayer?.setVideoTrack(tracks[index].id)
                    }
                    return@runOnUiThread
                }
                val exo = inlinePlayer ?: return@runOnUiThread
                if (index < 0) {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .build()
                    return@runOnUiThread
                }
                var cursor = 0
                exo.currentTracks.groups
                    .filter { it.type == C.TRACK_TYPE_VIDEO }
                    .forEach { group ->
                        for (i in 0 until group.length) {
                            if (!group.isTrackSupported(i)) continue
                            if (cursor == index) {
                                exo.trackSelectionParameters = exo.trackSelectionParameters
                                    .buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                    .build()
                                return@runOnUiThread
                            }
                            cursor++
                        }
                    }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty()) {
            if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                val vlc = inlineVlcPlayer
                if (vlc != null) {
                    if (!vlcViewsAttached) {
                        vlc.attachViews(inlineVlcView, null, false, true)
                        vlcViewsAttached = true
                    }
                    vlc.play()
                }
            } else {
                inlinePlayerView.onResume()
                inlinePlayer?.play()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        inlineContainer.removeCallbacks(reconnectRunnable)
        inlineOverlay.removeCallbacks(progressUpdater)
        inlineOverlay.removeCallbacks(hideOverlayRunnable)
        pauseBothEngines()
        inlinePlayerView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Throwable) {
        }
        networkCallback = null
        inlineContainer.removeCallbacks(reconnectRunnable)
        inlineOverlay.removeCallbacks(progressUpdater)
        inlineOverlay.removeCallbacks(hideOverlayRunnable)
        inlinePlayer?.release()
        inlinePlayer = null
        try { inlineVlcPlayer?.stop() } catch (_: Throwable) {}
        if (vlcViewsAttached) {
            try { inlineVlcPlayer?.detachViews() } catch (_: Throwable) {}
            vlcViewsAttached = false
        }
        try { inlineVlcPlayer?.release() } catch (_: Throwable) {}
        inlineVlcPlayer = null
        VlcPlayerEngine.releaseShared()
        FastPlayerEngine.clearTempMemory()
    }
}
