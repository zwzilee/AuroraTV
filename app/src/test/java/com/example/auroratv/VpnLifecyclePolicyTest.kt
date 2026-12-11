package com.example.auroratv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnLifecyclePolicyTest {
    @Test fun aStopInvalidatesAnOlderQueuedStart() {
        val policy = VpnLifecyclePolicy()
        val queuedStart = policy.start()
        policy.stop()
        assertFalse(policy.isCurrent(queuedStart))
        val laterStart = policy.start()
        assertTrue(policy.isCurrent(laterStart))
        assertFalse(policy.isCurrent(queuedStart))
    }

    @Test fun onlyInternetNetworksWithoutVpnTransportArePhysicalCandidates() {
        assertTrue(VpnLifecyclePolicy.isPhysicalInternet(hasInternet = true, isVpn = false))
        assertFalse(VpnLifecyclePolicy.isPhysicalInternet(hasInternet = true, isVpn = true))
        assertFalse(VpnLifecyclePolicy.isPhysicalInternet(hasInternet = false, isVpn = false))
    }

    @Test fun startCompletionMustMatchItsRequestGeneration() {
        assertTrue(VpnLifecyclePolicy.matchesRequest("new", "new"))
        assertFalse(VpnLifecyclePolicy.matchesRequest("new", "old"))
        assertTrue(VpnLifecyclePolicy.matchesRequest(null, "old"))
    }
}
