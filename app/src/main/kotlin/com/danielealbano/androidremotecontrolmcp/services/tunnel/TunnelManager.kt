package com.danielealbano.androidremotecontrolmcp.services.tunnel

import com.danielealbano.androidremotecontrolmcp.data.model.TunnelStatus
import javax.inject.Inject
import javax.inject.Singleton

/** Offline-only tunnel facade. It preserves the UI contract but never starts an outbound tunnel. */
@Singleton
class TunnelManager
    @Inject
    constructor() {
        private val _tunnelStatus = kotlinx.coroutines.flow.MutableStateFlow<TunnelStatus>(TunnelStatus.Disconnected)
        val tunnelStatus: kotlinx.coroutines.flow.StateFlow<TunnelStatus> = _tunnelStatus

        @Suppress("UNUSED_PARAMETER")
        suspend fun start(localPort: Int) {
            _tunnelStatus.value = TunnelStatus.Disconnected
        }

        suspend fun stop() {
            _tunnelStatus.value = TunnelStatus.Disconnected
        }
    }
