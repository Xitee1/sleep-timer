package dev.xitee.sleeptimer.core.service.shake

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.math.sqrt

/**
 * Detects a deliberate back-and-forth shake from the accelerometer.
 *
 * Gravity is filtered out, so only the phone's own movement counts. A shake is a chain of
 * [MIN_PHASES] acceleration phases, at most [MAX_GAP_NANOS] apart, in which each phase
 * points roughly opposite to the one before: the next phase starts once the movement turns
 * against the peak of the current one, and the peaks of two neighbouring phases must lie
 * on one line. Measured on a device, the line is what tells a shake apart: turning over
 * in bed or picking the phone up reaches the same strength and also reverses direction,
 * but the direction jumps between axes. Neighbouring phases are compared, not the whole
 * chain with its first phase, because the phone turns in the wrist while being shaken
 * back and forth, so the line wanders slowly. The strength thresholds are low, so a tired
 * shake in bed is enough.
 *
 * Shaking on extends again: after a shake the chain keeps running, and every further
 * [MIN_PHASES] phases report the next shake, at the earliest [PAUSE_NANOS] after the last.
 *
 * While listening, a partial wake lock keeps the CPU awake: the accelerometer is a
 * non-wake-up sensor and delivers no events while the device suspends. The lock is
 * renewed from the sensor events with a short timeout, so it lapses on its own if events
 * stop arriving. Callbacks run on the main thread.
 */
class ShakeDetector @Inject constructor(
    @ApplicationContext context: Context,
) : SensorEventListener {

    private val sensorManager: SensorManager? = context.getSystemService(SensorManager::class.java)
    private val wakeLock: PowerManager.WakeLock? = context.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        ?.apply { setReferenceCounted(false) }
    private var wakeLockRenewedAtMillis = 0L

    private var onShake: (() -> Unit)? = null

    // Low-pass estimate of gravity; null until the first event after start().
    private var gravity: FloatArray? = null
    // Movement (gravity removed), lightly smoothed against the ringing of impacts.
    private val movement = FloatArray(3)
    private var lastEventNanos = 0L

    // Peak of the current phase, direction of the phase before it and the chain so far.
    private val phasePeak = FloatArray(3)
    private var phasePeakSquared = 0f
    private val previousDirection = FloatArray(3)
    private var hasPreviousDirection = false
    private var phases = 0
    private var lastPhaseStartNanos = 0L
    private var lastMovementNanos = 0L
    private var pauseUntilNanos = Long.MIN_VALUE

    /** Starts listening. No-op while already listening or without an accelerometer. */
    fun start(onShake: () -> Unit) {
        if (this.onShake != null) return
        val manager = sensorManager ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        this.onShake = onShake
        renewWakeLock()
        manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    /** Stops listening. No-op while not listening. */
    fun stop() {
        if (onShake == null) return
        sensorManager?.unregisterListener(this)
        onShake = null
        wakeLock?.takeIf { it.isHeld }?.release()
        gravity = null
        movement.fill(0f)
        phases = 0
        pauseUntilNanos = Long.MIN_VALUE
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (SystemClock.elapsedRealtime() - wakeLockRenewedAtMillis >= WAKE_LOCK_RENEW_MILLIS) {
            renewWakeLock()
        }

        val now = event.timestamp
        if (!updateMovement(now, event.values)) return
        val (mx, my, mz) = movement
        val magnitudeSquared = mx * mx + my * my + mz * mz
        if (magnitudeSquared < THRESHOLD_SQUARED) return

        val continuesChain = phases > 0 && now - lastMovementNanos <= MAX_GAP_NANOS
        lastMovementNanos = now
        if (!continuesChain) {
            startChain(now, magnitudeSquared)
            return
        }

        val dot = mx * phasePeak[0] + my * phasePeak[1] + mz * phasePeak[2]
        if (dot >= -REVERSAL_COS * sqrt(magnitudeSquared * phasePeakSquared)) {
            // The current phase continues: keep its peak.
            if (magnitudeSquared > phasePeakSquared) {
                movement.copyInto(phasePeak)
                phasePeakSquared = magnitudeSquared
            }
            return
        }
        // Flips faster than a hand can shake are the ringing of an impact: ignore them.
        if (now - lastPhaseStartNanos < MIN_PHASE_NANOS) return

        if (!finishedPhaseFitsChain()) {
            startChain(now, magnitudeSquared)
            return
        }
        phases++
        startPhase(now, magnitudeSquared)
        if (phases < MIN_PHASES || now < pauseUntilNanos) return
        // The phase that just started counts towards the next shake.
        phases = 1
        pauseUntilNanos = now + PAUSE_NANOS
        onShake?.invoke()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Updates [gravity] and [movement] from one accelerometer event. Returns false for the
     * first event after start(), which only seeds the gravity estimate.
     */
    private fun updateMovement(now: Long, values: FloatArray): Boolean {
        val g = gravity
        if (g == null) {
            gravity = values.copyOf(3)
            lastEventNanos = now
            return false
        }
        val dtSeconds = (now - lastEventNanos).coerceAtLeast(0L) / 1_000_000_000f
        lastEventNanos = now
        val gravityAlpha = GRAVITY_TIME_CONSTANT_SECONDS / (GRAVITY_TIME_CONSTANT_SECONDS + dtSeconds)
        val smoothAlpha = SMOOTH_TIME_CONSTANT_SECONDS / (SMOOTH_TIME_CONSTANT_SECONDS + dtSeconds)
        for (i in 0..2) {
            g[i] = gravityAlpha * g[i] + (1 - gravityAlpha) * values[i]
            movement[i] = smoothAlpha * movement[i] + (1 - smoothAlpha) * (values[i] - g[i])
        }
        return true
    }

    private fun startChain(now: Long, magnitudeSquared: Float) {
        phases = 1
        hasPreviousDirection = false
        startPhase(now, magnitudeSquared)
    }

    /** Starts a new phase at [now] with the current movement as its peak. */
    private fun startPhase(now: Long, magnitudeSquared: Float) {
        lastPhaseStartNanos = now
        movement.copyInto(phasePeak)
        phasePeakSquared = magnitudeSquared
    }

    /**
     * Whether the phase that just ended was strong enough and points against the phase
     * before it. Remembers its direction for the next check.
     */
    private fun finishedPhaseFitsChain(): Boolean {
        if (phasePeakSquared < PHASE_PEAK_SQUARED) return false
        val length = sqrt(phasePeakSquared)
        val cos = (phasePeak[0] * previousDirection[0] + phasePeak[1] * previousDirection[1] +
            phasePeak[2] * previousDirection[2]) / length
        if (hasPreviousDirection && -cos < AXIS_COS) return false
        for (i in 0..2) previousDirection[i] = phasePeak[i] / length
        hasPreviousDirection = true
        return true
    }

    private fun renewWakeLock() {
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
        wakeLockRenewedAtMillis = SystemClock.elapsedRealtime()
    }

    private companion object {
        // Movement (gravity removed) a sample must exceed to count, in m/s².
        const val THRESHOLD = 1.5f
        const val THRESHOLD_SQUARED = THRESHOLD * THRESHOLD

        // Peak a phase must reach to count, in m/s².
        const val PHASE_PEAK = 3f
        const val PHASE_PEAK_SQUARED = PHASE_PEAK * PHASE_PEAK

        // A new phase starts once the movement points at least this opposite to the
        // current peak: cos 0.5 = at most 60° off the exact opposite.
        const val REVERSAL_COS = 0.5f

        // Peaks of neighbouring phases must lie on one line: cos 0.75 = at most ~41° off
        // the exact opposite.
        const val AXIS_COS = 0.75f

        // Opposite acceleration phases a shake needs: two times back and forth.
        const val MIN_PHASES = 4

        // Longest pause between two phases of one chain.
        const val MAX_GAP_NANOS = 500_000_000L

        // Shortest phase. Faster direction changes are the ringing of an impact (phone
        // put down), not a hand shaking.
        const val MIN_PHASE_NANOS = 80_000_000L

        // Shortest time between two shakes while shaking on.
        const val PAUSE_NANOS = 500_000_000L

        // Time constant of the gravity low-pass. Shaking is far faster and passes
        // through; turning the phone over is slow enough to be followed.
        const val GRAVITY_TIME_CONSTANT_SECONDS = 0.3f

        // Time constant of the movement smoothing: keeps a hand's shake (a few Hz),
        // damps the ringing of an impact.
        const val SMOOTH_TIME_CONSTANT_SECONDS = 0.02f

        const val WAKE_LOCK_TAG = "SleepTimer:ShakeToExtend"
        const val WAKE_LOCK_TIMEOUT_MILLIS = 60_000L
        const val WAKE_LOCK_RENEW_MILLIS = 10_000L
    }
}
