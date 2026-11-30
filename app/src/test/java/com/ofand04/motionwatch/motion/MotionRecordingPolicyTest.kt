package com.ofand04.motionwatch.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionRecordingPolicyTest {
    @Test
    fun doesNotRecordBeforeMotionIsConfirmed() {
        val policy = MotionRecordingPolicy()
        assertFalse(policy.shouldRecord(0L))
        policy.onMotionChanged(active = true, nowMillis = 100L)
        assertTrue(policy.shouldRecord(100L))
    }

    @Test
    fun recordsForTailAfterMotionEnds() {
        val policy = MotionRecordingPolicy(tailMillis = 5_000L, segmentLimitMillis = 300_000L)
        policy.onMotionChanged(active = true, nowMillis = 100L)
        policy.onMotionChanged(active = false, nowMillis = 1_000L)
        assertTrue(policy.shouldRecord(5_999L))
        assertFalse(policy.shouldRecord(6_000L))
        assertEquals(
            MotionRecordingPolicy.FinishReason.QUIET_TAIL_FINISHED,
            policy.finishReason(segmentStartedAtMillis = 100L, nowMillis = 6_000L)
        )
    }

    @Test
    fun segmentLimitRollsOverEvenWhileMotionContinues() {
        val policy = MotionRecordingPolicy(tailMillis = 5_000L, segmentLimitMillis = 300_000L)
        policy.onMotionChanged(active = true, nowMillis = 100L)
        assertNull(policy.finishReason(segmentStartedAtMillis = 100L, nowMillis = 299_999L))
        assertEquals(
            MotionRecordingPolicy.FinishReason.SEGMENT_LIMIT_REACHED,
            policy.finishReason(segmentStartedAtMillis = 100L, nowMillis = 300_100L)
        )
        assertTrue(policy.shouldRecord(300_100L))
    }

    @Test
    fun renewedMovementCancelsPendingQuietTail() {
        val policy = MotionRecordingPolicy(tailMillis = 5_000L)
        policy.onMotionChanged(active = true, nowMillis = 100L)
        policy.onMotionChanged(active = false, nowMillis = 1_000L)
        policy.onMotionChanged(active = true, nowMillis = 4_000L)
        assertTrue(policy.shouldRecord(20_000L))
        assertNull(policy.finishReason(segmentStartedAtMillis = 100L, nowMillis = 20_000L))
    }
}
