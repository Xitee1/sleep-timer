package dev.xitee.sleeptimer.core.data.repository

/**
 * Remembers across process death whether a Shizuku player fade is applied. The
 * `VolumeShaper`s live in the other apps' players and outlive our process: if it
 * dies mid-fade, those players stay silent until the shapers are removed. This is
 * runtime state, not a user setting, so it is kept out of `UserSettings`.
 */
interface PlayerFadeRepository {
    suspend fun isPlayerFadeActive(): Boolean
    suspend fun setPlayerFadeActive(active: Boolean)
}
