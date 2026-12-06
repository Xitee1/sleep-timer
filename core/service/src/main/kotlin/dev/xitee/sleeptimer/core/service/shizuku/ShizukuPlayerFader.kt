package dev.xitee.sleeptimer.core.service.shizuku

import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Smooth fade-out through Shizuku: a `VolumeShaper` on every player of the media
 * stream (see [PlayerShaper]) instead of stepping the system volume.
 *
 * The shapers live in the other apps' players and outlive our process. If it dies
 * mid-fade, [ShellUserService.destroy] removes them.
 */
@Singleton
class ShizukuPlayerFader @Inject constructor(
    private val shizukuShell: ShizukuShell,
) {

    // Players that carry the current fade-out, for the fade-in after "+".
    private var fadedPlayerIds = IntArray(0)

    // Runs the calls into the shell process one at a time. A cancelled caller keeps
    // the lock until its binder call in flight has returned (withContext waits for
    // the blocking call), so a reset after "+" and Cancel never overtakes a fade-out
    // call that is still applying shapers.
    private val shellCalls = Mutex()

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
        // Also removes a leftover fade, so a new shaper never stacks on an old one.
        if (!shellCalls.withLock { shizukuShell.resetPlayers() }) return false
        val start = SystemClock.elapsedRealtime()
        fadedPlayerIds = shellCalls.withLock {
            shizukuShell.fadeOutPlayers(durationMillis, 0L, IntArray(0))
        } ?: run {
            reset()
            return false
        }
        while (true) {
            val remaining = durationMillis - (SystemClock.elapsedRealtime() - start)
            if (remaining <= 0L) break
            delay(minOf(NEW_PLAYER_POLL_MILLIS, remaining))
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= durationMillis) break
            shellCalls.withLock {
                shizukuShell.fadeOutPlayers(durationMillis, elapsed, fadedPlayerIds)
            }?.let { fadedPlayerIds = it }
        }
        return true
    }

    /** Ramps the faded players back to full volume over [durationMillis], then removes the fade. */
    suspend fun fadeIn(durationMillis: Long) {
        if (fadedPlayerIds.isNotEmpty()) {
            shellCalls.withLock { shizukuShell.fadeInPlayers(durationMillis, fadedPlayerIds) }
            delay(durationMillis)
        }
        reset()
    }

    /** Removes the fade from every player at once. */
    suspend fun reset() {
        fadedPlayerIds = IntArray(0)
        shellCalls.withLock { shizukuShell.resetPlayers() }
    }

    private companion object {
        // How often a fade-out looks for players that started after it began.
        const val NEW_PLAYER_POLL_MILLIS = 1_000L
    }
}
