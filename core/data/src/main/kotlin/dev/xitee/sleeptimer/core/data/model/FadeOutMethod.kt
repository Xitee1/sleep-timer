package dev.xitee.sleeptimer.core.data.model

/**
 * How media is faded out when the timer expires (see [UserSettings.fadeOutDurationSeconds]).
 *
 * - [VolumeSteps] — lowers the system media volume (`STREAM_MUSIC`) one step at a
 *   time. Works everywhere, but the steps are coarse and can be audible.
 * - [Shizuku] — applies a `VolumeShaper` ramp to every player on the media stream
 *   from inside the Shizuku shell process. Smooth and independent of the volume
 *   steps; falls back to [VolumeSteps] while Shizuku is not ready.
 */
enum class FadeOutMethod {
    VolumeSteps,
    Shizuku,
    ;

    companion object {
        val Default: FadeOutMethod = VolumeSteps

        fun fromStorage(value: String?): FadeOutMethod =
            entries.firstOrNull { it.name == value } ?: Default
    }
}
