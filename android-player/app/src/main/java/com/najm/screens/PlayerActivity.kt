package com.najm.screens

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "NajmPlayerActivity"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_LIVE = "extra_is_live"
        const val EXTRA_ENGINE_MODE = "extra_engine_mode"

        fun createIntent(
            context: Context,
            url: String,
            title: String,
            isLive: Boolean,
            engineMode: String? = null
        ): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_IS_LIVE, isLive)
                if (!engineMode.isNullOrBlank()) {
                    putExtra(EXTRA_ENGINE_MODE, engineMode)
                }
            }
        }
    }

    private lateinit var playerView: PlayerView
    private lateinit var vlcView: VLCVideoLayout
    private lateinit var vlcTouchLayer: View
    private lateinit var loadingGroup: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var errorOverlay: LinearLayout
    private lateinit var tvError: TextView
    private lateinit var btnRetry: Button
    private lateinit var btnSwitchErrorEngine: Button
    private lateinit var topBar: LinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var btnSwitchEngine: TextView
    private lateinit var tvLiveBadge: TextView
    private lateinit var tvGestureHud: TextView

    private lateinit var vlcBottomBar: LinearLayout
    private lateinit var btnVlcPlayPause: ImageButton
    private lateinit var btnVlcMute: ImageButton
    private lateinit var btnVlcRew: ImageButton
    private lateinit var vlcSeekBar: SeekBar
    private lateinit var btnVlcFwd: ImageButton
    private lateinit var tvVlcTime: TextView

    private var player: ExoPlayer? = null
    private var vlcPlayer: MediaPlayer? = null
    private var vlcViewsAttached: Boolean = false
    private var vlcIsPlayingState: Boolean = false
    private var vlcMuted: Boolean = false
    private var isSeekingVlc: Boolean = false

    private var currentEngine: VlcPlayerEngine.EngineMode = VlcPlayerEngine.EngineMode.LIBVLC
    private var triedCrossEngineFallback: Boolean = false

    private var currentUrl: String = ""
    private var activeUrl: String = ""
    private var currentTitle: String = "نجم الشاشات"
    private var isLive: Boolean = true
    private var isLandscapeLocked: Boolean = true

    private var activeKind: FastPlayerEngine.StreamKind = FastPlayerEngine.StreamKind.UNKNOWN
    private var triedHlsFallback: Boolean = false
    private var triedAltUrl: Boolean = false
    private var triedAltUa: Boolean = false
    private var activeOverrideUa: String? = null
    private var reconnectAttempts: Int = 0
    private var waitingForNetworkRestore: Boolean = false

    @Volatile
    private var playbackSeq: Long = 0L

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var resizeModeIndex = 0
    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_FILL,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    )

    private val hideHudRunnable = Runnable { tvGestureHud.visibility = View.GONE }
    private val hideVlcChromeRunnable = Runnable {
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC && vlcIsPlayingState) {
            topBar.visibility = View.GONE
            vlcBottomBar.visibility = View.GONE
        }
    }
    private val vlcProgressRunnable = object : Runnable {
        override fun run() {
            updateVlcProgressUi()
            if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC && vlcBottomBar.visibility == View.VISIBLE && !isLive) {
                vlcBottomBar.postDelayed(this, 500)
            }
        }
    }
    private val reconnectRunnable = Runnable {
        if (activeUrl.isNotEmpty()) {
            loadStream(forceHls = false, isReconnect = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        setContentView(R.layout.activity_player)
        enterImmersiveMode()

        playerView = findViewById(R.id.nativePlayerView)
        vlcView = findViewById(R.id.nativeVlcView)
        vlcTouchLayer = findViewById(R.id.nativeVlcTouchLayer)
        loadingGroup = findViewById(R.id.nativeLoadingGroup)
        tvStatus = findViewById(R.id.tvNativeStatus)
        errorOverlay = findViewById(R.id.nativeErrorOverlay)
        tvError = findViewById(R.id.tvNativeError)
        btnRetry = findViewById(R.id.btnNativeRetry)
        btnSwitchErrorEngine = findViewById(R.id.btnNativeSwitchEngine)
        topBar = findViewById(R.id.topBar)
        tvTitle = findViewById(R.id.tvChannelTitle)
        btnSwitchEngine = findViewById(R.id.btnSwitchEngine)
        tvLiveBadge = findViewById(R.id.tvLiveBadge)
        tvGestureHud = findViewById(R.id.tvGestureHud)

        vlcBottomBar = findViewById(R.id.nativeVlcBottomBar)
        btnVlcPlayPause = findViewById(R.id.btnVlcPlayPause)
        btnVlcMute = findViewById(R.id.btnVlcMute)
        btnVlcRew = findViewById(R.id.btnVlcRew)
        vlcSeekBar = findViewById(R.id.vlcSeekBar)
        btnVlcFwd = findViewById(R.id.btnVlcFwd)
        tvVlcTime = findViewById(R.id.tvVlcTime)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnRotate).setOnClickListener { toggleOrientation() }
        findViewById<ImageButton>(R.id.btnResize).setOnClickListener { cycleResizeMode() }
        findViewById<ImageButton>(R.id.btnQuality).setOnClickListener { showQualityDialog() }
        findViewById<ImageButton>(R.id.btnPip).setOnClickListener { enterPipSafely() }

        btnSwitchEngine.setOnClickListener {
            val next = if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                VlcPlayerEngine.EngineMode.EXOPLAYER
            } else {
                VlcPlayerEngine.EngineMode.LIBVLC
            }
            switchPlayerEngine(next, persistChoice = true)
        }

        btnSwitchErrorEngine.setOnClickListener {
            val next = if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                VlcPlayerEngine.EngineMode.EXOPLAYER
            } else {
                VlcPlayerEngine.EngineMode.LIBVLC
            }
            switchPlayerEngine(next, persistChoice = false)
        }

        btnRetry.setOnClickListener {
            reconnectAttempts = 0
            triedHlsFallback = false
            triedAltUrl = false
            triedAltUa = false
            triedCrossEngineFallback = false
            activeOverrideUa = null
            activeUrl = currentUrl
            waitingForNetworkRestore = false
            loadStream(forceHls = false, isReconnect = false)
        }

        setupVlcBottomControls()

        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            if (currentEngine == VlcPlayerEngine.EngineMode.EXOPLAYER) {
                topBar.visibility = visibility
            }
        })

        setupTouchGestures()
        registerNetworkWatcher()
        handleStreamIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleStreamIntent(intent)
    }

    private fun setupVlcBottomControls() {
        btnVlcPlayPause.setOnClickListener {
            val vlc = vlcPlayer ?: return@setOnClickListener
            if (vlc.isPlaying) {
                vlc.pause()
                vlcIsPlayingState = false
            } else {
                vlc.play()
                vlcIsPlayingState = true
            }
            updateVlcPlayPauseIcon()
            showVlcControlsTemporarily()
        }

        btnVlcMute.setOnClickListener {
            vlcMuted = !vlcMuted
            try { vlcPlayer?.volume = if (vlcMuted) 0 else 100 } catch (_: Throwable) {}
            btnVlcMute.setImageResource(
                if (vlcMuted) android.R.drawable.ic_lock_silent_mode
                else android.R.drawable.ic_lock_silent_mode_off
            )
            showVlcControlsTemporarily()
        }

        btnVlcRew.setOnClickListener {
            val vlc = vlcPlayer ?: return@setOnClickListener
            if (!isLive) {
                vlc.time = (vlc.time - 10_000L).coerceAtLeast(0L)
                updateVlcProgressUi()
                showVlcControlsTemporarily()
            }
        }

        btnVlcFwd.setOnClickListener {
            val vlc = vlcPlayer ?: return@setOnClickListener
            if (!isLive) {
                val dur = vlc.length
                val target = vlc.time + 10_000L
                vlc.time = if (dur > 0) target.coerceAtMost(dur) else target
                updateVlcProgressUi()
                showVlcControlsTemporarily()
            }
        }

        vlcSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = vlcPlayer?.length ?: 0L
                if (dur > 0) {
                    val target = (dur * progress) / 1000L
                    tvVlcTime.text = "${formatMs(target)} / ${formatMs(dur)}"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeekingVlc = true
                vlcBottomBar.removeCallbacks(hideVlcChromeRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val vlc = vlcPlayer
                val dur = vlc?.length ?: 0L
                if (vlc != null && dur > 0 && seekBar != null) {
                    vlc.time = (dur * seekBar.progress) / 1000L
                }
                isSeekingVlc = false
                showVlcControlsTemporarily()
            }
        })
    }

    private fun updateVlcPlayPauseIcon() {
        btnVlcPlayPause.setImageResource(
            if (vlcIsPlayingState) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play
        )
    }

    private fun updateVlcProgressUi() {
        val vlc = vlcPlayer ?: return
        if (isLive || isSeekingVlc) return
        val dur = vlc.length
        val pos = vlc.time
        if (dur > 0) {
            vlcSeekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            tvVlcTime.text = "${formatMs(pos)} / ${formatMs(dur)}"
        }
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0) String.format("%d:%02d:%02d", hours, mins, secs)
        else String.format("%02d:%02d", mins, secs)
    }

    private fun showVlcControlsTemporarily() {
        if (currentEngine != VlcPlayerEngine.EngineMode.LIBVLC) return
        topBar.visibility = View.VISIBLE
        vlcBottomBar.visibility = View.VISIBLE
        vlcBottomBar.removeCallbacks(hideVlcChromeRunnable)
        vlcBottomBar.removeCallbacks(vlcProgressRunnable)
        if (!isLive) {
            updateVlcProgressUi()
            vlcBottomBar.postDelayed(vlcProgressRunnable, 500)
        }
        vlcBottomBar.postDelayed(hideVlcChromeRunnable, 3500)
    }

    private fun toggleVlcControls() {
        if (topBar.visibility == View.VISIBLE) {
            topBar.visibility = View.GONE
            vlcBottomBar.visibility = View.GONE
            vlcBottomBar.removeCallbacks(hideVlcChromeRunnable)
            vlcBottomBar.removeCallbacks(vlcProgressRunnable)
        } else {
            showVlcControlsTemporarily()
        }
    }

    private fun updateEngineUiLabels() {
        val isVlc = currentEngine == VlcPlayerEngine.EngineMode.LIBVLC
        btnSwitchEngine.text = if (isVlc) "VLC" else "EXO"
        btnSwitchErrorEngine.text = if (isVlc) "تشغيل بـ ExoPlayer" else "تشغيل بـ VLC"
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runOnUiThread {
                        if (waitingForNetworkRestore && activeUrl.isNotEmpty()) {
                            waitingForNetworkRestore = false
                            reconnectAttempts = 0
                            loadStream(forceHls = false, isReconnect = true)
                        }
                    }
                }
            }
            networkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun handleStreamIntent(intent: Intent?) {
        val url = intent?.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (!FastPlayerEngine.isAllowedStreamUrl(url)) {
            Log.e(TAG, "Invalid or empty stream URL in Intent: $url")
            finish()
            return
        }
        currentUrl = url
        activeUrl = url
        currentTitle = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "نجم الشاشات"
        isLive = intent?.getBooleanExtra(EXTRA_IS_LIVE, true) ?: true

        val intentMode = intent?.getStringExtra(EXTRA_ENGINE_MODE)
        val pref = if (!intentMode.isNullOrBlank()) {
            VlcPlayerEngine.EngineMode.fromString(intentMode)
        } else {
            VlcPlayerEngine.getPreferredMode(this)
        }
        currentEngine = VlcPlayerEngine.initialEngineForMode(pref)

        Log.d(TAG, "handleStreamIntent title=$currentTitle isLive=$isLive engine=$currentEngine url=$url")

        tvTitle.text = currentTitle
        tvLiveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
        playerView.setShowFastForwardButton(!isLive)
        playerView.setShowRewindButton(!isLive)

        btnVlcRew.visibility = if (isLive) View.GONE else View.VISIBLE
        vlcSeekBar.visibility = if (isLive) View.GONE else View.VISIBLE
        btnVlcFwd.visibility = if (isLive) View.GONE else View.VISIBLE
        tvVlcTime.text = if (isLive) "● LIVE" else "00:00 / 00:00"

        reconnectAttempts = 0
        triedHlsFallback = false
        triedAltUrl = false
        triedAltUa = false
        triedCrossEngineFallback = false
        activeOverrideUa = null
        waitingForNetworkRestore = false
        startPlayback()
    }

    private fun switchPlayerEngine(target: VlcPlayerEngine.EngineMode, persistChoice: Boolean = false) {
        currentEngine = if (target == VlcPlayerEngine.EngineMode.AUTO) {
            VlcPlayerEngine.initialEngineForMode(target)
        } else {
            target
        }
        if (persistChoice) {
            VlcPlayerEngine.setPreferredMode(this, currentEngine.id)
        }
        reconnectAttempts = 0
        triedHlsFallback = false
        triedAltUrl = false
        triedAltUa = false
        activeOverrideUa = null
        waitingForNetworkRestore = false
        showGestureHud(if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) "محرك LibVLC" else "محرك ExoPlayer")
        startPlayback()
    }

    private fun ensureVlcPlayer(): MediaPlayer {
        vlcPlayer?.let { return it }
        val vlc = VlcPlayerEngine.createMediaPlayer(this)
        vlc.setEventListener { event ->
            val capturedSeq = playbackSeq
            runOnUiThread {
                if (currentEngine != VlcPlayerEngine.EngineMode.LIBVLC || capturedSeq != playbackSeq) {
                    return@runOnUiThread
                }
                when (event.type) {
                    MediaPlayer.Event.Opening -> {
                        errorOverlay.visibility = View.GONE
                        loadingGroup.visibility = View.VISIBLE
                    }
                    MediaPlayer.Event.Buffering -> {
                        if (event.buffering >= 100f) {
                            loadingGroup.visibility = View.GONE
                        } else if (!vlcIsPlayingState) {
                            loadingGroup.visibility = View.VISIBLE
                        }
                    }
                    MediaPlayer.Event.Vout -> {
                        if (event.voutCount > 0) {
                            reconnectAttempts = 0
                            waitingForNetworkRestore = false
                            loadingGroup.visibility = View.GONE
                            tvStatus.visibility = View.GONE
                            errorOverlay.visibility = View.GONE
                            try { vlc.volume = if (vlcMuted) 0 else 100 } catch (_: Throwable) {}
                            applyVlcResizeMode()
                        }
                    }
                    MediaPlayer.Event.Playing -> {
                        vlcIsPlayingState = true
                        reconnectAttempts = 0
                        waitingForNetworkRestore = false
                        loadingGroup.visibility = View.GONE
                        tvStatus.visibility = View.GONE
                        errorOverlay.visibility = View.GONE
                        try { vlc.volume = if (vlcMuted) 0 else 100 } catch (_: Throwable) {}
                        applyVlcResizeMode()
                        updateVlcPlayPauseIcon()
                    }
                    MediaPlayer.Event.Paused -> {
                        vlcIsPlayingState = false
                        updateVlcPlayPauseIcon()
                    }
                    MediaPlayer.Event.Stopped -> {
                        vlcIsPlayingState = false
                        loadingGroup.visibility = View.GONE
                        updateVlcPlayPauseIcon()
                    }
                    MediaPlayer.Event.EndReached -> {
                        vlcIsPlayingState = false
                        loadingGroup.visibility = View.GONE
                        if (isLive && activeUrl.isNotEmpty()) {
                            scheduleReconnect("انتهت الجلسة - إعادة الاتصال...")
                        }
                    }
                    MediaPlayer.Event.EncounteredError -> {
                        vlcIsPlayingState = false
                        handleVlcError()
                    }
                }
            }
        }
        vlcPlayer = vlc
        return vlc
    }

    private fun startPlayback() {
        updateEngineUiLabels()
        errorOverlay.visibility = View.GONE

        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            playerView.onPause()
            playerView.player = null
            player?.release()
            player = null
            playerView.visibility = View.GONE

            vlcView.visibility = View.VISIBLE
            vlcTouchLayer.visibility = View.VISIBLE
            val vlc = ensureVlcPlayer()
            if (!vlcViewsAttached) {
                vlc.attachViews(vlcView, null, false, false)
                vlcViewsAttached = true
            }
            applyVlcResizeMode()
            showVlcControlsTemporarily()
            loadStream(forceHls = false, isReconnect = false)
            return
        }

        // Google ExoPlayer (Media3)
        vlcBottomBar.removeCallbacks(hideVlcChromeRunnable)
        vlcBottomBar.removeCallbacks(vlcProgressRunnable)
        vlcBottomBar.visibility = View.GONE
        vlcTouchLayer.visibility = View.GONE
        try { vlcPlayer?.stop() } catch (_: Throwable) {}
        if (vlcViewsAttached) {
            try { vlcPlayer?.detachViews() } catch (_: Throwable) {}
            vlcViewsAttached = false
        }
        vlcView.visibility = View.GONE
        playerView.visibility = View.VISIBLE

        playerView.player = null
        player?.release()
        val exo = FastPlayerEngine.buildPlayer(this, isLive)
        player = exo
        playerView.player = exo
        playerView.resizeMode = resizeModes[resizeModeIndex]
        playerView.onResume()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                Log.d(TAG, "onPlaybackStateChanged state=$playbackState url=$activeUrl")
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        errorOverlay.visibility = View.GONE
                        loadingGroup.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> {
                        reconnectAttempts = 0
                        waitingForNetworkRestore = false
                        loadingGroup.visibility = View.GONE
                        tvStatus.visibility = View.GONE
                        errorOverlay.visibility = View.GONE
                    }
                    Player.STATE_ENDED, Player.STATE_IDLE -> {
                        loadingGroup.visibility = View.GONE
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                Log.d(TAG, "onVideoSizeChanged ${videoSize.width}x${videoSize.height}")
            }

            override fun onRenderedFirstFrame() {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                Log.d(TAG, "onRenderedFirstFrame title=$currentTitle")
                loadingGroup.visibility = View.GONE
                errorOverlay.visibility = View.GONE
            }

            override fun onPlayerError(error: PlaybackException) {
                if (currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) return
                Log.e(TAG, "onPlayerError code=${error.errorCodeName}: ${error.message}", error)
                handlePlaybackError(exo, error)
            }
        })

        playerView.showController()
        loadStream(forceHls = false, isReconnect = false)
    }

    private fun loadStream(forceHls: Boolean, isReconnect: Boolean) {
        val seq = ++playbackSeq
        errorOverlay.visibility = View.GONE
        loadingGroup.visibility = View.VISIBLE
        if (!isReconnect) {
            tvStatus.visibility = View.GONE
        }

        val targetUrl = activeUrl.ifBlank { currentUrl }
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            val vlc = ensureVlcPlayer()
            vlcIsPlayingState = false
            VlcPlayerEngine.playStream(this, vlc, targetUrl, isLive, activeOverrideUa)
            return
        }

        val exo = player ?: return
        if (forceHls) {
            activeKind = FastPlayerEngine.StreamKind.HLS
            val mediaSource = FastPlayerEngine.buildMediaSource(
                context = this,
                rawUrl = targetUrl,
                isLive = isLive,
                resolvedKind = FastPlayerEngine.StreamKind.HLS,
                overrideUserAgent = activeOverrideUa
            )
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = true
            return
        }

        val fastKind = FastPlayerEngine.detectStreamKind(targetUrl)
        if (fastKind != FastPlayerEngine.StreamKind.UNKNOWN) {
            activeKind = fastKind
            val mediaSource = FastPlayerEngine.buildMediaSource(
                context = this,
                rawUrl = targetUrl,
                isLive = isLive,
                resolvedKind = fastKind,
                overrideUserAgent = activeOverrideUa
            )
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = true
        } else {
            Thread {
                val detected = FastPlayerEngine.resolveStreamKindBlocking(targetUrl)
                runOnUiThread {
                    if (seq != playbackSeq || player !== exo || isFinishing || isDestroyed || currentEngine != VlcPlayerEngine.EngineMode.EXOPLAYER) {
                        return@runOnUiThread
                    }
                    activeKind = detected
                    val mediaSource = FastPlayerEngine.buildMediaSource(
                        context = this,
                        rawUrl = targetUrl,
                        isLive = isLive,
                        resolvedKind = detected,
                        overrideUserAgent = activeOverrideUa
                    )
                    exo.setMediaSource(mediaSource)
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }.start()
        }
    }

    private fun scheduleReconnect(message: String) {
        val delay = FastPlayerEngine.reconnectDelayMs(reconnectAttempts)
        reconnectAttempts++
        loadingGroup.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = message
        topBar.removeCallbacks(reconnectRunnable)
        topBar.postDelayed(reconnectRunnable, delay)
    }

    private fun handleVlcError() {
        val altUrl = FastPlayerEngine.buildAlternateXtreamUrl(activeUrl.ifBlank { currentUrl })
        val pref = VlcPlayerEngine.getPreferredMode(this)
        Log.e(TAG, "LibVLC EncounteredError url=$activeUrl triedUa=$triedAltUa triedAltUrl=$triedAltUrl pref=$pref")

        if (!triedAltUa) {
            triedAltUa = true
            activeOverrideUa = FastPlayerEngine.FALLBACK_USER_AGENT
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = "تبديل وضع التوافق..."
            loadStream(forceHls = false, isReconnect = true)
            return
        }
        if (!triedAltUrl && altUrl != null) {
            triedAltUrl = true
            activeUrl = altUrl
            reconnectAttempts = 0
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = "تجربة مسار البث البديل..."
            loadStream(forceHls = false, isReconnect = true)
            return
        }
        if (pref == VlcPlayerEngine.EngineMode.AUTO && !triedCrossEngineFallback) {
            triedCrossEngineFallback = true
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = "التبديل التلقائي إلى ExoPlayer..."
            switchPlayerEngine(VlcPlayerEngine.EngineMode.EXOPLAYER, persistChoice = false)
            return
        }
        if (reconnectAttempts < FastPlayerEngine.MAX_AUTO_RECONNECTS) {
            scheduleReconnect("انقطع البث - إعادة الاتصال (${reconnectAttempts + 1}/${FastPlayerEngine.MAX_AUTO_RECONNECTS})...")
            return
        }
        showFatalError("تعذّر تشغيل القناة عبر LibVLC")
    }

    private fun handlePlaybackError(exo: ExoPlayer, error: PlaybackException) {
        val altUrl = FastPlayerEngine.buildAlternateXtreamUrl(activeUrl.ifBlank { currentUrl })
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
                loadStream(forceHls = true, isReconnect = true)
            }
            FastPlayerEngine.RecoveryAction.FALLBACK_ALT_UA -> {
                triedAltUa = true
                activeOverrideUa = FastPlayerEngine.FALLBACK_USER_AGENT
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = "تبديل وضع التوافق..."
                loadStream(forceHls = false, isReconnect = true)
            }
            FastPlayerEngine.RecoveryAction.FALLBACK_ALT_URL -> {
                triedAltUrl = true
                if (altUrl != null) {
                    activeUrl = altUrl
                    triedHlsFallback = false
                    reconnectAttempts = 0
                    tvStatus.visibility = View.VISIBLE
                    tvStatus.text = "تجربة مسار البث البديل..."
                    loadStream(forceHls = false, isReconnect = true)
                } else {
                    showFatalError("تعذّر تشغيل القناة حالياً")
                }
            }
            FastPlayerEngine.RecoveryAction.RECONNECT -> {
                scheduleReconnect("انقطع البث - إعادة الاتصال (${reconnectAttempts + 1}/${FastPlayerEngine.MAX_AUTO_RECONNECTS})...")
            }
            FastPlayerEngine.RecoveryAction.FATAL -> {
                val pref = VlcPlayerEngine.getPreferredMode(this)
                if (pref == VlcPlayerEngine.EngineMode.AUTO && !triedCrossEngineFallback) {
                    triedCrossEngineFallback = true
                    tvStatus.visibility = View.VISIBLE
                    tvStatus.text = "التبديل التلقائي إلى LibVLC..."
                    switchPlayerEngine(VlcPlayerEngine.EngineMode.LIBVLC, persistChoice = false)
                    return
                }
                showFatalError("تعذّر تشغيل القناة عبر ExoPlayer")
            }
        }
    }

    private fun showFatalError(message: String) {
        waitingForNetworkRestore = true
        loadingGroup.visibility = View.GONE
        tvStatus.visibility = View.GONE
        tvError.text = message
        errorOverlay.visibility = View.VISIBLE
        errorOverlay.bringToFront()
    }

    private fun toggleOrientation() {
        isLandscapeLocked = !isLandscapeLocked
        requestedOrientation = if (isLandscapeLocked) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        showGestureHud(if (isLandscapeLocked) "وضع أفقي" else "وضع عمودي")
    }

    private fun applyVlcResizeMode() {
        try {
            vlcPlayer?.videoScale = when (resizeModes[resizeModeIndex]) {
                AspectRatioFrameLayout.RESIZE_MODE_FILL -> MediaPlayer.ScaleType.SURFACE_FILL
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
            }
        } catch (_: Throwable) {
        }
    }

    private fun cycleResizeMode() {
        resizeModeIndex = (resizeModeIndex + 1) % resizeModes.size
        playerView.resizeMode = resizeModes[resizeModeIndex]
        applyVlcResizeMode()
        val label = when (resizeModes[resizeModeIndex]) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "ملء الشاشة"
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "تكبير"
            else -> "أصلي"
        }
        showGestureHud(label)
    }

    private fun showQualityDialog() {
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            val vlc = vlcPlayer ?: return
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

        val exo = player ?: return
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

        videoGroups.forEach { group: Tracks.Group ->
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val label = when {
                    format.height > 0 -> "${format.height}p"
                    format.bitrate > 0 -> "${format.bitrate / 1000} kbps"
                    else -> "جودة ${labels.size}"
                }
                if (hasOverride && group.isTrackSelected(i)) {
                    checkedIndex = labels.size
                }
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

    private fun enterPipSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to enter PiP mode: ${t.message}")
                Toast.makeText(this, "وضع صورة داخل صورة غير مدعوم على هذا الجهاز", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        playerView.useController = !isInPictureInPictureMode
        topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            vlcBottomBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        }
    }

    private fun setupTouchGestures() {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                    toggleVlcControls()
                    return true
                }
                return false
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isLive) return false
                val surfaceWidth = (if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) vlcTouchLayer.width else playerView.width).coerceAtLeast(1)
                val goBack = e.x < surfaceWidth / 2f
                if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
                    val vlc = vlcPlayer ?: return false
                    if (goBack) {
                        vlc.time = (vlc.time - 10_000L).coerceAtLeast(0L)
                        showGestureHud("⏪ -10ث")
                    } else {
                        vlc.time = vlc.time + 10_000L
                        showGestureHud("⏩ +10ث")
                    }
                    updateVlcProgressUi()
                    return true
                }
                val exo = player ?: return false
                if (goBack) {
                    exo.seekTo((exo.currentPosition - 10_000).coerceAtLeast(0))
                    showGestureHud("⏪ -10ث")
                } else {
                    exo.seekTo(exo.currentPosition + 10_000)
                    showGestureHud("⏩ +10ث")
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (e1 == null || abs(distanceX) > abs(distanceY)) return false
                val h = (if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) vlcTouchLayer.height else playerView.height).coerceAtLeast(1)
                val w = (if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) vlcTouchLayer.width else playerView.width).coerceAtLeast(1)
                val deltaPct = distanceY / (h * 0.65f)
                val isLeftSide = e1.x < (w / 2f)

                if (isLeftSide) {
                    val lp = window.attributes
                    val cur = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                    val next = (cur + deltaPct).coerceIn(0.05f, 1.0f)
                    lp.screenBrightness = next
                    window.attributes = lp
                    showGestureHud("☀ ${(next * 100).toInt()}%")
                } else {
                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val deltaSteps = if (deltaPct > 0.03f) 1 else if (deltaPct < -0.03f) -1 else 0
                    if (deltaSteps != 0) {
                        val nextVol = (curVol + deltaSteps).coerceIn(0, maxVolume)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                        showGestureHud("🔊 ${(nextVol * 100) / maxVolume}%")
                    }
                }
                return true
            }
        })

        playerView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                tvGestureHud.postDelayed({ tvGestureHud.visibility = View.GONE }, 600)
            }
            detector.onTouchEvent(event)
            false
        }

        vlcTouchLayer.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                tvGestureHud.postDelayed({ tvGestureHud.visibility = View.GONE }, 600)
            }
            detector.onTouchEvent(event)
            true
        }
    }

    private fun showGestureHud(text: String) {
        tvGestureHud.text = text
        tvGestureHud.visibility = View.VISIBLE
        tvGestureHud.removeCallbacks(hideHudRunnable)
        tvGestureHud.postDelayed(hideHudRunnable, 900)
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        if (currentEngine == VlcPlayerEngine.EngineMode.LIBVLC) {
            val vlc = vlcPlayer
            if (vlc != null) {
                if (!vlcViewsAttached) {
                    vlc.attachViews(vlcView, null, false, false)
                    vlcViewsAttached = true
                }
                if (activeUrl.isNotEmpty()) {
                    vlc.play()
                }
            }
        } else {
            playerView.onResume()
            if (player?.playWhenReady == true && player?.playbackState != Player.STATE_ENDED) {
                player?.play()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        topBar.removeCallbacks(reconnectRunnable)
        vlcBottomBar.removeCallbacks(hideVlcChromeRunnable)
        vlcBottomBar.removeCallbacks(vlcProgressRunnable)
        if (!isInPictureInPictureMode) {
            playerView.onPause()
            player?.pause()
            vlcPlayer?.pause()
            vlcIsPlayingState = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Throwable) {
        }
        networkCallback = null
        topBar.removeCallbacks(reconnectRunnable)
        vlcBottomBar.removeCallbacks(hideVlcChromeRunnable)
        vlcBottomBar.removeCallbacks(vlcProgressRunnable)
        tvGestureHud.removeCallbacks(hideHudRunnable)
        playerView.player = null
        player?.release()
        player = null
        try { vlcPlayer?.stop() } catch (_: Throwable) {}
        if (vlcViewsAttached) {
            try { vlcPlayer?.detachViews() } catch (_: Throwable) {}
            vlcViewsAttached = false
        }
        try { vlcPlayer?.release() } catch (_: Throwable) {}
        vlcPlayer = null
    }
}
