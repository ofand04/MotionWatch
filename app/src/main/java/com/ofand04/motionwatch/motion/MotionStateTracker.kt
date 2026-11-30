package com.ofand04.motionwatch.motion

/** A small, deterministic motion state machine with start hysteresis and quiet-time release. */
class MotionStateTracker(
    private val startThreshold: Double = DEFAULT_START_THRESHOLD,
    private val releaseThreshold: Double = DEFAULT_RELEASE_THRESHOLD,
    private val requiredStartFrames: Int = DEFAULT_REQUIRED_START_FRAMES,
    private val releaseDelayMillis: Long = DEFAULT_RELEASE_DELAY_MILLIS
) {
    data class Transition(val active: Boolean, val score: Double)

    var isActive: Boolean = false
        private set

    private var startFrameCount = 0
    private var lastMotionAtMillis = 0L

    init {
        require(startThreshold in 0.0..1.0)
        require(releaseThreshold in 0.0..startThreshold)
        require(requiredStartFrames >= 1)
        require(releaseDelayMillis >= 0L)
    }

    /** Returns a value only when the stable motion state changes. */
    fun update(score: Double, nowMillis: Long): Transition? {
        val normalized = score.coerceIn(0.0, 1.0)
        if (!isActive) {
            if (normalized >= startThreshold) {
                startFrameCount++
            } else {
                startFrameCount = 0
            }
            if (startFrameCount >= requiredStartFrames) {
                isActive = true
                lastMotionAtMillis = nowMillis
                return Transition(active = true, score = normalized)
            }
            return null
        }

        if (normalized >= releaseThreshold) {
            lastMotionAtMillis = nowMillis
            return null
        }

        if (nowMillis - lastMotionAtMillis >= releaseDelayMillis) {
            isActive = false
            startFrameCount = 0
            return Transition(active = false, score = normalized)
        }
        return null
    }

    fun reset() {
        isActive = false
        startFrameCount = 0
        lastMotionAtMillis = 0L
    }

    companion object {
        const val DEFAULT_START_THRESHOLD = 0.035
        const val DEFAULT_RELEASE_THRESHOLD = 0.020
        const val DEFAULT_REQUIRED_START_FRAMES = 2
        const val DEFAULT_RELEASE_DELAY_MILLIS = 1_800L
    }
}
