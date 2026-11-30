package com.ofand04.motionwatch.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionStateTrackerTest {
    @Test
    fun requiresConsecutiveFramesBeforeStarting() {
        val tracker = MotionStateTracker()
        assertNull(tracker.update(0.08, 100L))
        val transition = tracker.update(0.07, 225L)
        assertEquals(true, transition?.active)
        assertTrue(tracker.isActive)
    }

    @Test
    fun remainsActiveAboveReleaseThreshold() {
        val tracker = MotionStateTracker()
        tracker.update(0.08, 100L)
        tracker.update(0.07, 225L)
        assertNull(tracker.update(0.025, 1_000L))
        assertTrue(tracker.isActive)
    }

    @Test
    fun endsOnlyAfterQuietDelay() {
        val tracker = MotionStateTracker()
        tracker.update(0.08, 100L)
        tracker.update(0.07, 225L)
        assertNull(tracker.update(0.0, 2_024L))
        val transition = tracker.update(0.0, 2_025L)
        assertEquals(false, transition?.active)
        assertFalse(tracker.isActive)
    }

    @Test
    fun aNewMovementFrameResetsQuietTimer() {
        val tracker = MotionStateTracker()
        tracker.update(0.08, 100L)
        tracker.update(0.07, 225L)
        assertNull(tracker.update(0.0, 1_000L))
        assertNull(tracker.update(0.09, 1_500L))
        assertNull(tracker.update(0.0, 3_299L))
        assertEquals(false, tracker.update(0.0, 3_300L)?.active)
    }
}
