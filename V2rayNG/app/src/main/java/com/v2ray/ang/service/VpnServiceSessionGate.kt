package com.v2ray.ang.service

import com.v2ray.ang.service.lantern.VpnEngineMode

/**
 * Small, deterministic state machine for serializing service starts across teardown.
 *
 * System starts are special: they may only recover the exact session whose teardown
 * created them. That relationship survives promotion from pending to owner.
 */
internal class VpnServiceSessionGate {

    internal enum class Origin { USER, SYSTEM }
    internal enum class TeardownCause { INTERNAL, USER_STOP }
    internal enum class StartDecision { START_NOW, QUEUED, IGNORED }
    internal enum class StopDecision { STOP_OWNER, CANCEL_PENDING, CANCEL_TEARDOWN_RECOVERY, IGNORED }

    internal data class Start(
        val sessionId: Long,
        val startId: Int,
        val origin: Origin,
        val recoversSession: Long? = null,
        val stickyRecovery: Boolean = false,
        val engineMode: VpnEngineMode = VpnEngineMode.STANDARD_CORE,
    )

    @Volatile var owner: Start? = null
        private set
    @Volatile var pending: Start? = null
        private set
    @Volatile var teardownSession: Long? = null
        private set
    @Volatile var teardownInProgress: Boolean = false
        private set
    @Volatile var teardownCause: TeardownCause? = null
        private set

    /**
     * A promoted Always-on owner may still represent the session it recovers.
     * Treat either identity as retired before accepting a newer explicit start.
     */
    @Synchronized
    fun hasRetiredOwnerSession(isRetired: (Long) -> Boolean): Boolean {
        val current = owner ?: return false
        return isRetired(current.sessionId) ||
            current.recoversSession?.let(isRetired) == true
    }

    @Synchronized
    fun requestStart(request: Start, alwaysOnEnabled: Boolean): StartDecision {
        if (request.sessionId <= 0L) return StartDecision.IGNORED

        if (teardownInProgress) {
            if (request.origin == Origin.SYSTEM) {
                if (!alwaysOnEnabled || teardownCause == TeardownCause.USER_STOP) {
                    return StartDecision.IGNORED
                }
                // An explicit user request already waiting for teardown has priority.
                // Keep the first system recovery too; duplicate system intents must not
                // replace its session identity or leave an untracked pending request.
                if (pending != null) return StartDecision.IGNORED
                val recovering = teardownSession ?: return StartDecision.IGNORED
                pending = request.copy(recoversSession = recovering)
                return StartDecision.QUEUED
            }

            // A null START_STICKY redelivery must not displace a newer explicit
            // user request or a system recovery already queued for this teardown.
            if (request.stickyRecovery && pending != null) return StartDecision.IGNORED

            // A deliberate user start supersedes a system recovery, but not the
            // teardown itself. It is started only after teardown has completed.
            pending = request.copy(recoversSession = null)
            return StartDecision.QUEUED
        }

        if (owner != null) return StartDecision.IGNORED
        owner = request.copy(recoversSession = null)
        return StartDecision.START_NOW
    }

    @Synchronized
    fun beginTeardown(cause: TeardownCause) {
        teardownInProgress = true
        if (teardownSession == null) {
            teardownSession = owner?.let {
                if (it.origin == Origin.SYSTEM && it.recoversSession != null) it.recoversSession
                else it.sessionId
            }
        }
        teardownCause = if (cause == TeardownCause.USER_STOP) {
            TeardownCause.USER_STOP
        } else {
            teardownCause ?: TeardownCause.INTERNAL
        }
    }

    @Synchronized
    fun requestStop(sessionId: Long): StopDecision {
        if (sessionId <= 0L) return StopDecision.IGNORED

        val queued = pending
        if (queued?.origin == Origin.SYSTEM &&
            (queued.recoversSession == sessionId || queued.sessionId == sessionId)
        ) {
            pending = null
            teardownInProgress = true
            teardownCause = TeardownCause.USER_STOP
            return StopDecision.CANCEL_PENDING
        }
        if (queued?.origin == Origin.USER && queued.sessionId == sessionId) {
            pending = null
            teardownInProgress = true
            teardownCause = TeardownCause.USER_STOP
            return StopDecision.CANCEL_PENDING
        }

        if (teardownInProgress && teardownSession == sessionId) {
            // The old owner has already finished tearing down, but the service
            // has not completed its final idle/stop callback yet. Preserve a
            // different explicit user start, while suppressing Always-on recovery.
            teardownCause = TeardownCause.USER_STOP
            return StopDecision.CANCEL_TEARDOWN_RECOVERY
        }

        val current = owner
        if (current != null &&
            (current.sessionId == sessionId ||
                (current.origin == Origin.SYSTEM && current.recoversSession == sessionId))
        ) {
            if (teardownSession == null) {
                teardownSession = if (current.origin == Origin.SYSTEM && current.recoversSession != null) {
                    current.recoversSession
                } else {
                    current.sessionId
                }
            }
            owner = null
            teardownInProgress = true
            teardownCause = TeardownCause.USER_STOP
            return StopDecision.STOP_OWNER
        }

        return StopDecision.IGNORED
    }

    /**
     * Completes teardown and promotes only a still-valid pending request.
     * The promoted system owner retains recoversSession for a late STOP.
     */
    @Synchronized
    fun finishTeardown(): Start? {
        val previousTeardownSession = teardownSession
        val previousCause = teardownCause
        val queued = pending
        pending = null

        val next = when {
            queued == null -> null
            queued.origin == Origin.USER -> queued.copy(recoversSession = null)
            previousCause != TeardownCause.USER_STOP &&
                queued.recoversSession != null &&
                queued.recoversSession == previousTeardownSession -> queued
            else -> null
        }
        owner = next

        // If there is no promotable start, keep teardownSession and its cause until
        // finishServiceIfIdle(). A late SERVICE_INTERFACE must not resurrect a
        // user-stopped session in the gap before stopSelf().
        if (next != null) {
            teardownSession = null
            teardownInProgress = false
            teardownCause = null
        }
        return next
    }

    @Synchronized
    fun finishServiceIfIdle(): Boolean {
        if (owner != null || pending != null) return false
        teardownSession = null
        teardownInProgress = false
        teardownCause = null
        return true
    }

    @Synchronized
    fun clearOwner() {
        owner = null
    }
}
