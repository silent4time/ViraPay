package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Test

class TrustedTimeTest {
    @Test
    fun rollingTheClockBackDoesNotExtendTime() {
        val start = TrustedTime.advance(null, wall = 1_000, elapsed = 50)
        val later = TrustedTime.advance(start, wall = 1_010, elapsed = 60)
        val rolled = TrustedTime.advance(later, wall = 500, elapsed = 70)
        assertEquals(1_020, rolled.last)
    }

    @Test
    fun aRebootDoesNotStepBeforeTheLastTrustedInstant() {
        val start = TrustedTime.advance(null, wall = 5_000, elapsed = 100)
        val next = TrustedTime.advance(start, wall = 4_000, elapsed = 3)
        assertEquals(5_000, next.last)
    }

    @Test
    fun aForwardJumpIsAcceptedAndThenKeepsMoving() {
        val start = TrustedTime.advance(null, wall = 1_000, elapsed = 10)
        val jumped = TrustedTime.advance(start, wall = 2_000, elapsed = 11)
        val tick = TrustedTime.advance(jumped, wall = 2_000, elapsed = 12)
        assertEquals(2_001, tick.last)
    }
}
