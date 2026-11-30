package com.ofand04.motionwatch.motion

/** Deterministic policy for motion-triggered capture and bounded MP4 segments. */
class MotionRecordingPolicy(
    private val tailMillis: Long = DEFAULT_TAIL_MILLIS,
    private val segmentLimitMillis: Long = DEFAULT_SEGMENT_LIMIT_MILLIS
) {
    enum class FinishReason { QUIET_TAIL_FINISHED, SEGMENT_LIMIT_REACHED }

    var motionActive: Boolean = false
        private set

    private var motionEndedAtMillis: Long? = null

    init {
        require(tailMillis >= 0L)
        require(segmentLimitMillis > 0L)
    }

    fun onMotionChanged(active: Boolean, nowMillis: Long) {
        if (active) {
            motionActive = true
            motionEndedAtMillis = null
        } else if (motionActive) {
            motionActive = false
            motionEndedAtMillis = nowMillis
        }
    }

    /** True only while movement is active or its post-motion recording tail remains. */
    fun shouldRecord(nowMillis: Long): Boolean {
        if (motionActive) return true
        val endedAt = motionEndedAtMillis ?: return false
        return nowMillis - endedAt < tailMillis
    }

    fun finishReason(segmentStartedAtMillis: Long, nowMillis: Long): FinishReason? {
        if (nowMillis - segmentStartedAtMillis >= segmentLimitMillis) {
            return FinishReason.SEGMENT_LIMIT_REACHED
        }
        if (!motionActive && motionEndedAtMillis != null &&
            nowMillis - motionEndedAtMillis!! >= tailMillis
        ) {
            return FinishReason.QUIET_TAIL_FINISHED
        }
        return null
    }

    fun resetAfterQuietTail() {
        if (!motionActive) motionEndedAtMillis = null
    }

    companion object {
        const val DEFAULT_TAIL_MILLIS = 5_000L
        const val DEFAULT_SEGMENT_LIMIT_MILLIS = 5 * 60 * 1_000L
    }
}
