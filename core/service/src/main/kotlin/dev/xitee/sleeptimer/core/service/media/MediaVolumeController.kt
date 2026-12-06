package dev.xitee.sleeptimer.core.service.media

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.xitee.sleeptimer.core.data.model.FadeOutMethod
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuManager
import dev.xitee.sleeptimer.core.service.shizuku.ShizukuPlayerFader
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fades media out before pausing it, through the chosen [FadeOutMethod]: stepping
 * the system media volume, or a smooth per-player fade via Shizuku. The Shizuku
 * method falls back to the volume steps while Shizuku is not ready.
 */
@Singleton
class MediaVolumeController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager,
    private val shizukuPlayerFader: ShizukuPlayerFader,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var originalVolume: Int = -1

    // True while the Shizuku player fade (instead of the stream volume) is applied.
    private var playerFadeActive = false

    /** Gets [method] ready, so the fade at timer expiry doesn't wait for Shizuku to bind. */
    suspend fun prepare(method: FadeOutMethod) {
        if (method == FadeOutMethod.Shizuku && shizukuManager.isReady()) shizukuPlayerFader.prepare()
    }

    suspend fun fadeOutAndPause(durationSeconds: Int, method: FadeOutMethod) {
        if (method == FadeOutMethod.Shizuku && durationSeconds > 0 && shizukuManager.isReady()) {
            playerFadeActive = true
            if (shizukuPlayerFader.fadeOut(durationSeconds * 1000L)) {
                pauseMedia()
                awaitPlaybackStopped()
                restoreVolume()
                return
            }
            playerFadeActive = false
        }
        fadeOutStreamAndPause(durationSeconds)
    }

    private suspend fun fadeOutStreamAndPause(durationSeconds: Int) {
        originalVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

        if (originalVolume <= 0 || durationSeconds <= 0) {
            pauseMedia()
            return
        }

        val steps = originalVolume
        val intervalMs = (durationSeconds * 1000L) / steps

        for (i in originalVolume - 1 downTo 0) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, i, 0)
            delay(intervalMs)
        }

        pauseMedia()
        awaitPlaybackStopped()
        restoreVolume()
    }

    /**
     * The pause key is handled asynchronously, and many players ramp down on pause
     * themselves — restoring the volume right after dispatching it plays that tail at
     * full volume. Wait until the music stream goes quiet (bounded, in case the player
     * ignores the key), then let the audio buffer drain.
     */
    private suspend fun awaitPlaybackStopped() {
        withTimeoutOrNull(PAUSE_TIMEOUT_MILLIS) {
            while (audioManager.isMusicActive) delay(PAUSE_POLL_MILLIS)
        }
        delay(PAUSE_SETTLE_MILLIS)
    }

    suspend fun fadeInToOriginal(durationSeconds: Int) {
        if (playerFadeActive) {
            shizukuPlayerFader.fadeIn(durationSeconds * 1000L)
            playerFadeActive = false
            return
        }
        val target = originalVolume
        if (target < 0) return
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current >= target || durationSeconds <= 0) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            originalVolume = -1
            return
        }
        val steps = target - current
        val intervalMs = (durationSeconds * 1000L) / steps
        for (i in current + 1..target) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, i, 0)
            delay(intervalMs)
        }
        originalVolume = -1
    }

    fun pauseMedia() {
        val downEvent = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
        val upEvent = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)
        audioManager.dispatchMediaKeyEvent(downEvent)
        audioManager.dispatchMediaKeyEvent(upEvent)
    }

    suspend fun restoreVolume() {
        if (playerFadeActive) {
            shizukuPlayerFader.reset()
            playerFadeActive = false
        }
        if (originalVolume >= 0) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0)
            originalVolume = -1
        }
    }

    private companion object {
        const val PAUSE_TIMEOUT_MILLIS = 3_000L
        const val PAUSE_POLL_MILLIS = 100L
        const val PAUSE_SETTLE_MILLIS = 500L
    }
}
