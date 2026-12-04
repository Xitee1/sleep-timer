package dev.xitee.sleeptimer.core.service.shizuku

import android.os.SystemClock
import dev.xitee.sleeptimer.core.data.repository.PlayerFadeRepository
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Smooth fade-out through Shizuku: a `VolumeShaper` on every player of the media
 * stream (see [PlayerShaper]) instead of stepping the system volume.
 *
 * The shapers outlive our process, so [PlayerFadeRepository] marks the fade as
 * active from before the first player is touched until [reset] removed it again;
 * [PlayerFadeRecovery] clears a fade left behind by a dead process.
 */
@Singleton
class ShizukuPlayerFader @Inject constructor(
    private val shizukuShell: ShizukuShell,
    private val playerFadeRepository: PlayerFadeRepository,
) {

    // Players that carry the current fade-out, for the fade-in after "+".
    private var fadedPlayerIds = IntArray(0)

    /** Binds the Shizuku user service ahead of time (see [ShizukuShell.prepare]). */
    suspend fun prepare() {
        shizukuShell.prepare()
    }

    /**
     * Fades out every player on the media stream over [durationMillis] and returns
     * when the fade has run its course. Players that start during the fade join it
     * at the current level. Returns false at once, without touching any player,
     * when Shizuku or the players are unreachable.
     */
    suspend fun fadeOut(durationMillis: Long): Boolean {
        playerFadeRepository.setPlayerFadeActive(true)
        // Also removes a leftover fade, so a new shaper never stacks on an old one.
        if (!shizukuShell.resetPlayers()) {
            playerFadeRepository.setPlayerFadeActive(false)
            return false
        }
        val start = SystemClock.elapsedRealtime()
        fadedPlayerIds = shizukuShell.fadeOutPlayers(durationMillis, 0L, IntArray(0))
            ?: run {
                reset()
                return false
            }
        while (true) {
            val remaining = durationMillis - (SystemClock.elapsedRealtime() - start)
            if (remaining <= 0L) break
            delay(minOf(NEW_PLAYER_POLL_MILLIS, remaining))
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= durationMillis) break
            shizukuShell.fadeOutPlayers(durationMillis, elapsed, fadedPlayerIds)
                ?.let { fadedPlayerIds = it }
        }
        return true
    }

    /** Ramps the faded players back to full volume over [durationMillis], then removes the fade. */
    suspend fun fadeIn(durationMillis: Long) {
        if (fadedPlayerIds.isNotEmpty()) {
            shizukuShell.fadeInPlayers(durationMillis, fadedPlayerIds)
            delay(durationMillis)
        }
        reset()
    }

    /** Removes the fade from every player at once. Keeps the marker when Shizuku is unreachable. */
    suspend fun reset() {
        fadedPlayerIds = IntArray(0)
        if (shizukuShell.resetPlayers()) playerFadeRepository.setPlayerFadeActive(false)
    }

    private companion object {
        // How often a fade-out looks for players that started after it began.
        const val NEW_PLAYER_POLL_MILLIS = 1_000L
    }
}
