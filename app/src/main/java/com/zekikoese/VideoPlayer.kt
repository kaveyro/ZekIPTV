package com.zekikoese

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.zekikoese.ui.LocalInPictureInPicture
import com.zekikoese.ui.LocalIsTv
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_RECONNECT_ATTEMPTS = 5
private const val DEFAULT_USER_AGENT = "IPTV/1.2 (Android TV)"
private const val MAX_NUMBER_DIGITS = 4

/** Erst nach so langer störungsfreier Wiedergabe zählen Verbindungsabbrüche wieder von vorn. */
private const val STABLE_PLAYBACK_MS = 10_000L

/** Bedenkzeit am Ende einer Episode, bevor die nächste startet. */
private const val NEXT_EPISODE_SECONDS = 10

/** Handy: Wischen über die ganze Bildbreite spult so weit. */
private const val SWIPE_SEEK_RANGE_MS = 180_000L

/** Ziffer einer Zahlentaste (Fernbedienung oder Nummernblock), sonst null. */
private fun digitOf(keyCode: Int): Int? = when (keyCode) {
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
    in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_0
    else -> null
}

@OptIn(UnstableApi::class)
private fun resizeModeOf(mode: String): Int = when (mode) {
    "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
}

private fun resizeLabelOf(mode: String): String = when (mode) {
    "zoom" -> "Zoom"
    "fill" -> "Strecken"
    else -> "Anpassen"
}

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayer(
    media: PlayingMedia,
    mainViewModel: MainViewModel,
    epg: EpgNowNext,
    channelNumber: Int?,
    resumeMs: Long,
    sleepMinutes: Int?,
    resizeMode: String,
    autoFrameRate: Boolean,
    timeshiftEnabled: Boolean,
    onCycleResize: () -> Unit,
    onJumpToNumber: ((Int) -> Boolean)?,
    channelNameForNumber: ((Int) -> String?)?,
    onBack: () -> Unit,
    onZap: ((Int) -> Unit)?,
    onSwapLast: (() -> Unit)?,
    onCycleSleep: () -> Unit,
    sleepWarningSeconds: Int?,
    onExtendSleep: () -> Unit,
    dpadZap: Boolean,
    nextEpisode: SeriesEpisode?,
    onPlayNext: () -> Unit,
    onSaveResume: (String, Long, Long) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // Immer die aktuellen Referenzen verwenden (factory/Listener laufen nur einmal).
    val currentOnZap by rememberUpdatedState(onZap)
    val currentOnSwapLast by rememberUpdatedState(onSwapLast)
    val currentMedia by rememberUpdatedState(media)
    val currentOnSaveResume by rememberUpdatedState(onSaveResume)
    val currentOnJumpToNumber by rememberUpdatedState(onJumpToNumber)
    val currentOnBack by rememberUpdatedState(onBack)
    val currentNextEpisode by rememberUpdatedState(nextEpisode)
    val currentSleepWarning by rememberUpdatedState(sleepWarningSeconds)
    val currentOnExtendSleep by rememberUpdatedState(onExtendSleep)
    val currentDpadZap by rememberUpdatedState(dpadZap)
    val inPip = LocalInPictureInPicture.current

    var showMenu by remember { mutableStateOf(false) }
    // Senderlisten-Overlay (DPAD-LINKS bei Live): als MutableState, damit die einmalig
    // laufende View-Factory und der Visibility-Listener stets den aktuellen Wert sehen.
    val showChannelList = remember { mutableStateOf(false) }
    // DPAD-HOCH (Live): Info-Leiste erneut einblenden — Zähler als MutableState, damit die
    // einmalig laufende View-Factory ihn erhöhen kann und der LaunchedEffect neu anläuft.
    val infoTrigger = remember { mutableStateOf(0) }
    // Sender-Direktwahl: eingetippte Ziffern (als MutableState, damit die View-Factory sie sieht).
    val numberInput = remember { mutableStateOf("") }
    // Smartphone: Sichtbarkeit der Transportleiste — daran hängt die Touch-Button-Reihe.
    val isTv = LocalIsTv.current
    val controllerVisible = remember { mutableStateOf(false) }
    // Referenz auf die PlayerView, um den Tasten-Fokus nach Dialog/Steuerleiste zurückzuholen.
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }
    // Auto-Reconnect: Live-Streams reißen gern ab; mit Backoff neu verbinden.
    var reconnectAttempt by remember { mutableStateOf(0) }
    var reconnectTrigger by remember { mutableStateOf(0) }
    // Abbrüche in Folge (die Anzeige oben endet schon mit dem ersten Bild) und Beginn der
    // laufenden Wiedergabe.
    var failures by remember { mutableStateOf(0) }
    var playingSince by remember { mutableStateOf(0L) }
    // Episode zu Ende: Sekunden bis zur nächsten (null = keine Ankündigung).
    val nextCountdown = remember { mutableStateOf<Int?>(null) }
    // TV: Links/Rechts spult in Filmen — Zielposition, bis sie angesprungen ist.
    val seekTarget = remember { mutableStateOf<Long?>(null) }
    // Handy: Anzeige zur laufenden Wischgeste (Lautstärke, Helligkeit, Position).
    val gestureHint = remember { mutableStateOf<String?>(null) }
    var playerError by remember { mutableStateOf<String?>(null) }
    // Timeshift: aktueller Rekorder + Abstand zum Live-Bild (ms) für Badge und Menü.
    val recorder = remember { mutableStateOf<TimeshiftRecorder?>(null) }
    var timeshiftActive by remember { mutableStateOf(false) }
    var liveOffsetMs by remember { mutableStateOf(0L) }
    // Nach Rückkehr aus dem Hintergrund neu einschalten (Aufnahme wird dort gestoppt).
    var retuneKey by remember { mutableStateOf(0) }
    // Timeshift-Start: bis der Rekorder bereit ist, ist der Player gestoppt (kein Buffering-Spinner).
    var timeshiftStarting by remember { mutableStateOf(false) }

    // Cross-Protocol-Redirects erlauben: VOD-/Serien-Streams dieses Anbieters leiten
    // von http auf https um — das folgt ExoPlayers HTTP-Quelle standardmäßig nicht.
    // Eigene Referenz, damit User-Agent/Referrer pro Stream gesetzt werden können (#EXTVLCOPT).
    val httpFactory = remember {
        DefaultHttpDataSource.Factory()
            .setUserAgent(DEFAULT_USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
    }
    val exoPlayer = remember {
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        // FFmpeg-Decoder als Rückfallebene: Geräte-Decoder (inkl. Dolby-Passthrough am TV)
        // haben Vorrang, FFmpeg springt nur für sonst nicht abspielbare Tonformate ein.
        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            // Spul-Schritte der Steuerleiste: 10 s zurück / 30 s vor (VOD/Serien).
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            // Audio-Fokus anfordern + als Medien-Ton kennzeichnen: sorgt für korrekte
            // Tonausgabe/Routing auf TV-Geräten und pausiert/duckt andere Audioquellen.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true
            )
            // Kopfhörer abgezogen / Bluetooth getrennt -> pausieren statt laut weiterspielen.
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    // MediaSession: Medientasten der Fernbedienung und System-Mediensteuerung. Eindeutige ID,
    // da beim Überblenden zwischen zwei Player-Instanzen kurz beide existieren können.
    val mediaSession = remember {
        MediaSession.Builder(context, exoPlayer)
            .setId("zekiptv-${System.nanoTime()}")
            .build()
    }

    // Listener separat registrieren, damit er die Compose-States sieht.
    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val httpStatus = generateSequence(error.cause) { it.cause }
                    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()?.responseCode
                // 4xx (Zugang verweigert, nicht gefunden …) wird durch Wiederholen nicht besser —
                // sofort melden statt ~30 s Reconnect-Versuche abzuwarten (außer Timeout/Rate-Limit).
                val permanent = httpStatus != null && httpStatus in 400..499 && httpStatus != 408 && httpStatus != 429
                if (permanent || !scheduleReconnect()) {
                    reconnectAttempt = 0
                    playerError = playbackErrorMessage(error.errorCode, httpStatus, error.errorCodeName)
                }
            }

            /** Neuen Versuch einplanen; false, wenn schon zu viele in Folge gescheitert sind. */
            private fun scheduleReconnect(): Boolean {
                if (playingSince > 0 && SystemClock.elapsedRealtime() - playingSince > STABLE_PLAYBACK_MS) failures = 0
                playingSince = 0
                if (failures >= MAX_RECONNECT_ATTEMPTS) return false
                failures++
                reconnectAttempt = failures
                reconnectTrigger++
                return true
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    reconnectAttempt = 0
                    playerError = null
                    if (playingSince == 0L) playingSince = SystemClock.elapsedRealtime()
                } else if (playbackState == Player.STATE_ENDED) {
                    onEnded()
                }
            }

            private fun onEnded() {
                if (currentMedia.isLive) {
                    // Ein Live-Sender „endet“ nicht: Der Server hat die Verbindung regulär
                    // geschlossen — ohne neuen Versuch bliebe das letzte Bild stehen.
                    if (!scheduleReconnect()) {
                        reconnectAttempt = 0
                        playerError = "Der Sender überträgt derzeit nicht."
                    }
                    return
                }
                saveVodPosition(exoPlayer, currentMedia, currentOnSaveResume)
                if (currentNextEpisode != null) nextCountdown.value = NEXT_EPISODE_SECONDS else currentOnBack()
            }

            // Bildschirm nur anlassen, solange wirklich abgespielt (bzw. gepuffert) wird — nicht
            // bei Pause, Fehler oder Ende (Einbrenngefahr am TV, Akku am Handy).
            override fun onEvents(player: Player, events: Player.Events) {
                playerViewRef?.keepScreenOn = player.playWhenReady &&
                    (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    // Verbindungsabbruch: mit wachsendem Abstand neu verbinden (2s, 4s, 6s, ...).
    LaunchedEffect(reconnectTrigger) {
        if (reconnectTrigger > 0) {
            delay(2_000L * failures)
            // App inzwischen verlassen: erst bei der Rückkehr verbinden (siehe ON_START) — im
            // Hintergrund liefe sonst der Ton weiter und die Verbindung wäre belegt.
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
            // Timeshift: die beendete Aufnahme lässt sich nicht fortsetzen — neu einschalten.
            if (recorder.value != null && exoPlayer.playbackState == Player.STATE_ENDED) {
                retuneKey++
                return@LaunchedEffect
            }
            // Live: an den aktuellen Live-Rand springen — nach längerem Abbruch liegt die alte
            // Position sonst außerhalb des HLS-Fensters (BehindLiveWindowException).
            if (currentMedia.isLive) exoPlayer.seekToDefaultPosition()
            // Ohne play(): Eine Pause des Nutzers bleibt bestehen.
            exoPlayer.prepare()
        }
    }

    // Kanal-/Medienwechsel ohne Player-Neuaufbau; VOD an gespeicherter Position fortsetzen.
    LaunchedEffect(media.url, timeshiftEnabled, retuneKey) {
        reconnectAttempt = 0
        reconnectTrigger = 0 // geplanten Versuch für den bisherigen Sender verwerfen
        playingSince = 0
        nextCountdown.value = null
        seekTarget.value = null
        playerError = null
        recorder.value?.stop()
        recorder.value = null
        timeshiftActive = false
        liveOffsetMs = 0L
        val userAgent = media.userAgent ?: DEFAULT_USER_AGENT
        httpFactory.setUserAgent(userAgent)
        httpFactory.setDefaultRequestProperties(
            media.referrer?.let { mapOf("Referer" to it) } ?: emptyMap()
        )
        val item = MediaItem.Builder()
            .setMediaMetadata(MediaMetadata.Builder().setTitle(media.title).build())
        if (media.isLive && timeshiftEnabled && TimeshiftRecorder.supports(media.url)) {
            // Erst die bisherige Verbindung schließen — viele Konten erlauben nur eine.
            exoPlayer.stop()
            val cacheDir = context.cacheDir
            val session = TimeshiftRecorder(
                url = media.url,
                userAgent = userAgent,
                referrer = media.referrer,
                dir = File(TimeshiftRecorder.baseDir(cacheDir), System.nanoTime().toString()),
                maxBytes = TimeshiftRecorder.maxBytesFor(cacheDir)
            )
            session.start()
            recorder.value = session
            timeshiftStarting = true
            val ready = try {
                session.awaitReady(15_000)
            } finally {
                timeshiftStarting = false
            }
            // Während des Wartens verlassen: Die Aufnahme ist beendet — bei der Rückkehr neu beginnen.
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                exoPlayer.playWhenReady = true
                lifecycleOwner.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                retuneKey++
                return@LaunchedEffect
            }
            if (ready) {
                timeshiftActive = true
                item.setUri(Uri.fromFile(session.playlistFile))
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    // Nah am Live-Rand starten (Standard wären 3 Segmentdauern Abstand).
                    .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(3_000).build())
            } else {
                // Aufnahme klappt nicht (z. B. kein TS-Stream) — direkt abspielen.
                session.stop()
                recorder.value = null
                item.setUri(media.url)
            }
        } else {
            item.setUri(media.url)
        }
        exoPlayer.setMediaItem(item.build())
        exoPlayer.prepare()
        if (!media.isLive && resumeMs > 10_000) {
            exoPlayer.seekTo(resumeMs)
        }
        exoPlayer.playWhenReady = true
        // Wiedergabeposition periodisch sichern (nur VOD/Serien).
        if (!media.isLive) {
            while (true) {
                delay(15_000)
                saveVodPosition(exoPlayer, currentMedia, currentOnSaveResume)
            }
        }
    }

    // Neuer Sender: Abbrüche des vorigen zählen nicht mehr.
    LaunchedEffect(media.url) { failures = 0 }

    // Ende einer Episode: herunterzählen, dann die nächste starten.
    LaunchedEffect(nextCountdown.value) {
        val seconds = nextCountdown.value ?: return@LaunchedEffect
        delay(1_000)
        if (seconds > 1) nextCountdown.value = seconds - 1 else onPlayNext()
    }

    // Spulen per Links/Rechts: erst springen, wenn die Taste kurz ruht (nicht bei jedem Schritt puffern).
    LaunchedEffect(seekTarget.value) {
        val target = seekTarget.value ?: return@LaunchedEffect
        delay(450)
        exoPlayer.seekTo(target)
        delay(800)
        seekTarget.value = null
    }

    // Zurück: erst Direktwahl verwerfen, dann (TV) die Steuerleiste ausblenden, dann verlassen.
    BackHandler {
        val controlsVisible = playerViewRef?.isControllerFullyVisible == true
        when (playerBackAction(numberInput.value.isNotEmpty(), controlsVisible, isTv)) {
            PlayerBackAction.CLEAR_NUMBER -> numberInput.value = ""
            PlayerBackAction.HIDE_CONTROLS -> playerViewRef?.hideController()
            PlayerBackAction.EXIT -> onBack()
        }
    }

    // Smartphone: Wiedergabe im immersiven Vollbild — Status-/Navigationsleiste ausblenden und
    // ins Querformat drehen, damit das Bild den ganzen Schirm nutzt. Beim Verlassen zurücksetzen.
    // (Auf dem TV läuft ohnehin Vollbild-Querformat, daher nur für Touch-Geräte.)
    if (!isTv) {
        val activity = context as? Activity
        DisposableEffect(Unit) {
            val previousOrientation = activity?.requestedOrientation
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            val controller = activity?.window?.let {
                WindowCompat.getInsetsController(it, it.decorView)
            }
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
            onDispose {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                // Per Wischgeste geänderte Helligkeit gilt nur im Player.
                activity?.window?.let { window ->
                    window.attributes = window.attributes.apply {
                        screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    }
                }
                activity?.requestedOrientation =
                    previousOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    // Abstand zum Live-Bild verfolgen (Timeshift-Badge, "Zum Live-Bild" im Menü).
    LaunchedEffect(media.url, timeshiftActive) {
        if (!media.isLive) return@LaunchedEffect
        while (true) {
            // currentLiveOffset braucht Uhrzeit-Tags (PROGRAM-DATE-TIME). Die lokale Timeshift-Liste
            // hat bewusst keine — sonst würde ExoPlayer nach einer Pause per Tempoanpassung heimlich
            // wieder zum Live-Bild aufholen. Dann: Fensterlänge minus Position.
            val offset = exoPlayer.currentLiveOffset.takeIf { it != C.TIME_UNSET }
                ?: exoPlayer.duration.takeIf { it != C.TIME_UNSET && exoPlayer.isCurrentMediaItemLive }
                    ?.let { (it - exoPlayer.currentPosition).coerceAtLeast(0L) }
            liveOffsetMs = offset ?: 0L
            delay(1_000)
        }
    }

    // HOME/Standby: Filme pausieren, Live-Verbindung trennen; bei Rückkehr fortsetzen.
    DisposableEffect(lifecycleOwner) {
        // Nur fortsetzen, wenn vor dem Verlassen auch abgespielt wurde (nicht nach manueller Pause).
        var resumeOnStart = true
        var disconnected = false
        // ON_START kommt auch direkt beim Öffnen des Players — da ist noch nichts eingelegt.
        var wasStopped = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    wasStopped = true
                    resumeOnStart = exoPlayer.playWhenReady
                    exoPlayer.pause()
                    reconnectTrigger = 0
                    if (currentMedia.isLive) {
                        // Verbindung freigeben: Viele Konten erlauben nur eine, sie wäre sonst für
                        // andere Geräte belegt. Auch keine endlose Timeshift-Aufnahme im Hintergrund.
                        recorder.value?.stop()
                        recorder.value = null
                        exoPlayer.stop()
                        disconnected = true
                    } else {
                        saveVodPosition(exoPlayer, currentMedia, currentOnSaveResume)
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (disconnected) {
                        disconnected = false
                        if (resumeOnStart || timeshiftActive) retuneKey++
                    } else if (exoPlayer.playbackState != Player.STATE_ENDED) {
                        // Abbruch kurz vor dem Verlassen: Der verschobene Neuversuch folgt jetzt.
                        if (wasStopped && exoPlayer.playbackState == Player.STATE_IDLE && playerError == null) exoPlayer.prepare()
                        if (resumeOnStart) exoPlayer.play()
                    }
                    wasStopped = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            saveVodPosition(exoPlayer, currentMedia, currentOnSaveResume)
            recorder.value?.stop()
            mediaSession.release()
            exoPlayer.release()
        }
    }

    // TV: Bildwiederholrate an das Video anpassen (25/50 fps -> 50 Hz, Filme -> 23,976/24 Hz),
    // damit Schwenks nicht ruckeln. Wir schalten den Anzeigemodus selbst — Media3s eigene
    // Frame-Rate-Strategie dann aus, sonst konkurrieren beide.
    val frameRateController = remember(autoFrameRate, isTv) {
        (context as? Activity)?.takeIf { autoFrameRate && isTv }?.let(::FrameRateController)
    }
    DisposableEffect(frameRateController) {
        if (frameRateController != null) {
            exoPlayer.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        }
        // Erst beim Verlassen des Players (nicht beim Zappen) den alten Modus wiederherstellen.
        onDispose { frameRateController?.restore() }
    }
    DisposableEffect(frameRateController, media.url) {
        val controller = frameRateController ?: return@DisposableEffect onDispose { }
        val estimator = FrameRateEstimator()
        val reported = AtomicBoolean(false)
        val mainHandler = Handler(Looper.getMainLooper())
        // Läuft auf dem Playback-Thread: Bildrate aus dem Format oder aus den Zeitstempeln.
        val listener = VideoFrameMetadataListener { presentationTimeUs, _, format, _ ->
            if (reported.get()) return@VideoFrameMetadataListener
            val fps = format.frameRate.takeIf { it > 0f } ?: estimator.onFrame(presentationTimeUs)
            if (fps != null && reported.compareAndSet(false, true)) {
                mainHandler.post { controller.onFrameRate(fps) }
            }
        }
        exoPlayer.setVideoFrameMetadataListener(listener)
        onDispose { exoPlayer.clearVideoFrameMetadataListener(listener) }
    }

    // Direktwahl: 2 s nach der letzten Ziffer (oder sofort bei 4 Ziffern) umschalten.
    // Gibt es die Nummer nicht, kurz einen Hinweis zeigen statt kommentarlos nichts zu tun.
    var numberNotFound by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(numberInput.value) {
        val input = numberInput.value
        if (input.isEmpty()) return@LaunchedEffect
        numberNotFound = null
        if (input.length < MAX_NUMBER_DIGITS) delay(2_000)
        val found = currentOnJumpToNumber?.invoke(input.toInt()) ?: true
        numberInput.value = ""
        if (!found) numberNotFound = input
    }
    LaunchedEffect(numberNotFound) {
        if (numberNotFound != null) {
            delay(2_500)
            numberNotFound = null
        }
    }

    // Info-Overlay kurz einblenden: bei jedem (neuen) Medium (auch nach Zappen) und
    // auf DPAD-HOCH (infoTrigger).
    var overlayVisible by remember { mutableStateOf(false) }
    LaunchedEffect(media.url, infoTrigger.value) {
        overlayVisible = true
        delay(5_000)
        overlayVisible = false
    }

    val retryFocus = remember { FocusRequester() }

    val nextFocus = remember { FocusRequester() }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isTv || inPip) Modifier else Modifier.pointerInput(Unit) {
                        playerGestures(context, exoPlayer, { controllerVisible.value }, gestureHint)
                    }
                ),
            factory = { ctx ->
                // dispatchKeyEvent abfangen: DPAD hoch/runter zappt (nur Live, solange die
                // Transportleiste nicht sichtbar ist), MENÜ öffnet das Wiedergabe-Menü.
                object : PlayerView(ctx) {
                    // Taste, deren Loslassen noch zu einer bereits behandelten Aktion gehört.
                    private var swallowUp = 0

                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        if (event.action == KeyEvent.ACTION_UP && event.keyCode == swallowUp) {
                            swallowUp = 0
                            return true
                        }
                        // Vorwarnung des Sleep-Timers: OK verlängert.
                        if (currentSleepWarning != null && event.action == KeyEvent.ACTION_DOWN &&
                            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
                        ) {
                            swallowUp = event.keyCode
                            currentOnExtendSleep()
                            return true
                        }
                        val bare = !isControllerFullyVisible && !showChannelList.value
                        // Filme/Serien: LINKS/RECHTS spult direkt, ohne erst die Steuerleiste zu öffnen.
                        val left = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                        if ((left || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) && bare && !currentMedia.isLive &&
                            exoPlayer.isCurrentMediaItemSeekable && exoPlayer.duration > 0
                        ) {
                            // Gehaltene Taste: nur jede vierte Wiederholung (~5 Schritte pro Sekunde).
                            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount % 4 == 0) {
                                val base = seekTarget.value ?: exoPlayer.currentPosition
                                seekTarget.value = (base + seekStepMs(!left, event.repeatCount))
                                    .coerceIn(0L, (exoPlayer.duration - 1_000).coerceAtLeast(0L))
                            }
                            return true
                        }
                        // Wahlweise (Einstellungen): HOCH/RUNTER schaltet bei Live-TV um.
                        val zap = currentOnZap
                        if (currentDpadZap && zap != null && bare &&
                            (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                        ) {
                            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                                zap(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) +1 else -1)
                            }
                            return true
                        }
                        // NUR die MENÜ-Taste (und ggf. physische Kanaltasten) abfangen.
                        // ALLE DPAD-Tasten gehen bewusst an die Standard-Steuerleiste, damit
                        // OK = Pause/Steuerleiste, Pfeile = navigieren usw. zuverlässig bleiben.
                        // (Zappen/Rücksprung laufen konfliktfrei über das MENÜ.)
                        // Solange die Senderliste offen ist, alle LEFT-Events schlucken — sonst
                        // zeigt das ACTION_UP des öffnenden Tastendrucks die Steuerleiste an.
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && showChannelList.value) {
                            return true
                        }
                        // HOCH = Programm-Info (nur Live, Steuerleiste unsichtbar). WICHTIG: beide
                        // Actions schlucken — die PlayerView blendet ihre Steuerleiste sonst schon
                        // beim ACTION_UP des Tastendrucks ein.
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                            currentMedia.isLive && !isControllerFullyVisible && !showChannelList.value
                        ) {
                            if (event.action == KeyEvent.ACTION_DOWN) infoTrigger.value++
                            return true
                        }
                        // Zifferntasten (nur Live): Sender-Direktwahl.
                        val digit = digitOf(event.keyCode)
                        if (digit != null && currentOnJumpToNumber != null) {
                            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                                numberInput.value.length < MAX_NUMBER_DIGITS &&
                                !(digit == 0 && numberInput.value.isEmpty()) // keine führende Null
                            ) {
                                numberInput.value += digit
                            }
                            return true
                        }
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            when (event.keyCode) {
                                KeyEvent.KEYCODE_MENU -> {
                                    showMenu = true
                                    return true
                                }
                                KeyEvent.KEYCODE_DPAD_LEFT -> {
                                    // LINKS öffnet die Senderliste — nur bei Live und nur solange
                                    // die Steuerleiste unsichtbar ist (dort behält LINKS = Spulen).
                                    if (currentMedia.isLive && !isControllerFullyVisible && !showChannelList.value) {
                                        showChannelList.value = true
                                        return true
                                    }
                                }
                                KeyEvent.KEYCODE_CHANNEL_UP -> {
                                    currentOnZap?.let { it(+1); return true }
                                }
                                KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                                    currentOnZap?.let { it(-1); return true }
                                }
                            }
                        }
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    player = exoPlayer
                    useController = true            // D-Pad-freundliche Standard-Transportleiste
                    // TV: Steuerleiste nicht automatisch einblenden — sie erscheint auf OK/Pfeil.
                    // Smartphone: beim Start/Antippen zeigen (Standard-Touch-Verhalten).
                    controllerAutoShow = !isTv
                    keepScreenOn = true             // bis zum ersten Player-Ereignis (siehe onEvents)
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING) // Spinner beim Start/Zappen
                    setBackgroundColor(android.graphics.Color.BLACK)
                    // Fokussierbar, damit MENÜ/Kanaltasten ankommen und die Steuerleiste reagiert.
                    isFocusable = true
                    isFocusableInTouchMode = true
                    // Wenn die Steuerleiste ausgeblendet wird, wandert der Fokus sonst ins Leere
                    // (die Controller-Buttons verschwinden) — dann käme MENÜ nicht mehr an.
                    // Fokus deshalb zurück auf die PlayerView holen.
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { visibility ->
                            // Sichtbarkeit für die Touch-Button-Reihe (Smartphone) spiegeln.
                            controllerVisible.value = visibility == android.view.View.VISIBLE
                            // Nicht den Fokus an sich reißen, solange das Senderlisten-Overlay
                            // offen ist — sonst verliert dessen Liste die D-Pad-Steuerung.
                            if (visibility != android.view.View.VISIBLE && !showChannelList.value &&
                                nextCountdown.value == null
                            ) {
                                requestFocus()
                            }
                        }
                    )
                    playerViewRef = this
                    requestFocus()
                }
            },
            update = { view ->
                view.resizeMode = resizeModeOf(resizeMode)
                // Bild-in-Bild: nur das Video, keine Steuerleiste.
                view.useController = !inPip
                if (inPip) view.hideController()
            }
        )

        // Timeshift: Rückstand zum Live-Bild oben rechts, solange man zeitversetzt schaut.
        // Handy: nicht über der Touch-Button-Reihe — bei sichtbarer Steuerleiste zeigt die Zeitleiste die Position.
        if (media.isLive && liveOffsetMs > 15_000 && !inPip && numberInput.value.isEmpty() &&
            (isTv || !controllerVisible.value)
        ) {
            val seconds = liveOffsetMs / 1000
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_fast_rewind),
                    contentDescription = "Zeitversetzt",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "−%d:%02d".format(seconds / 60, seconds % 60),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        // Direktwahl-Anzeige oben rechts: Nummer + Name des Zielsenders (bzw. Hinweis).
        val typed = numberInput.value
        val missing = numberNotFound
        if ((typed.isNotEmpty() || missing != null) && !inPip) {
            val target = typed.takeIf { it.isNotEmpty() }?.let { channelNameForNumber?.invoke(it.toInt()) }
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(32.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 24.dp, vertical = 8.dp)
            ) {
                Text(
                    text = typed.ifEmpty { missing.orEmpty() },
                    color = Color.White,
                    style = MaterialTheme.typography.displayMedium
                )
                Text(
                    text = when {
                        typed.isEmpty() -> "Sender $missing nicht vorhanden"
                        target != null -> target
                        else -> "–"
                    },
                    color = if (typed.isEmpty()) Color(0xFFFFB4AB) else Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    modifier = Modifier.widthIn(max = 360.dp)
                )
            }
        }

        // Spulen (TV) bzw. Wischgeste (Handy): Zielposition, Lautstärke, Helligkeit.
        val hint = seekTarget.value?.let { "${positionLabel(it)} / ${positionLabel(exoPlayer.duration.coerceAtLeast(0L))}" }
            ?: gestureHint.value
        if (hint != null && !inPip) {
            Text(
                text = hint,
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 24.dp, vertical = 12.dp)
            )
        }

        // Sleep-Timer: letzte Minute ankündigen statt kommentarlos abzuschalten.
        if (sleepWarningSeconds != null && !inPip) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (controllerVisible.value) 120.dp else 40.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.8f))
                    .padding(horizontal = 24.dp, vertical = 14.dp)
            ) {
                Text(
                    text = "Sleep-Timer: Wiedergabe endet in $sleepWarningSeconds s",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
                if (isTv) {
                    Text(
                        text = "OK = 30 min verlängern",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleMedium
                    )
                } else {
                    TvButton(text = "30 min verlängern", onClick = onExtendSleep)
                }
            }
        }

        // Ende einer Episode: nächste Folge ankündigen.
        val countdown = nextCountdown.value
        LaunchedEffect(countdown != null) {
            if (countdown == null || !isTv) return@LaunchedEffect
            repeat(10) {
                awaitFrame()
                if (runCatching { nextFocus.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }
        if (countdown != null && nextEpisode != null && !inPip) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(32.dp)
                    .widthIn(max = 460.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(24.dp)
            ) {
                Text(
                    text = "Nächste Folge in $countdown s",
                    color = Color.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${episodeCode(nextEpisode)} · ${nextEpisode.title}",
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2
                )
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvButton(
                        text = "Jetzt abspielen",
                        onClick = onPlayNext,
                        modifier = Modifier.focusRequester(nextFocus)
                    )
                    TvButton(
                        text = "Beenden",
                        onClick = onBack,
                        containerColor = Color.White.copy(alpha = 0.15f),
                        contentColor = Color.White
                    )
                }
            }
        }

        // Fehler: Fokus auf "Erneut versuchen", damit die Fernbedienung die Knöpfe erreicht.
        LaunchedEffect(playerError != null) {
            if (playerError == null || !isTv) return@LaunchedEffect
            repeat(10) {
                awaitFrame()
                if (runCatching { retryFocus.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }

        // Timeshift startet: Hinweis statt minutenlang schwarzem Bild.
        if (timeshiftStarting && !inPip) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "Sender wird gestartet (Timeshift)…",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        // Filme/Serien: Titelzeile mit Endzeit auch, solange die Steuerleiste sichtbar ist.
        val vodInfoVisible = !media.isLive && controllerVisible.value
        var vodTimes by remember(media.url) { mutableStateOf<String?>(null) }
        LaunchedEffect(media.url, overlayVisible || vodInfoVisible) {
            if (media.isLive || !(overlayVisible || vodInfoVisible)) return@LaunchedEffect
            while (true) {
                val duration = exoPlayer.duration
                vodTimes = if (duration != C.TIME_UNSET && duration > 0) {
                    val remaining = (duration - exoPlayer.currentPosition).coerceAtLeast(0L)
                    "Endet um ${clockLabel(System.currentTimeMillis() + remaining)} · ${remainingLabel(remaining)}"
                } else null
                delay(1_000)
            }
        }

        if (!inPip && (overlayVisible || vodInfoVisible || reconnectAttempt > 0 || playerError != null)) {
            // Uhrzeit zum Einblende-Zeitpunkt (Overlay lebt nur wenige Sekunden).
            val timeText = remember(overlayVisible, infoTrigger.value, media.url) {
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            }
            // Scrim-Verlauf von oben statt flacher schwarzer Box — kinoartiger Look.
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
                        )
                    )
                    // Handy: unter Zurück-Knopf und Knopfreihe beginnen, solange diese sichtbar sind.
                    .padding(
                        start = 40.dp,
                        end = 40.dp,
                        top = if (!isTv && controllerVisible.value) 76.dp else 28.dp,
                        bottom = 28.dp
                    )
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        // Sendernummer (Position in der aktuellen Zap-Liste) vor dem Titel.
                        text = channelNumber?.let { "$it · ${media.title}" } ?: media.title,
                        color = Color.White,
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = timeText,
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                val times = vodTimes
                if (!media.isLive && times != null) {
                    Text(
                        text = times,
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                if (epg.now != null) {
                    Text(
                        text = "Jetzt: ${epg.now}",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.titleMedium
                    )
                    // Zeitfenster und Restzeit der laufenden Sendung.
                    val start = epg.nowStartMs
                    val stop = epg.nowStopMs
                    if (start != null && stop != null) {
                        Text(
                            text = programmeTimesLabel(start, stop, System.currentTimeMillis()),
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    val progress = epg.progress
                    if (progress != null) {
                        Spacer(Modifier.height(6.dp))
                        // Fortschritt der laufenden Sendung.
                        Box(
                            modifier = Modifier
                                .width(360.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Color.White.copy(alpha = 0.25f))
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(progress)
                                    .height(4.dp)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                }
                if (epg.next != null) {
                    Text(
                        text = epg.nextStartMs?.let { "Ab ${clockLabel(it)}: ${epg.next}" } ?: "Gleich: ${epg.next}",
                        color = Color.White.copy(alpha = 0.6f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                if (reconnectAttempt > 0) {
                    Text(
                        text = "Verbindung unterbrochen – neuer Versuch ($reconnectAttempt/$MAX_RECONNECT_ATTEMPTS)…",
                        color = Color(0xFFFFB4AB),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                val error = playerError
                if (error != null) {
                    Text(
                        text = error,
                        color = Color(0xFFFFB4AB),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(12.dp))
                    // Kein Sackgassen-Fehler: direkt neu versuchen oder (Live) weiterzappen.
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(
                            text = "Erneut versuchen",
                            onClick = {
                                playerError = null
                                reconnectAttempt = 0
                                failures = 0
                                retuneKey++
                            },
                            modifier = Modifier.focusRequester(retryFocus)
                        )
                        val zap = currentOnZap
                        if (zap != null) {
                            TvButton(
                                text = "Nächster Sender",
                                onClick = { zap(+1) },
                                containerColor = Color.White.copy(alpha = 0.15f),
                                contentColor = Color.White
                            )
                        }
                    }
                }
                if (sleepMinutes != null) {
                    Text(
                        text = "Sleep-Timer: $sleepMinutes min",
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        // Smartphone: sichtbarer Zurück-Button oben links (verlässt die Wiedergabe) — erscheint
        // zusammen mit der Transportleiste.
        if (!isTv && !inPip && controllerVisible.value && !showChannelList.value) {
            PhoneBackButton(
                onClick = onBack,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
            )
        }

        // Smartphone: Touch-Buttons für die sonst nur per Fernbedienung erreichbaren
        // Funktionen (Programm-Info, Zappen, Wiedergabe-Menü). Erscheinen zusammen mit der
        // Transportleiste (Tippen auf das Bild). Die früher hier verankerte Senderliste
        // entfällt auf dem Handy — Senderwechsel per Zap-Buttons bzw. Zurück zur Live-Liste.
        if (!isTv && !inPip && controllerVisible.value && !showChannelList.value) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (media.isLive) {
                    IconButton(onClick = { infoTrigger.value++ }) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = "Programm-Info",
                            tint = Color.White
                        )
                    }
                }
                currentOnZap?.let { zap ->
                    IconButton(onClick = { zap(+1) }) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowUp,
                            contentDescription = "Nächster Sender",
                            tint = Color.White
                        )
                    }
                    IconButton(onClick = { zap(-1) }) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowDown,
                            contentDescription = "Vorheriger Sender",
                            tint = Color.White
                        )
                    }
                }
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        imageVector = Icons.Filled.Menu,
                        contentDescription = "Wiedergabe-Menü",
                        tint = Color.White
                    )
                }
            }
        }

        // Senderliste als Overlay (nur Live, nur TV): Zappen per D-Pad ohne den Player zu
        // verlassen. Auf dem Handy entfällt das Overlay bewusst (Zap-Buttons / Zurück zur Liste).
        if (media.isLive && isTv) {
            PlayerChannelOverlay(
                visible = showChannelList.value,
                mainViewModel = mainViewModel,
                currentUrl = media.url,
                onDismiss = {
                    showChannelList.value = false
                    // Fokus zurück zur PlayerView, damit MENÜ/LINKS/Steuerleiste weiter reagieren.
                    playerViewRef?.requestFocus()
                }
            )
        }

        if (showMenu && !inPip) {
            PlayerMenuDialog(
                exoPlayer = exoPlayer,
                sleepMinutes = sleepMinutes,
                resizeMode = resizeMode,
                onCycleResize = onCycleResize,
                onGoLive = if (media.isLive && liveOffsetMs > 15_000) {
                    { exoPlayer.seekToDefaultPosition(); exoPlayer.play() }
                } else null,
                onZap = currentOnZap,
                onSwapLast = currentOnSwapLast,
                onCycleSleep = onCycleSleep,
                nextEpisode = nextEpisode,
                onPlayNext = {
                    // Position der laufenden Folge sichern, bevor das Medium wechselt.
                    saveVodPosition(exoPlayer, currentMedia, currentOnSaveResume)
                    onPlayNext()
                },
                onDismiss = {
                    showMenu = false
                    // Fokus zurück zur PlayerView, damit MENÜ/Steuerleiste weiter reagieren.
                    playerViewRef?.requestFocus()
                }
            )
        }
    }
}

/**
 * Handy-Gesten auf dem Bild: links senkrecht = Helligkeit, rechts senkrecht = Lautstärke,
 * waagerecht = Spulen (Filme/Serien). Antippen bleibt der PlayerView überlassen.
 */
private suspend fun PointerInputScope.playerGestures(
    context: Context,
    player: ExoPlayer,
    controlsVisible: () -> Boolean,
    hint: androidx.compose.runtime.MutableState<String?>
) {
    val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val window = (context as? Activity)?.window
    val edge = 48.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val start = down.position
        // Ränder gehören den Systemgesten, der untere Bereich ggf. der Zeitleiste.
        val bottom = if (controlsVisible()) size.height * 0.6f else size.height - edge
        if (start.y < edge || start.y > bottom || start.x < edge || start.x > size.width - edge) return@awaitEachGesture

        val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val startVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val startBrightness = window?.attributes?.screenBrightness?.takeIf { it >= 0f }
            ?: (Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        val startPosition = player.currentPosition
        val seekable = player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemLive && player.duration > 0
        var vertical: Boolean? = null
        var target: Long? = null
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id }
                if (event.changes.size > 1 || change == null || !change.pressed) break
                val dx = change.position.x - start.x
                val dy = change.position.y - start.y
                if (vertical == null) {
                    if (maxOf(abs(dx), abs(dy)) < viewConfiguration.touchSlop * 1.5f) continue
                    vertical = abs(dy) > abs(dx)
                    if (vertical == false && !seekable) break
                }
                change.consume()
                val up = -dy / size.height
                when {
                    vertical == false -> {
                        target = (startPosition + (dx / size.width * SWIPE_SEEK_RANGE_MS).toLong()).coerceIn(0L, player.duration)
                        hint.value = "${positionLabel(target)} / ${positionLabel(player.duration)}"
                    }
                    start.x < size.width / 2 -> {
                        val value = (startBrightness + up).coerceIn(0.02f, 1f)
                        window?.let { it.attributes = it.attributes.apply { screenBrightness = value } }
                        hint.value = "Helligkeit ${(value * 100).roundToInt()} %"
                    }
                    else -> {
                        val value = (startVolume + up * maxVolume).roundToInt().coerceIn(0, maxVolume)
                        // „Nicht stören“ kann das Ändern der Lautstärke verbieten.
                        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0) }
                        hint.value = "Lautstärke ${value * 100 / maxVolume.coerceAtLeast(1)} %"
                    }
                }
            }
            target?.let(player::seekTo)
        } finally {
            hint.value = null
        }
    }
}

/** Position eines Films/einer Episode melden (kurz vor dem Ende gilt der Titel als gesehen). */
private fun saveVodPosition(player: ExoPlayer, media: PlayingMedia, save: (String, Long, Long) -> Unit) {
    if (media.isLive) return
    save(media.key, player.currentPosition, player.duration.coerceAtLeast(0L))
}

/** Wiedergabe-Menü (MENÜ-Taste): Tonspur-Auswahl und Sleep-Timer, D-Pad-bedienbar. */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlayerMenuDialog(
    exoPlayer: ExoPlayer,
    sleepMinutes: Int?,
    resizeMode: String,
    onCycleResize: () -> Unit,
    onGoLive: (() -> Unit)?,
    onZap: ((Int) -> Unit)?,
    onSwapLast: (() -> Unit)?,
    onCycleSleep: () -> Unit,
    nextEpisode: SeriesEpisode?,
    onPlayNext: () -> Unit,
    onDismiss: () -> Unit
) {
    // Ton- und Untertitelspuren beim Öffnen einlesen.
    val audioGroups = remember { exoPlayer.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO } }
    val textGroups = remember { exoPlayer.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT } }
    // Senderwechsel gehört nur ins TV-Menü (D-Pad-Bedienung). Auf dem Handy erledigen die
    // Zap-Buttons direkt im Player das — die Einträge wären dort redundant.
    val isTv = LocalIsTv.current
    // Bei vielen Ton-/Untertitelspuren kann das Menü länger als der Bildschirm werden —
    // daher scrollbar und in der Höhe auf 90 % der Bildschirmhöhe begrenzt.
    val menuScroll = rememberScrollState()
    val maxMenuHeight = (LocalConfiguration.current.screenHeightDp * 0.9f).dp

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = maxMenuHeight)
                    .verticalScroll(menuScroll)
                    .padding(24.dp)
            ) {
                Text(
                    "Wiedergabe",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                // Timeshift: zurück zum aktuellen Live-Bild.
                if (onGoLive != null) {
                    MenuRow(label = "Zum Live-Bild", iconRes = R.drawable.ic_fast_forward, onClick = { onGoLive(); onDismiss() })
                }

                // Senderwechsel (nur Live, nur TV) — konfliktfrei per Menü statt DPAD.
                if (isTv && onZap != null) {
                    MenuRow(label = "▲ Nächster Sender", onClick = { onZap(+1); onDismiss() })
                    MenuRow(label = "▼ Vorheriger Sender", onClick = { onZap(-1); onDismiss() })
                }
                if (isTv && onSwapLast != null) {
                    MenuRow(label = "Zuletzt gesehener Sender", onClick = { onSwapLast(); onDismiss() })
                }

                if (nextEpisode != null) {
                    MenuRow(
                        label = "Nächste Folge: ${episodeCode(nextEpisode)}",
                        iconRes = R.drawable.ic_fast_forward,
                        onClick = { onPlayNext(); onDismiss() }
                    )
                }

                MenuRow(
                    label = "Sleep-Timer: " + (sleepMinutes?.let { "$it min" } ?: "Aus"),
                    onClick = onCycleSleep
                )
                MenuRow(label = "Bildformat: ${resizeLabelOf(resizeMode)}", onClick = onCycleResize)

                if (audioGroups.isNotEmpty()) {
                    Text(
                        "Tonspur",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
                    )
                    MenuRow(
                        label = "Automatisch",
                        onClick = {
                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                .buildUpon()
                                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                .build()
                            onDismiss()
                        }
                    )
                    audioGroups.forEachIndexed { index, group ->
                        val format = group.getTrackFormat(0)
                        // Sprache ausgeschrieben + Format/Kanäle (z. B. "Deutsch · Dolby Digital · 5.1").
                        val label = audioTrackLabel(
                            label = format.label,
                            language = format.language,
                            mimeType = format.sampleMimeType,
                            channelCount = format.channelCount,
                            index = index
                        )
                        MenuRow(
                            label = (if (group.isSelected) "✓ " else "") + label,
                            onClick = {
                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                    .buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
                                    .build()
                                onDismiss()
                            }
                        )
                    }
                }

                if (textGroups.isNotEmpty()) {
                    Text(
                        "Untertitel",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
                    )
                    MenuRow(
                        label = "Aus",
                        onClick = {
                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                .build()
                            onDismiss()
                        }
                    )
                    textGroups.forEachIndexed { index, group ->
                        val format = group.getTrackFormat(0)
                        val label = format.label
                            ?: format.language?.takeIf { it.isNotBlank() && it != "und" }?.let { lang ->
                                Locale.forLanguageTag(lang).getDisplayLanguage(Locale.GERMAN)
                                    .ifBlank { lang.uppercase() }
                                    .replaceFirstChar { it.titlecase(Locale.GERMAN) }
                            }
                            ?: "Untertitel ${index + 1}"
                        MenuRow(
                            label = (if (group.isSelected) "✓ " else "") + label,
                            onClick = {
                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
                                    .build()
                                onDismiss()
                            }
                        )
                    }
                }

                MenuRow(label = "Schließen", onClick = onDismiss)
            }
        }
    }
}

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MenuRow(label: String, iconRes: Int? = null, onClick: () -> Unit) {
    DialogRow(label = label, iconRes = iconRes, maxLines = 2, onClick = onClick)
}
