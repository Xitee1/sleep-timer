package dev.xitee.sleeptimer.core.data.repository

import dev.xitee.sleeptimer.core.data.model.AutoRotateMode
import dev.xitee.sleeptimer.core.data.model.FadeOutMethod
import dev.xitee.sleeptimer.core.data.model.ScreenLockMethod
import dev.xitee.sleeptimer.core.data.model.ThemeId
import dev.xitee.sleeptimer.core.data.model.TrackEndMethod
import dev.xitee.sleeptimer.core.data.model.UserSettings
import kotlinx.coroutines.flow.Flow

interface SettingsRepository {
    val settings: Flow<UserSettings>
    suspend fun updateStopMediaPlayback(enabled: Boolean)
    suspend fun updateFadeOutDuration(seconds: Int)
    suspend fun updateFadeOutMethod(method: FadeOutMethod)
    suspend fun updateTrackEndMethod(method: TrackEndMethod)
    suspend fun updateTrackEndMaxWaitMinutes(minutes: Int)
    suspend fun updateScreenOff(enabled: Boolean)
    suspend fun updateScreenLockMethod(method: ScreenLockMethod)
    suspend fun updateTurnOffWifi(enabled: Boolean)
    suspend fun updateTurnOffMobileData(enabled: Boolean)
    suspend fun updateTurnOffBluetooth(enabled: Boolean)
    suspend fun updateHapticFeedback(enabled: Boolean)
    suspend fun updateTheme(theme: ThemeId)
    suspend fun updateStarsEnabled(enabled: Boolean)
    suspend fun updateAutoRotateMode(mode: AutoRotateMode)
    suspend fun updateStepMinutes(minutes: Int)
    suspend fun updateShakeToExtend(enabled: Boolean)
    suspend fun updatePresetMinutes(minutes: Int)
    suspend fun updateLaunchAnimationEnabled(enabled: Boolean)
}
