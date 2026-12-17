package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FarFocusTest {

    @Test
    fun infinityLocksExactAndNeverReverts() {
        // Stable near-zero across the whole settle window with
        // a gradual approach: infinity is a valid lock.
        val (verdict, distance) = RustCore.focusSettleVerdict(
            listOf(0.02f, 0.01f, 0f, 0f, 0f, 0.01f, 0f, 0f),
            focused = true, timedOut = false, prevDistance = 0.09f
        )
        assertEquals(1, verdict)
        val locked = distance!!
        assertEquals(0f, locked, 0f)
        repeat(100) {
            val decision = FocusLockLogic.decide(
                TapFocusState.LOCKED, locked, 3f, 10f
            )
            assertTrue(decision.afOff)
            assertEquals(locked, decision.distanceDiopters!!, 0f)
            assertFalse(decision.includeAfRegion)
            assertFalse(decision.triggerAllowed)
        }
        assertEquals(
            0.05f,
            RustCore.focusSettleVerdict(
                listOf(0.05f, 0.05f, 0.04f, 0.05f), true, false
            ).second!!,
            0f
        )
    }

    @Test
    fun fewZeroFramesAreNotProofOfInfinity() {
        assertEquals(
            0,
            RustCore.focusSettleVerdict(
                listOf(0f, 0f, 0.01f, 0f), true, false
            ).first
        )
        assertEquals(
            0,
            RustCore.focusSettleVerdict(listOf(0f), true, false).first
        )
        // One zero frame at timeout fails honestly.
        assertEquals(
            2,
            RustCore.focusSettleVerdict(
                listOf(0f), focused = true, timedOut = true
            ).first
        )
        // Sparse but stable zero for the whole window locks.
        assertEquals(
            1,
            RustCore.focusSettleVerdict(
                listOf(0f, 0.01f, 0f, 0f), focused = true,
                timedOut = true
            ).first
        )
    }

    @Test
    fun nearSubjectZeroDropoutNeverLocksInfinity() {
        // Cardboard up close: scan at 2.8 diopters, settle
        // reports exactly 0.00. Rejected, never a lock.
        val zeros = List(8) { 0f }
        assertTrue(FocusSettleLogic.jumpedToZero(zeros, 2.8f))
        assertEquals(
            0,
            RustCore.focusSettleVerdict(
                zeros, focused = true, timedOut = false,
                prevDistance = 2.8f
            ).first
        )
        val (verdict, distance) = RustCore.focusSettleVerdict(
            zeros, focused = true, timedOut = true,
            prevDistance = 2.8f
        )
        assertEquals(2, verdict)
        assertNull(distance)
        // Valid near samples in the same window lock exact,
        // once sharp, no second correction.
        val recovered = listOf(0f, 0f, 2.8f, 2.9f, 2.85f, 2.9f)
        val (v2, d2) = RustCore.focusSettleVerdict(
            recovered, focused = true, timedOut = false,
            prevDistance = 2.8f
        )
        assertEquals(1, v2)
        assertTrue(d2!! in 2.8f..2.9f)
        // Zero dropouts interleaved with near samples dropped.
        assertEquals(
            1,
            RustCore.focusSettleVerdict(
                listOf(2.8f, 2.9f, 0f, 0f, 2.85f, 2.9f, 2.88f, 2.9f),
                true, false
            ).first
        )
    }

    @Test
    fun outlierSamplesDoNotPullTheLock() {
        val samples = listOf(2.8f, 2.9f, 0.4f, 2.85f, 2.9f, 2.88f)
        val (verdict, distance) = RustCore.focusSettleVerdict(
            samples, focused = true, timedOut = false,
            prevDistance = 2.8f
        )
        assertEquals(1, verdict)
        assertTrue(distance!! in 2.8f..2.9f)
        // Actual sharp distance kept, never snapped to 0.00.
        assertEquals(
            0.02f,
            FocusSettleLogic.finalDistance(
                listOf(0.02f, 0.02f, 0.02f, 0.02f), 0.09f
            )!!,
            0f
        )
    }

    @Test
    fun farLensStillCreepingWaits() {
        assertEquals(
            0,
            RustCore.focusSettleVerdict(
                listOf(0.30f, 0.22f, 0.15f, 0.09f), true, false
            ).first
        )
        assertEquals(
            0,
            RustCore.focusSettleVerdict(
                listOf(0.09f, 0.06f, 0.04f, 0.02f), true, false
            ).first
        )
    }

    @Test
    fun nearSubjectStillSettles() {
        assertEquals(
            1,
            RustCore.focusSettleVerdict(
                listOf(5f, 5.2f, 4.9f, 5.1f), true, false
            ).first
        )
    }

    @Test
    fun timeoutIsHonestAndSuccessNeverNotifiesFailure() {
        assertEquals(
            1,
            RustCore.focusSettleVerdict(
                listOf(0.05f), focused = true, timedOut = true
            ).first
        )
        assertEquals(
            2,
            RustCore.focusSettleVerdict(
                listOf(0.3f, 0.2f), focused = false, timedOut = true
            ).first
        )
    }

    @Test
    fun farDriftNoiseIsNotLensMovement() {
        assertFalse(RustCore.focusDrifted(0f, 0.12f))
        assertFalse(RustCore.focusDrifted(0.05f, 0.18f))
        assertTrue(RustCore.focusDrifted(0f, 0.45f))
        assertTrue(RustCore.focusDrifted(5f, 3f))
    }
}
