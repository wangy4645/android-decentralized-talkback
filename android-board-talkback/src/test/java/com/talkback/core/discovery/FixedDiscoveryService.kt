package com.talkback.core.discovery

import com.talkback.core.model.ModuleId

/**
 * Fixed peer list for deterministic LAN integration tests.
 */
class FixedDiscoveryService(
    private val localModuleId: ModuleId,
    allPeers: List<ModulePresence>
) : ModuleDiscoveryService {
    @Volatile
    private var allPeers: List<ModulePresence> = allPeers
    private var listener: ((List<ModulePresence>) -> Unit)? = null

    override fun start(localModule: ModuleId, signalingPort: Int) {
        publish()
    }

    override fun stop() {
        listener = null
    }

    override fun onPresenceChanged(listener: (List<ModulePresence>) -> Unit) {
        this.listener = listener
        publish()
    }

    fun publishNow() {
        publish()
    }

    fun replacePeers(peers: List<ModulePresence>) {
        allPeers = peers
        publish()
    }

    private fun publish() {
        listener?.invoke(allPeers.filter { it.moduleId != localModuleId })
    }
}
