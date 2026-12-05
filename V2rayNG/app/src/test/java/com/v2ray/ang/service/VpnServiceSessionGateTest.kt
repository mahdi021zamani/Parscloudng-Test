package com.v2ray.ang.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.v2ray.ang.service.lantern.VpnEngineMode

class VpnServiceSessionGateTest {

    @Test
    fun stopOldSessionCancelsPendingSystemRecovery() {
        val gate = VpnServiceSessionGate()
        assertEquals(
            VpnServiceSessionGate.StartDecision.START_NOW,
            gate.requestStart(user(5), alwaysOnEnabled = true),
        )
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertEquals(5L, gate.pending?.recoversSession)

        assertEquals(VpnServiceSessionGate.StopDecision.CANCEL_PENDING, gate.requestStop(5))
        assertNull(gate.pending)
        assertEquals(VpnServiceSessionGate.TeardownCause.USER_STOP, gate.teardownCause)
        assertNull(gate.finishTeardown())
        assertNull(gate.owner)
    }

    @Test
    fun systemOwnerRetainsOriginalRecoveryTargetAcrossItsOwnTeardown() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)
        val promoted = gate.finishTeardown()
        assertEquals(5L, promoted?.recoversSession)

        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        assertEquals(5L, gate.teardownSession)
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(system(7), alwaysOnEnabled = true),
        )
        assertEquals(5L, gate.pending?.recoversSession)
        assertEquals(VpnServiceSessionGate.StopDecision.CANCEL_PENDING, gate.requestStop(5))
        assertNull(gate.finishTeardown())
    }

    @Test
    fun stopOldSessionStillCancelsSystemRecoveryAfterPromotion() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)

        val promoted = gate.finishTeardown()
        assertEquals(6L, promoted?.sessionId)
        assertEquals(5L, promoted?.recoversSession)

        assertEquals(VpnServiceSessionGate.StopDecision.STOP_OWNER, gate.requestStop(5))
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.USER_STOP)
        assertNull(gate.finishTeardown())
        assertNull(gate.owner)
    }

    @Test
    fun lateStopDoesNotAffectDifferentUserOwner() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(7), alwaysOnEnabled = true)

        assertEquals(VpnServiceSessionGate.StopDecision.IGNORED, gate.requestStop(5))
        assertEquals(7L, gate.owner?.sessionId)
    }

    @Test
    fun lateStopDoesNotCancelDifferentPendingUserStart() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)
        gate.requestStart(user(7), alwaysOnEnabled = true)

        assertEquals(7L, gate.pending?.sessionId)
        assertEquals(VpnServiceSessionGate.StopDecision.CANCEL_TEARDOWN_RECOVERY, gate.requestStop(5))
        assertEquals(7L, gate.pending?.sessionId)
        assertEquals(7L, gate.finishTeardown()?.sessionId)
    }

    @Test
    fun systemRecoveryDoesNotReplacePendingUserStart() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(user(7), alwaysOnEnabled = true)

        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(8), alwaysOnEnabled = true),
        )
        assertEquals(7L, gate.pending?.sessionId)
        assertEquals(VpnServiceSessionGate.Origin.USER, gate.pending?.origin)
    }

    @Test
    fun duplicateSystemRecoveryDoesNotReplaceFirstPendingSystemSession() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)

        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(7), alwaysOnEnabled = true),
        )
        assertEquals(6L, gate.pending?.sessionId)
        assertEquals(5L, gate.pending?.recoversSession)
    }

    @Test
    fun nullStickyRecoveryDoesNotReplaceNewerPendingUserStart() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(user(7), alwaysOnEnabled = true)

        val sticky = VpnServiceSessionGate.Start(
            sessionId = 5L,
            startId = 8,
            origin = VpnServiceSessionGate.Origin.USER,
            stickyRecovery = true,
        )
        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(sticky, alwaysOnEnabled = true),
        )
        assertEquals(7L, gate.pending?.sessionId)
        assertEquals(7L, gate.finishTeardown()?.sessionId)
    }

    @Test
    fun nullStickyRedeliveryDoesNotDisplaceOrInvalidatePendingSystemRecovery() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)

        val sticky = VpnServiceSessionGate.Start(
            sessionId = 5L,
            startId = 7,
            origin = VpnServiceSessionGate.Origin.USER,
            stickyRecovery = true,
        )
        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(sticky, alwaysOnEnabled = true),
        )
        assertEquals(6L, gate.pending?.sessionId)
        assertEquals(5L, gate.pending?.recoversSession)
        assertEquals(6L, gate.finishTeardown()?.sessionId)
    }

    @Test
    fun explicitStopCancelsQueuedUserStartWithoutStoppingOldOwnerDirectly() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(user(7), alwaysOnEnabled = true)

        assertEquals(VpnServiceSessionGate.StopDecision.CANCEL_PENDING, gate.requestStop(7))
        assertNull(gate.pending)
        assertEquals(VpnServiceSessionGate.TeardownCause.USER_STOP, gate.teardownCause)
        assertNull(gate.finishTeardown())
    }

    @Test
    fun alwaysOnCannotQueueDuringUserStopTeardown() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.USER_STOP)

        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertNull(gate.pending)
    }

    @Test
    fun teardownIdentitySurvivesUntilFinalIdleCheckForLateSystemStart() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        assertNull(gate.finishTeardown())
        assertTrue(gate.teardownInProgress)
        assertEquals(5L, gate.teardownSession)
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertEquals(5L, gate.pending?.recoversSession)
        assertEquals(6L, gate.finishTeardown()?.sessionId)
        assertFalse(gate.teardownInProgress)
    }

    @Test
    fun userStopCauseSurvivesUntilIdleAndRejectsLateSystemStart() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.USER_STOP)

        assertNull(gate.finishTeardown())
        assertTrue(gate.teardownInProgress)
        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertTrue(gate.finishServiceIfIdle())
        assertFalse(gate.teardownInProgress)
        assertEquals(
            VpnServiceSessionGate.StartDecision.START_NOW,
            gate.requestStart(system(7), alwaysOnEnabled = true),
        )
    }

    @Test
    fun stopDuringActiveTeardownMarksUserStopWithoutRestartingTeardown() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        assertEquals(
            VpnServiceSessionGate.StopDecision.CANCEL_TEARDOWN_RECOVERY,
            gate.requestStop(5),
        )
        assertEquals(VpnServiceSessionGate.TeardownCause.USER_STOP, gate.teardownCause)
        assertEquals(5L, gate.owner?.sessionId)
        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertNull(gate.finishTeardown())
        assertTrue(gate.finishServiceIfIdle())
    }

    @Test
    fun finalIdleCheckDoesNotDiscardPendingExplicitStart() {
        val gate = VpnServiceSessionGate()
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(user(7), alwaysOnEnabled = true)

        assertFalse(gate.finishServiceIfIdle())
        assertEquals(7L, gate.pending?.sessionId)
        assertEquals(7L, gate.finishTeardown()?.sessionId)
    }

    @Test
    fun stopInFinalIdleWindowSuppressesLateAlwaysOnRecovery() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        assertNull(gate.finishTeardown())

        assertEquals(
            VpnServiceSessionGate.StopDecision.CANCEL_TEARDOWN_RECOVERY,
            gate.requestStop(5),
        )
        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertTrue(gate.finishServiceIfIdle())
        assertFalse(gate.teardownInProgress)
    }

    @Test
    fun stopInFinalIdleWindowPreservesUnrelatedExplicitUserStart() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        assertNull(gate.finishTeardown())
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(user(7), alwaysOnEnabled = true),
        )

        assertEquals(
            VpnServiceSessionGate.StopDecision.CANCEL_TEARDOWN_RECOVERY,
            gate.requestStop(5),
        )
        assertEquals(7L, gate.finishTeardown()?.sessionId)
        assertEquals(VpnServiceSessionGate.Origin.USER, gate.owner?.origin)
    }

    @Test
    fun systemStartWithoutRecoveryTargetIsIgnoredDuringTeardownButUserStartQueues() {
        val gate = VpnServiceSessionGate()
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(6), alwaysOnEnabled = true),
        )
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(user(7), alwaysOnEnabled = true),
        )
        assertEquals(7L, gate.finishTeardown()?.sessionId)
    }

    @Test
    fun explicitStopOfPendingSystemSessionCancelsThatExactPendingRequest() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)

        assertEquals(VpnServiceSessionGate.StopDecision.CANCEL_PENDING, gate.requestStop(6))
        assertNull(gate.pending)
        assertEquals(VpnServiceSessionGate.TeardownCause.USER_STOP, gate.teardownCause)
        assertNull(gate.finishTeardown())
    }

    @Test
    fun systemRecoveryRequiresAlwaysOnAndKeepsExactRecoveryLink() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        assertEquals(
            VpnServiceSessionGate.StartDecision.IGNORED,
            gate.requestStart(system(6), alwaysOnEnabled = false),
        )
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(system(7), alwaysOnEnabled = true),
        )
        assertTrue(gate.pending?.recoversSession == 5L)
    }

    @Test
    fun retiredRecoveryTargetMakesPromotedSystemOwnerEligibleForReplacement() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(system(6), alwaysOnEnabled = true)

        val promoted = gate.finishTeardown()
        assertEquals(6L, promoted?.sessionId)
        assertEquals(5L, promoted?.recoversSession)

        // The system owner's own ID is live, but the session it represents was stopped.
        assertTrue(gate.hasRetiredOwnerSession { it == 5L })

        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(user(7), alwaysOnEnabled = true),
        )
        assertEquals(7L, gate.pending?.sessionId)
        assertEquals(7L, gate.finishTeardown()?.sessionId)
    }

    @Test
    fun retiredOwnerSessionStillTriggersReplacement() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5), alwaysOnEnabled = true)

        assertTrue(gate.hasRetiredOwnerSession { it == 5L })
        assertFalse(gate.hasRetiredOwnerSession { it == 7L })
        assertFalse(gate.hasRetiredOwnerSession { false })
    }

    @Test
    fun queuedLanternModeSurvivesPromotionWithoutChangingExistingOwner() {
        val gate = VpnServiceSessionGate()
        assertEquals(
            VpnServiceSessionGate.StartDecision.START_NOW,
            gate.requestStart(user(5), alwaysOnEnabled = true),
        )
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        val lanternStart = user(7).copy(engineMode = VpnEngineMode.LANTERN)
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(lanternStart, alwaysOnEnabled = true),
        )
        assertEquals(VpnEngineMode.LANTERN, gate.pending?.engineMode)

        val promoted = gate.finishTeardown()
        assertEquals(7L, promoted?.sessionId)
        assertEquals(VpnEngineMode.LANTERN, promoted?.engineMode)
    }

    @Test
    fun rejectingLanternOwnerCanPromoteQueuedStandardSession() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5).copy(engineMode = VpnEngineMode.LANTERN), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)
        gate.requestStart(user(7), alwaysOnEnabled = true)

        val promoted = gate.finishTeardown()
        assertEquals(7L, promoted?.sessionId)
        assertEquals(VpnEngineMode.STANDARD_CORE, promoted?.engineMode)
    }

    @Test
    fun systemRecoveryRetainsTheModeResolvedForTheRecoveredSession() {
        val gate = VpnServiceSessionGate()
        gate.requestStart(user(5).copy(engineMode = VpnEngineMode.LANTERN), alwaysOnEnabled = true)
        gate.beginTeardown(VpnServiceSessionGate.TeardownCause.INTERNAL)

        val recovery = system(6).copy(engineMode = VpnEngineMode.LANTERN)
        assertEquals(
            VpnServiceSessionGate.StartDecision.QUEUED,
            gate.requestStart(recovery, alwaysOnEnabled = true),
        )
        val promoted = gate.finishTeardown()
        assertEquals(5L, promoted?.recoversSession)
        assertEquals(VpnEngineMode.LANTERN, promoted?.engineMode)
    }

    private fun user(id: Long) = VpnServiceSessionGate.Start(
        sessionId = id,
        startId = id.toInt(),
        origin = VpnServiceSessionGate.Origin.USER,
    )

    private fun system(id: Long) = VpnServiceSessionGate.Start(
        sessionId = id,
        startId = id.toInt(),
        origin = VpnServiceSessionGate.Origin.SYSTEM,
    )
}
