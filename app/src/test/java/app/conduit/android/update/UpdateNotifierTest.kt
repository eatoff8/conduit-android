package app.conduit.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateNotifierTest {

    @Test
    fun computePercentHandlesKnownIndeterminateAndBoundaryValues() {
        assertEquals(-1, UpdateDownloadProgressTracker.computePercent(0L, 0L))
        assertEquals(-1, UpdateDownloadProgressTracker.computePercent(512L, -1L))
        assertEquals(0, UpdateDownloadProgressTracker.computePercent(0L, 1_000L))
        assertEquals(0, UpdateDownloadProgressTracker.computePercent(-50L, 1_000L))
        assertEquals(50, UpdateDownloadProgressTracker.computePercent(500L, 1_000L))
        assertEquals(100, UpdateDownloadProgressTracker.computePercent(1_000L, 1_000L))
        assertEquals(100, UpdateDownloadProgressTracker.computePercent(1_500L, 1_000L))
    }

    @Test
    fun trackerThrottlesDuplicatePercentUpdatesAndResetsCleanly() {
        val tracker = UpdateDownloadProgressTracker()

        assertEquals(0, tracker.nextNotificationPercent("v0.2.1", 0L, 1_000L))
        assertNull(tracker.nextNotificationPercent("v0.2.1", 5L, 1_000L))
        assertEquals(1, tracker.nextNotificationPercent("v0.2.1", 10L, 1_000L))
        assertEquals(100, tracker.nextNotificationPercent("v0.2.1", 1_000L, 1_000L))
        assertNull(tracker.nextNotificationPercent("v0.2.1", 1_000L, 1_000L))

        // Starting a different release tag emits immediately even at the same percent.
        assertEquals(100, tracker.nextNotificationPercent("v0.2.2", 1_000L, 1_000L))

        // Reset allows the same tag/percent to be emitted again (e.g. retry after cancel/failure).
        tracker.reset()
        assertEquals(100, tracker.nextNotificationPercent("v0.2.2", 1_000L, 1_000L))
    }

    @Test
    fun trackerThrottlesIndeterminateUpdates() {
        val tracker = UpdateDownloadProgressTracker()

        assertEquals(-1, tracker.nextNotificationPercent("v0.2.1", 0L, 0L))
        assertNull(tracker.nextNotificationPercent("v0.2.1", 65_536L, 0L))
        assertEquals(50, tracker.nextNotificationPercent("v0.2.1", 500L, 1_000L))
    }
}
