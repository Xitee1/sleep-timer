package dev.xitee.sleeptimer.core.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.xitee.sleeptimer.core.data.model.MAX_TIMER_MINUTES
import dev.xitee.sleeptimer.core.data.model.ScreenLockMethod
import dev.xitee.sleeptimer.core.data.model.TimerPhase
import dev.xitee.sleeptimer.core.data.model.TimerState
import dev.xitee.sleeptimer.core.data.model.TrackEndMethod
import dev.xitee.sleeptimer.core.data.model.UserSettings
import dev.xitee.sleeptimer.core.data.repository.SettingsRepository
import dev.xitee.sleeptimer.core.data.repository.TimerRepositoryImpl
import dev.xitee.sleeptimer.core.data.util.remainingMillisToDisplayMinutes
import dev.xitee.sleeptimer.core.service.media.MediaVolumeController
import dev.xitee.sleeptimer.core.service.media.PlayingTrackReader
import dev.xitee.sleeptimer.core.service.notification.TimerNotificationManager
import dev.xitee.sleeptimer.core.service.screen.AccessibilityLockHelper
import dev.xitee.sleeptimer.core.service.screen.ScreenLockHelper
import dev.xitee.sleeptimer.core.service.shake.ShakeDetector
import dev.xitee.sleeptimer.core.service.shake.ShakeVibrator
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuBluetoothController
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuManager
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuMobileDataController
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuScreenOffHelper
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuWifiController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

@AndroidEntryPoint
class SleepTimerService : Service() {

    @Inject lateinit var timerRepository: TimerRepositoryImpl
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var notificationManager: TimerNotificationManager
    @Inject lateinit var mediaVolumeController: MediaVolumeController
    @Inject lateinit var playingTrackReader: PlayingTrackReader
    @Inject lateinit var screenLockHelper: ScreenLockHelper
    @Inject lateinit var accessibilityLockHelper: AccessibilityLockHelper
    @Inject lateinit var shizukuManager: ShizukuManager
    @Inject lateinit var shizukuScreenOffHelper: ShizukuScreenOffHelper
    @Inject lateinit var shizukuWifiController: ShizukuWifiController
    @Inject lateinit var shizukuMobileDataController: ShizukuMobileDataController
    @Inject lateinit var shizukuBluetoothController: ShizukuBluetoothController
    @Inject lateinit var timerWidgetRefresher: TimerWidgetRefresher
    @Inject lateinit var shakeDetector: ShakeDetector
    @Inject lateinit var shakeVibrator: ShakeVibrator

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var countdownJob: Job? = null

    // Deadline on the elapsedRealtime clock. delay() ticks are uptime-based and pause
    // while the CPU deep-sleeps, so the remaining time must be re-derived from a clock
    // that keeps counting through sleep — otherwise the countdown silently extends.
    private var deadlineElapsed: Long = 0L
    private var remainingMillis: Long = 0L
    private var totalDurationMillis: Long = 0L
    private var stepMinutes: Int = 0
    private var shakeToExtend: Boolean = false

    // Bumped by startTimer so an in-flight cancel teardown can tell whether a newer
    // timer took over while it was joining the old countdown job (see cancelTimer).
    private var timerGeneration: Int = 0

    // Last minutes value shown in the notification; notify() is skipped while the
    // displayed text would not change. Int.MIN_VALUE forces the next update through.
    private var lastNotifiedMinutes: Int = Int.MIN_VALUE

    private val powerManager by lazy { getSystemService(POWER_SERVICE) as PowerManager }

    companion object {
        const val ACTION_START = "dev.xitee.sleeptimer.action.START"
        const val ACTION_CANCEL = "dev.xitee.sleeptimer.action.CANCEL"
        const val ACTION_ADD_MINUTES = "dev.xitee.sleeptimer.action.ADD_MINUTES"
        const val ACTION_SUBTRACT_MINUTES = "dev.xitee.sleeptimer.action.SUBTRACT_MINUTES"
        const val ACTION_SET_MINUTES = "dev.xitee.sleeptimer.action.SET_MINUTES"
        const val EXTRA_DURATION_MILLIS = "dev.xitee.sleeptimer.extra.DURATION_MILLIS"
        const val EXTRA_MINUTES = "dev.xitee.sleeptimer.extra.MINUTES"
        private const val FADE_IN_SECONDS = 2
        private const val TRACK_POLL_MILLIS = 1_000L

        // Polls in a row without a playing song before the wait counts playback as
        // stopped. Covers the buffering/skipping states players report between songs.
        private const val TRACK_MISSING_MAX_POLLS = 3
        private const val MAX_TIMER_MILLIS = MAX_TIMER_MINUTES * 60_000L
        private const val TAG = "SleepTimerService"

        /**
         * The explicit intent every dispatch surface must use. Kept here so a class
         * or package move breaks callers at compile time in one place instead of as
         * several silent no-op intents.
         */
        fun intent(context: Context, actionName: String): Intent =
            Intent().apply {
                action = actionName
                setClassName(context, SleepTimerService::class.java.name)
            }

        /**
         * Starts the countdown as a foreground service. Returns false when the
         * platform denies the start: a background-restricted app (Settings → "Don't
         * allow background activity") is refused the tap exemption and
         * startForegroundService throws ForegroundServiceStartNotAllowedException
         * (an IllegalStateException) — callers get a logged no-op, not a crash.
         */
        fun start(context: Context, durationMillis: Long): Boolean =
            try {
                context.startForegroundService(
                    intent(context, ACTION_START)
                        .putExtra(EXTRA_DURATION_MILLIS, durationMillis),
                )
                true
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Foreground service start denied", e)
                false
            }

        /** Cancels a running countdown; a stale call is absorbed by the stale-intent guard. */
        fun cancel(context: Context) {
            context.startService(intent(context, ACTION_CANCEL))
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Prime synchronously so the first notification uses the saved step and the
        // first timer listens for shakes, not defaults from before the settings flow
        // has emitted.
        val initialSettings = runBlocking { settingsRepository.settings.first() }
        stepMinutes = initialSettings.stepMinutes
        shakeToExtend = initialSettings.shakeToExtend
        serviceScope.launch {
            settingsRepository.settings
                .map { it.stepMinutes }
                .collect { newStep ->
                    val changed = newStep != stepMinutes
                    stepMinutes = newStep
                    // Keep the +/− action labels current if the step is edited mid-timer.
                    if (changed && countdownJob?.isActive == true && lastNotifiedMinutes >= 0) {
                        notificationManager.updateNotification(lastNotifiedMinutes, stepMinutes)
                    }
                }
        }
        serviceScope.launch {
            settingsRepository.settings
                .map { it.shakeToExtend }
                .distinctUntilChanged()
                .collect { enabled ->
                    shakeToExtend = enabled
                    // Applies a toggle in the settings to an already running timer.
                    updateShakeListening()
                }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // If the service was restarted by the OS (or by a stale PendingIntent from a
        // notification that survived process death) for any action other than START,
        // there is no countdown to modify. Skip straight to stopSelf — otherwise we
        // would never call startForeground within the 5-second window and crash with
        // ForegroundServiceDidNotStartInTimeException.
        if (action != ACTION_START && countdownJob?.isActive != true) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_START -> {
                val durationMillis = intent.getLongExtra(EXTRA_DURATION_MILLIS, 0L)
                if (durationMillis > 0) {
                    startTimer(durationMillis.coerceAtMost(MAX_TIMER_MILLIS))
                } else if (countdownJob?.isActive != true) {
                    // Invalid start with nothing running — same 5-second-window
                    // consideration as the stale-intent guard above.
                    stopSelf(startId)
                }
            }
            ACTION_ADD_MINUTES -> {
                addStep()
            }
            ACTION_SUBTRACT_MINUTES -> {
                subtractStep()
            }
            ACTION_SET_MINUTES -> {
                val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
                if (minutes > 0) setRemainingMinutes(minutes)
            }
            ACTION_CANCEL -> {
                cancelTimer()
            }
        }
        return START_NOT_STICKY
    }

    private fun startTimer(durationMillis: Long) {
        timerGeneration++
        val previousJob = countdownJob

        totalDurationMillis = durationMillis
        setRemaining(durationMillis)

        // Create notification channel and start foreground
        notificationManager.createNotificationChannel()
        lastNotifiedMinutes = remainingMillisToDisplayMinutes(remainingMillis)
        val notification = notificationManager.buildNotification(
            remainingMinutes = lastNotifiedMinutes,
            stepMinutes = stepMinutes,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                TimerNotificationManager.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(TimerNotificationManager.NOTIFICATION_ID, notification)
        }

        // Update repository
        updateTimerState(TimerPhase.RUNNING)

        // Start countdown. onTimerExpired runs inside this job so that cancelling
        // the job also cancels the fade-out — lets + and Cancel interrupt the fade.
        countdownJob = serviceScope.launch {
            // If the previous countdown was mid-fade, stop it and undo its volume
            // ramp before this timer takes over — otherwise media would stay quiet
            // and the faded level would be captured as the new "original" volume.
            previousJob?.cancelAndJoin()
            mediaVolumeController.restoreVolume()
            runCountdownAndExpire()
        }
        updateShakeListening()

        // Bind Shizuku's user service now instead of at expiry: the first bind spawns
        // a process, and during the expiry lookup the timer sits at zero, where "+"
        // can't extend it. The Shizuku fade-out would likewise start late.
        serviceScope.launch {
            val settings = settingsRepository.settings.first()
            if (settings.stopMediaPlayback && settings.trackEndMaxWaitMinutes > 0) {
                playingTrackReader.prepare(settings.trackEndMethod)
            }
            if (settings.stopMediaPlayback) {
                mediaVolumeController.prepare(settings.fadeOutMethod)
            }
        }
    }

    /** Anchors [remainingMillis] to a fresh elapsedRealtime deadline. */
    private fun setRemaining(millis: Long) {
        remainingMillis = millis.coerceAtLeast(0L)
        deadlineElapsed = SystemClock.elapsedRealtime() + remainingMillis
    }

    private suspend fun runCountdownAndExpire() {
        while (true) {
            remainingMillis = (deadlineElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            updateTimerState(TimerPhase.RUNNING)
            notifyRemainingIfChanged()
            if (remainingMillis <= 0L) break
            delay(minOf(1_000L, remainingMillis))
        }
        onTimerExpired()
    }

    private fun notifyRemainingIfChanged() {
        val minutes = remainingMillisToDisplayMinutes(remainingMillis)
        if (minutes == lastNotifiedMinutes) return
        lastNotifiedMinutes = minutes
        notificationManager.updateNotification(minutes, stepMinutes)
    }

    /** Adds one step to the timer. Returns false when the timer could not be extended. */
    private fun addStep(): Boolean {
        when (timerRepository.timerState.value.phase) {
            TimerPhase.RUNNING -> {
                if (countdownJob?.isActive != true) return false
                // Already at 0 and the job is mid-teardown in onTimerExpired (no fade,
                // phase still RUNNING): adding here would set a deadline no loop reads,
                // and the teardown then resets to IDLE — the tap would be silently lost.
                if (remainingMillis <= 0L) return false
                val stepMillis = stepMinutes * 60_000L
                setRemaining((remainingMillis + stepMillis).coerceAtMost(MAX_TIMER_MILLIS))
                totalDurationMillis = (totalDurationMillis + stepMillis).coerceAtMost(MAX_TIMER_MILLIS)
                updateTimerState(TimerPhase.RUNNING)
                notifyRemainingIfChanged()
                return true
            }
            TimerPhase.WAITING_FOR_TRACK_END, TimerPhase.FADING_OUT -> {
                // Replace countdownJob with the fade-in + restart so Cancel during
                // the 2 s fade-in window cancels this whole sequence, not just the
                // already-finished fade-out. While waiting for the song to end no
                // fade has started yet, so the fade-in is a no-op. The countdown and
                // fade-in run in parallel — the clock ticks from the moment the user
                // presses +, not after the fade-in completes.
                val oldJob = countdownJob ?: return false
                val stepMillis = (stepMinutes * 60_000L).coerceAtMost(MAX_TIMER_MILLIS)
                countdownJob = serviceScope.launch {
                    oldJob.cancelAndJoin()
                    totalDurationMillis = stepMillis
                    setRemaining(stepMillis)
                    updateTimerState(TimerPhase.RUNNING)
                    notifyRemainingIfChanged()
                    launch { mediaVolumeController.fadeInToOriginal(FADE_IN_SECONDS) }
                    runCountdownAndExpire()
                }
                return true
            }
            else -> return false
        }
    }

    /**
     * Listens for shakes while a timer is active and shake-to-extend is on. Called
     * wherever either condition changes; safe to call repeatedly.
     */
    private fun updateShakeListening() {
        if (shakeToExtend && countdownJob?.isActive == true) {
            shakeDetector.start(::onShake)
        } else {
            shakeDetector.stop()
        }
    }

    /** A shake acts like "+" in every active phase, confirmed by vibration. */
    private fun onShake() {
        if (addStep()) shakeVibrator.vibrateExtended()
    }

    private fun setRemainingMinutes(minutes: Int) {
        if (timerRepository.timerState.value.phase != TimerPhase.RUNNING) return
        if (countdownJob?.isActive != true) return
        // Ignore a dial-commit that lands in the post-expiry teardown window (see addStep).
        if (remainingMillis <= 0L) return
        setRemaining(minutes.coerceIn(1, MAX_TIMER_MINUTES) * 60_000L)
        totalDurationMillis = maxOf(totalDurationMillis, remainingMillis)
        updateTimerState(TimerPhase.RUNNING)
        notifyRemainingIfChanged()
    }

    private fun subtractStep() {
        if (timerRepository.timerState.value.phase != TimerPhase.RUNNING) return
        if (countdownJob?.isActive != true) return
        val stepMillis = stepMinutes * 60_000L
        if (remainingMillis <= stepMillis) return
        setRemaining(remainingMillis - stepMillis)
        totalDurationMillis = (totalDurationMillis - stepMillis).coerceAtLeast(remainingMillis)
        updateTimerState(TimerPhase.RUNNING)
        notifyRemainingIfChanged()
    }

    private fun cancelTimer() {
        val job = countdownJob
        countdownJob = null
        updateShakeListening()
        val generation = timerGeneration
        serviceScope.launch {
            // NonCancellable: a second ACTION_CANCEL landing mid-teardown trips the
            // stale-intent guard's stopSelf → onDestroy → serviceScope.cancel(),
            // which would otherwise kill this coroutine before the volume restore
            // and the IDLE write — stranding a phantom "running" phase that the
            // tile, widget, and app would keep rendering until process death.
            withContext(NonCancellable) {
                // Join the fade-out before restoring volume, otherwise the still-running
                // fade coroutine would overwrite the restored volume at its next step.
                job?.cancelAndJoin()
                mediaVolumeController.restoreVolume()
                // A newer timer may have started while the join was in flight — its
                // foreground session must survive this teardown.
                if (timerGeneration != generation) return@withContext
                updateTimerState(TimerPhase.IDLE)
                // Push the idle draw to the widgets before we let the process go: the
                // in-process observer's render could be lost if we're reclaimed right after.
                timerWidgetRefresher.refresh()
                notificationManager.cancelNotification()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun onTimerExpired() {
        val settings: UserSettings = settingsRepository.settings.first()

        if (settings.stopMediaPlayback) {
            when (awaitTrackEnd(settings)) {
                TrackEnd.FADE_OUT -> {
                    updateTimerState(TimerPhase.FADING_OUT)
                    lastNotifiedMinutes = Int.MIN_VALUE
                    notificationManager.updateNotification(0, stepMinutes, TimerPhase.FADING_OUT)
                    mediaVolumeController.fadeOutAndPause(
                        settings.fadeOutDurationSeconds,
                        settings.fadeOutMethod,
                    )
                }
                TrackEnd.STOP_NOW -> mediaVolumeController.pauseMedia()
            }
        }

        if (settings.turnOffWifi && shizukuManager.isReady()) {
            shizukuWifiController.disableWifi()
        }

        if (settings.turnOffBluetooth && shizukuManager.isReady()) {
            shizukuBluetoothController.disableBluetooth()
        }

        if (settings.turnOffMobileData && shizukuManager.isReady()) {
            shizukuMobileDataController.disableMobileData()
        }

        if (settings.screenOff) {
            when (settings.screenLockMethod) {
                ScreenLockMethod.Shizuku -> {
                    if (shizukuManager.isReady()) {
                        // KEYCODE_POWER is a toggle: only send it while the screen is
                        // on, otherwise "turn off the screen" would wake a sleeping
                        // device. If the screen is already off there is nothing to do —
                        // falling back to the hard lock here would defeat the user's
                        // choice to keep biometric unlock working.
                        if (powerManager.isInteractive && !shizukuScreenOffHelper.turnOffScreen()) {
                            screenLockHelper.lockScreen()
                        }
                    } else {
                        // Shizuku chosen but unavailable — fall back to the hard lock.
                        screenLockHelper.lockScreen()
                    }
                }
                ScreenLockMethod.Accessibility -> {
                    // GLOBAL_ACTION_LOCK_SCREEN locks like the power button and is
                    // idempotent on an already-locked device — no isInteractive gate
                    // needed. Fall back to the hard lock if the accessibility service
                    // was disabled (or the device runs API < 28).
                    if (!accessibilityLockHelper.lockScreen()) {
                        screenLockHelper.lockScreen()
                    }
                }
                ScreenLockMethod.DeviceAdmin -> {
                    // Hard-lock: forces credential on next unlock.
                    screenLockHelper.lockScreen()
                }
            }
        }

        // "+" during the fade replaces countdownJob with a successor that restarts
        // the countdown; if that happened, this coroutine must not tear down the
        // foreground session the successor is still using.
        if (countdownJob !== coroutineContext[Job]) return
        countdownJob = null
        updateShakeListening()

        // Reset state before stopping foreground to avoid race with onDestroy
        timerRepository.updateState(TimerState())
        // Push the idle draw to the widgets before we let the process go: the
        // in-process observer's render could be lost if we're reclaimed right after.
        timerWidgetRefresher.refresh()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** How playback ends once [awaitTrackEnd] returns. */
    private enum class TrackEnd { FADE_OUT, STOP_NOW }

    /**
     * Lets the playing song finish: returns when the fade-out should start so that it
     * ends together with the song. Returns at once when the feature is off, the song
     * length is unknown (e.g. a livestream, or the method's access is missing), or the
     * rest of the song exceeds [UserSettings.trackEndMaxWaitMinutes]. Also returns
     * early when playback stops, and with [TrackEnd.STOP_NOW] when another song starts.
     */
    private suspend fun awaitTrackEnd(settings: UserSettings): TrackEnd {
        val method = settings.trackEndMethod
        if (method == TrackEndMethod.None || settings.trackEndMaxWaitMinutes <= 0) {
            return TrackEnd.FADE_OUT
        }
        val fadeMillis = settings.fadeOutDurationSeconds * 1_000L
        val maxWaitMillis = settings.trackEndMaxWaitMinutes * 60_000L
        var track = playingTrackReader.playingTrack(method) ?: return TrackEnd.FADE_OUT
        if (track.remainingMillis > maxWaitMillis || track.remainingMillis <= fadeMillis) {
            return TrackEnd.FADE_OUT
        }

        updateTimerState(TimerPhase.WAITING_FOR_TRACK_END)
        lastNotifiedMinutes = Int.MIN_VALUE
        notificationManager.updateNotification(0, stepMinutes, TimerPhase.WAITING_FOR_TRACK_END)

        // Hard cap on the elapsedRealtime clock, so seeking back within the song can't
        // stretch the wait beyond the configured maximum.
        val waitDeadline = SystemClock.elapsedRealtime() + maxWaitMillis
        var missingPolls = 0
        while (true) {
            val untilFade = track.remainingMillis - fadeMillis
            if (untilFade <= TRACK_POLL_MILLIS) {
                // Final stretch: sleep exactly until the fade must start. Another poll
                // could land after the song ended and mistake the next one for a skip,
                // which would stop playback without the fade.
                delay(untilFade)
                return TrackEnd.FADE_OUT
            }
            delay(TRACK_POLL_MILLIS)
            if (SystemClock.elapsedRealtime() >= waitDeadline) return TrackEnd.FADE_OUT
            val current = playingTrackReader.playingTrack(method)
            if (current == null) {
                // Nothing playing: paused/stopped — or a skip in progress, where the
                // player briefly reports skipping/buffering. Give the next song a moment
                // to show up before treating playback as stopped.
                if (++missingPolls >= TRACK_MISSING_MAX_POLLS) return TrackEnd.FADE_OUT
                continue
            }
            missingPolls = 0
            // Another song started (skipped to it) — fading out at the start of a new
            // song makes no sense, so stop right away. Seeking within the song only
            // moves the remaining time and keeps waiting.
            if (current.key != track.key) return TrackEnd.STOP_NOW
            track = current
        }
    }

    private fun updateTimerState(phase: TimerPhase) {
        timerRepository.updateState(
            TimerState(
                phase = phase,
                totalDurationMillis = totalDurationMillis,
                remainingMillis = remainingMillis,
            ),
        )
    }

    override fun onDestroy() {
        shakeDetector.stop()
        serviceScope.cancel()
        super.onDestroy()
    }
}
