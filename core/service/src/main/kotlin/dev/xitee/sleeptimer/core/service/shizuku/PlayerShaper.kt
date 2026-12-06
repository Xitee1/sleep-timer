package dev.xitee.sleeptimer.core.service.shizuku

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.VolumeShaper
import android.os.IBinder
import android.util.Log
import java.lang.reflect.Method
import kotlin.math.pow

/**
 * Fades other apps' players with `VolumeShaper`s — the mechanism the system's own
 * `FadeOutManager` uses. Runs only inside [ShellUserService]'s shell-uid process:
 * AudioService hands the shell uid the full playback configurations, each with a
 * `PlayerProxy`, while normal apps only get anonymized copies without one. The
 * proxy and the builder methods used here are hidden APIs, which are not enforced
 * in this process.
 *
 * Only players on the media stream (`STREAM_MUSIC`) are faded, the same players
 * the volume-steps method turns down. Alarms, calls, ringtones and accessibility
 * output stay untouched. The shapers run on the clock, not on the played media,
 * so a paused player is at the right level when it resumes.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object PlayerShaper {

    // Distinct from the ids the system uses for its own ducking and fading.
    private const val FADE_OUT_ID = 0x5EE9
    private const val FADE_IN_ID = FADE_OUT_ID + 1

    // VolumeShaper.Configuration.OPTION_FLAG_CLOCK_TIME (hidden).
    private const val OPTION_FLAG_CLOCK_TIME = 2

    // The fade is linear in dB down to FADE_FLOOR_DB, then drops to silence.
    // VolumeShaper allows at most 16 curve points.
    private const val CURVE_SEGMENTS = 14
    private const val FADE_FLOOR_DB = -60.0

    private const val TAG = "PlayerShaper"

    private val setId by lazy { configBuilderMethod("setId", Int::class.java) }
    private val setOptionFlags by lazy { configBuilderMethod("setOptionFlags", Int::class.java) }
    private val operationBuilderClass by lazy {
        Class.forName("android.media.VolumeShaper\$Operation\$Builder")
    }

    /**
     * True from the first fade-out until [reset] removed it again. Read by
     * [ShellUserService.destroy], so a fade that our dying app can no longer remove
     * doesn't stay in the other apps' players.
     */
    @Volatile
    var fadeApplied = false
        private set

    fun fadeOut(durationMillis: Long, elapsedMillis: Long, skipPlayerIds: IntArray): IntArray? {
        val players = mediaPlayers() ?: return null
        fadeApplied = true
        val config = fadeOutConfig(durationMillis)
        val xOffset = (elapsedMillis.toFloat() / durationMillis).coerceIn(0f, 1f)
        val operation = operation { setXOffset(xOffset) }
        val faded = skipPlayerIds.toMutableSet()
        for ((id, player) in players) {
            if (id in faded) continue
            if (apply(player, config, operation)) faded += id
        }
        return faded.toIntArray()
    }

    fun fadeIn(durationMillis: Long, playerIds: IntArray) {
        val players = mediaPlayers() ?: return
        // Joining the fade-out it replaces makes the ramp start at the current level.
        val config = shaperConfig(FADE_IN_ID, floatArrayOf(0f, 1f), floatArrayOf(0f, 1f), durationMillis)
        val operation = operation { replace(FADE_OUT_ID, true) }
        for (id in playerIds) {
            players[id]?.let { apply(it, config, operation) }
        }
    }

    fun reset(): Boolean {
        // All players, not only the media stream: a player whose attributes changed
        // since the fade must not keep a shaper. Terminating a missing id is a no-op.
        val players = activePlaybackConfigurations() ?: return false
        val terminate = operation { terminate() }
        for (id in intArrayOf(FADE_OUT_ID, FADE_IN_ID)) {
            val config = shaperConfig(id, floatArrayOf(0f, 1f), floatArrayOf(1f, 1f), 1L)
            for (player in players) apply(player, config, terminate)
        }
        fadeApplied = false
        return true
    }

    private fun fadeOutConfig(durationMillis: Long): VolumeShaper.Configuration {
        val times = FloatArray(CURVE_SEGMENTS + 1) { it.toFloat() / CURVE_SEGMENTS }
        val volumes = FloatArray(CURVE_SEGMENTS + 1) { i ->
            if (i == CURVE_SEGMENTS) 0f else 10.0.pow(FADE_FLOOR_DB * times[i] / 20.0).toFloat()
        }
        return shaperConfig(FADE_OUT_ID, times, volumes, durationMillis)
    }

    private fun shaperConfig(
        id: Int,
        times: FloatArray,
        volumes: FloatArray,
        durationMillis: Long,
    ): VolumeShaper.Configuration {
        val builder = VolumeShaper.Configuration.Builder()
            .setCurve(times, volumes)
            .setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR)
            .setDuration(durationMillis.coerceAtLeast(1L))
        setId.invoke(builder, id)
        setOptionFlags.invoke(builder, OPTION_FLAG_CLOCK_TIME)
        return builder.build()
    }

    /** Builds a `VolumeShaper.Operation` through its hidden builder. */
    private fun operation(configure: OperationBuilder.() -> Unit): VolumeShaper.Operation {
        val builder = OperationBuilder(operationBuilderClass.getConstructor().newInstance())
        builder.configure()
        return builder.build()
    }

    private class OperationBuilder(private val builder: Any) {
        private val type = builder.javaClass

        fun setXOffset(xOffset: Float) {
            type.getMethod("setXOffset", Float::class.java).invoke(builder, xOffset)
        }

        fun replace(id: Int, join: Boolean) {
            type.getMethod("replace", Int::class.java, Boolean::class.java).invoke(builder, id, join)
        }

        fun terminate() {
            type.getMethod("terminate").invoke(builder)
        }

        fun build(): VolumeShaper.Operation =
            type.getMethod("build").invoke(builder) as VolumeShaper.Operation
    }

    /** Applies the shaper; false when the player is gone or refused it. */
    private fun apply(
        player: Any,
        config: VolumeShaper.Configuration,
        operation: VolumeShaper.Operation,
    ): Boolean = try {
        val proxy = player.javaClass.getMethod("getPlayerProxy").invoke(player)
        if (proxy == null) {
            false
        } else {
            proxy.javaClass.getMethod(
                "applyVolumeShaper",
                VolumeShaper.Configuration::class.java,
                VolumeShaper.Operation::class.java,
            ).invoke(proxy, config, operation)
            true
        }
    } catch (t: Throwable) {
        // Typically a player released between listing and applying.
        Log.w(TAG, "applying a volume shaper failed", t)
        false
    }

    /** Players on the media stream, by player interface id. */
    private fun mediaPlayers(): Map<Int, Any>? =
        activePlaybackConfigurations()
            ?.filter { config ->
                val attributes = config.javaClass.getMethod("getAudioAttributes")
                    .invoke(config) as AudioAttributes
                attributes.volumeControlStream == AudioManager.STREAM_MUSIC
            }
            ?.associateBy { config ->
                config.javaClass.getMethod("getPlayerInterfaceId").invoke(config) as Int
            }

    /** The full (not anonymized) `AudioPlaybackConfiguration`s, or null on failure. */
    private fun activePlaybackConfigurations(): List<Any>? = try {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "audio") as IBinder
        val service = Class.forName("android.media.IAudioService\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
        @Suppress("UNCHECKED_CAST")
        (service.javaClass.getMethod("getActivePlaybackConfigurations").invoke(service) as List<Any>)
    } catch (t: Throwable) {
        Log.e(TAG, "reading the playback configurations failed", t)
        null
    }

    private fun configBuilderMethod(name: String, vararg types: Class<*>): Method =
        VolumeShaper.Configuration.Builder::class.java.getMethod(name, *types)
}
