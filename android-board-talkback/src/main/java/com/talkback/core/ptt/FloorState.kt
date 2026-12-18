package com.talkback.core.ptt

import com.talkback.core.model.EndpointAddress
import com.talkback.core.model.EndpointPriority

data class FloorSnapshot(
    val owner: EndpointAddress?,
    val epoch: Long,
    val version: Long
)

enum class FloorGrantResult {
    GRANTED,
    DENIED,
    STALE_VERSION,
    PREEMPTED
}

enum class SnapshotResult {
    IGNORED_OLD_EPOCH,
    UNCHANGED,
    UPDATED,
    OWNER_CHANGED,
    DEFERRED
}

enum class GrantApplyResult {
    APPLIED,
    ALREADY_CURRENT,
    STALE,
    CONFLICT
}

/**
 * Explicit floor ownership with versioned CAS (no wall-clock arbitration).
 */
class FloorState(
    private val preemptThreshold: EndpointPriority = EndpointPriority.EMERGENCY
) {
    private var owner: EndpointAddress? = null
    private var ownerPriority: EndpointPriority = EndpointPriority.NORMAL
    private var epoch: Long = 0
    private var version: Long = 0

    @Synchronized
    fun snapshot(): FloorSnapshot = FloorSnapshot(owner, epoch, version)

    @Synchronized
    fun restore(snapshot: FloorSnapshot, priority: EndpointPriority = EndpointPriority.NORMAL) {
        owner = snapshot.owner
        ownerPriority = if (snapshot.owner != null) priority else EndpointPriority.NORMAL
        epoch = snapshot.epoch
        version = snapshot.version
    }

    @Synchronized
    fun owner(): EndpointAddress? = owner

    @Synchronized
    fun ownerPriority(): EndpointPriority = ownerPriority

    @Synchronized
    fun version(): Long = version

    @Synchronized
    fun epoch(): Long = epoch

    /**
     * Attempt to grant floor to [requester] when incoming [requestVersion] wins CAS.
     */
    @Synchronized
    fun tryGrant(
        requester: EndpointAddress,
        requestVersion: Long,
        requestEpoch: Long,
        priority: EndpointPriority,
        requestTsMs: Long,
        arbitrator: FloorArbitrator
    ): FloorGrantResult {
        if (requestEpoch < epoch) return FloorGrantResult.STALE_VERSION
        val currentOwner = owner
        if (currentOwner != null && currentOwner != requester) {
            if (FloorPriorityPolicy.canPreempt(priority, ownerPriority, preemptThreshold)) {
                owner = requester
                ownerPriority = priority
                version += 1
                epoch += 1
                return FloorGrantResult.PREEMPTED
            }
            return FloorGrantResult.DENIED
        }
        owner = requester
        ownerPriority = priority
        version += 1
        return FloorGrantResult.GRANTED
    }

    @Synchronized
    fun release(by: EndpointAddress): Boolean {
        if (owner != by) return false
        owner = null
        ownerPriority = EndpointPriority.NORMAL
        version += 1
        epoch += 1
        return true
    }

    @Synchronized
    fun applyGrant(
        owner: EndpointAddress,
        version: Long,
        epoch: Long,
        priority: EndpointPriority = EndpointPriority.NORMAL
    ): GrantApplyResult {
        if (epoch < this.epoch) return GrantApplyResult.STALE
        if (epoch == this.epoch) {
            when {
                version < this.version -> return GrantApplyResult.STALE
                version == this.version -> {
                    return when {
                        this.owner == owner -> GrantApplyResult.ALREADY_CURRENT
                        else -> GrantApplyResult.CONFLICT
                    }
                }
            }
        }
        this.owner = owner
        this.ownerPriority = priority
        this.version = version
        if (epoch > this.epoch) this.epoch = epoch
        return GrantApplyResult.APPLIED
    }

    /**
     * Apply authority-published floor snapshot (replication path, not grant event).
     * [version] is assigned directly (not max) so replicas cannot retain ghost versions.
     */
    @Synchronized
    fun applySnapshot(
        owner: EndpointAddress?,
        version: Long,
        epoch: Long,
        priority: EndpointPriority = EndpointPriority.NORMAL
    ): SnapshotResult {
        if (epoch < this.epoch) return SnapshotResult.IGNORED_OLD_EPOCH
        if (epoch == this.epoch && version <= this.version) return SnapshotResult.UNCHANGED
        val ownerChanged = this.owner != owner
        this.owner = owner
        this.ownerPriority = if (owner != null) priority else EndpointPriority.NORMAL
        this.version = version
        this.epoch = epoch
        return if (ownerChanged) SnapshotResult.OWNER_CHANGED else SnapshotResult.UPDATED
    }

    @Synchronized
    fun reset() {
        owner = null
        ownerPriority = EndpointPriority.NORMAL
        epoch = 0
        version = 0
    }

    @Synchronized
    fun nextRequestVersion(): Long {
        version += 1
        return version
    }
}
