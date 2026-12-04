package dev.xitee.sleeptimer.core.service.shizuku

import dev.xitee.sleeptimer.core.data.repository.PlayerFadeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Removes a Shizuku player fade that a dead process left behind: the shapers stay
 * in the other apps' players, which would otherwise play silently until they
 * create a new player. Started once per process from the Application.
 */
@Singleton
class PlayerFadeRecovery @Inject constructor(
    private val playerFadeRepository: PlayerFadeRepository,
    private val shizukuManager: ShizukuManager,
    private val shizukuShell: ShizukuShell,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch {
            if (!playerFadeRepository.isPlayerFadeActive()) return@launch
            // Shizuku not ready: keep the marker and try again on the next start.
            if (shizukuManager.awaitInitialState() != ShizukuManager.State.Ready) return@launch
            if (shizukuShell.resetPlayers()) playerFadeRepository.setPlayerFadeActive(false)
        }
    }
}
