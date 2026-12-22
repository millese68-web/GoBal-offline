package com.danielealbano.androidremotecontrolmcp.services.tunnel

import com.danielealbano.androidremotecontrolmcp.data.model.TunnelStatus
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("Offline TunnelManager")
class TunnelManagerTest {
    private val manager = TunnelManager()

    @Test
    fun `start never creates an outbound tunnel`() =
        runTest {
            manager.start(8080)
            assertEquals(TunnelStatus.Disconnected, manager.tunnelStatus.value)
    
        }

    @Test
    fun `stop keeps tunnel status disconnected`() =
        runTest {
            manager.start(8080)
            manager.stop()
            assertEquals(TunnelStatus.Disconnected, manager.tunnelStatus.value)
    
        }
}
