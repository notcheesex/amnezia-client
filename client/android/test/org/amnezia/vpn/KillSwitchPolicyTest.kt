package org.amnezia.vpn

import org.amnezia.vpn.protocol.ProtocolState
import org.amnezia.vpn.util.net.InetNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KillSwitchPolicyTest {

    private val selfPkg = "org.amnezia.vpn"

    @Test
    fun softAndStrictOffNeverBlock() {
        val cfg = KillSwitchConfig(softEnabled = false, strictEnabled = false)
        assertFalse(cfg.effectiveSoftEnabled)
        assertFalse(KillSwitchPolicy.shouldBlockBeforeConnect(cfg))
        assertFalse(KillSwitchPolicy.shouldBlockOnUnexpectedDrop(cfg))
        assertFalse(KillSwitchPolicy.shouldBlockOnUserDisconnect(cfg))
    }

    @Test
    fun softOnlyBlocksDropsAndConnectsButNotManualDisconnect() {
        val cfg = KillSwitchConfig(softEnabled = true, strictEnabled = false)
        assertTrue(cfg.effectiveSoftEnabled)
        assertTrue(KillSwitchPolicy.shouldBlockBeforeConnect(cfg))
        assertTrue(KillSwitchPolicy.shouldBlockOnUnexpectedDrop(cfg))
        assertFalse(KillSwitchPolicy.shouldBlockOnUserDisconnect(cfg))
        assertEquals(BlockMode.SOFT, KillSwitchPolicy.blockModeForDrop(cfg))
    }

    @Test
    fun strictImpliesSoftAndBlocksManualDisconnect() {
        val cfg = KillSwitchConfig(softEnabled = false, strictEnabled = true)
        assertTrue(cfg.effectiveSoftEnabled)
        assertTrue(KillSwitchPolicy.shouldBlockBeforeConnect(cfg))
        assertTrue(KillSwitchPolicy.shouldBlockOnUnexpectedDrop(cfg))
        assertTrue(KillSwitchPolicy.shouldBlockOnUserDisconnect(cfg))
        assertEquals(BlockMode.STRICT, KillSwitchPolicy.blockModeForDrop(cfg))
    }

    @Test
    fun configChangeTransitionsMatchSpec() {
        val off = KillSwitchConfig(softEnabled = false, strictEnabled = false)
        val soft = KillSwitchConfig(softEnabled = true, strictEnabled = false)
        val strict = KillSwitchConfig(softEnabled = true, strictEnabled = true)

        // Enabling Soft while disconnected does not immediately block
        assertFalse(
            KillSwitchPolicy.shouldBlockAfterConfigChange(
                previous = off,
                updated = soft,
                protocolState = ProtocolState.DISCONNECTED,
                isCurrentlyBlocking = false
            )
        )

        // Enabling Strict while disconnected immediately blocks
        assertTrue(
            KillSwitchPolicy.shouldBlockAfterConfigChange(
                previous = soft,
                updated = strict,
                protocolState = ProtocolState.DISCONNECTED,
                isCurrentlyBlocking = false
            )
        )

        // Disabling Strict while disconnected & blocking immediately unblocks (even if Soft remains ON)
        assertFalse(
            KillSwitchPolicy.shouldBlockAfterConfigChange(
                previous = strict,
                updated = soft,
                protocolState = ProtocolState.DISCONNECTED,
                isCurrentlyBlocking = true
            )
        )

        // Disabling Soft while error-blocked immediately unblocks
        assertFalse(
            KillSwitchPolicy.shouldBlockAfterConfigChange(
                previous = soft,
                updated = off,
                protocolState = ProtocolState.DISCONNECTED,
                isCurrentlyBlocking = true
            )
        )

        // Toggling Strict ON while CONNECTED does not disrupt active tunnel
        assertFalse(
            KillSwitchPolicy.shouldBlockAfterConfigChange(
                previous = soft,
                updated = strict,
                protocolState = ProtocolState.CONNECTED,
                isCurrentlyBlocking = false
            )
        )

        // Enabling Soft while CONNECTING activates blocking
        assertTrue(
            KillSwitchPolicy.shouldBlockAfterConfigChange(
                previous = off,
                updated = soft,
                protocolState = ProtocolState.CONNECTING,
                isCurrentlyBlocking = false
            )
        )
    }

    @Test
    fun keepServiceAliveWhileBlockingOrBoundOrActive() {
        assertTrue(KillSwitchPolicy.shouldKeepServiceAlive(ProtocolState.DISCONNECTED, isBlocking = true, isServiceBound = false))
        assertTrue(KillSwitchPolicy.shouldKeepServiceAlive(ProtocolState.DISCONNECTED, isBlocking = false, isServiceBound = true))
        assertTrue(KillSwitchPolicy.shouldKeepServiceAlive(ProtocolState.CONNECTED, isBlocking = false, isServiceBound = false))
        assertFalse(KillSwitchPolicy.shouldKeepServiceAlive(ProtocolState.DISCONNECTED, isBlocking = false, isServiceBound = false))
        assertFalse(KillSwitchPolicy.shouldKeepServiceAlive(ProtocolState.UNKNOWN, isBlocking = false, isServiceBound = false))
    }

    @Test
    fun strictBlackholePlanCapturesFullDualStackAndIgnoresSplitTunnel() {
        val split = BlackholeSplitTunnelInput(
            siteMode = SplitTunnelMode.EXCLUDE,
            sites = listOf(InetNetwork("192.168.1.0", 24)),
            appMode = SplitTunnelMode.EXCLUDE,
            apps = listOf("com.example.browser")
        )
        val plan = KillSwitchPolicy.buildBlackholeTunPlan(
            mode = BlockMode.STRICT,
            splitTunnel = split,
            selfPackageName = selfPkg,
            isOsLockdown = false,
            sdkInt = 34,
            isSamsung = false
        )

        assertEquals(InetNetwork("10.0.0.1", 32), plan.ipv4Address)
        assertEquals(InetNetwork("fd00::1", 128), plan.ipv6Address)
        assertEquals("192.0.2.1", plan.dnsServer)
        assertEquals(1280, plan.mtu)
        assertEquals(
            listOf(
                BlackholeRoute(InetNetwork("0.0.0.0", 0), true),
                BlackholeRoute(InetNetwork("::", 0), true)
            ),
            plan.routes
        )
        assertTrue(plan.allowedApplications.isEmpty())
        assertEquals(listOf(selfPkg), plan.disallowedApplications)
        assertFalse(plan.addSamsungDnsRoute)
    }

    @Test
    fun strictBlackholeOmitsSelfExclusionWhenOsLockdownEnabled() {
        val plan = KillSwitchPolicy.buildBlackholeTunPlan(
            mode = BlockMode.STRICT,
            splitTunnel = BlackholeSplitTunnelInput(),
            selfPackageName = selfPkg,
            isOsLockdown = true,
            sdkInt = 35,
            isSamsung = true
        )

        assertTrue(plan.allowedApplications.isEmpty())
        assertTrue(plan.disallowedApplications.isEmpty())
        assertTrue(plan.addSamsungDnsRoute)
    }

    @Test
    fun softBlackholeIncludeSitesModeBlocksOnlyIncludedSitesPlusDummyDns() {
        val targetSite = InetNetwork("1.1.1.1", 32)
        val split = BlackholeSplitTunnelInput(
            siteMode = SplitTunnelMode.INCLUDE,
            sites = listOf(targetSite, InetNetwork("127.0.0.1", 32)),
            appMode = SplitTunnelMode.INCLUDE,
            apps = listOf("com.example.chat", selfPkg)
        )
        val plan = KillSwitchPolicy.buildBlackholeTunPlan(
            mode = BlockMode.SOFT,
            splitTunnel = split,
            selfPackageName = selfPkg,
            isOsLockdown = false,
            sdkInt = 34,
            isSamsung = false
        )

        assertEquals(
            listOf(
                BlackholeRoute(targetSite, true),
                BlackholeRoute(InetNetwork("192.0.2.1", 32), true)
            ),
            plan.routes
        )
        // Must NEVER populate both allowed and disallowed app lists
        assertEquals(listOf("com.example.chat"), plan.allowedApplications)
        assertTrue(plan.disallowedApplications.isEmpty())
    }

    @Test
    fun softBlackholeExcludeSitesApi33UsesExcludeRoute() {
        val lan = InetNetwork("192.168.1.0", 24)
        val split = BlackholeSplitTunnelInput(
            siteMode = SplitTunnelMode.EXCLUDE,
            sites = listOf(lan),
            appMode = SplitTunnelMode.EXCLUDE,
            apps = listOf("com.example.lanapp")
        )
        val plan = KillSwitchPolicy.buildBlackholeTunPlan(
            mode = BlockMode.SOFT,
            splitTunnel = split,
            selfPackageName = selfPkg,
            isOsLockdown = false,
            sdkInt = 33,
            isSamsung = false
        )

        assertEquals(
            listOf(
                BlackholeRoute(InetNetwork("0.0.0.0", 0), true),
                BlackholeRoute(InetNetwork("2000::", 3), true),
                BlackholeRoute(lan, false)
            ),
            plan.routes
        )
        assertTrue(plan.allowedApplications.isEmpty())
        assertEquals(listOf("com.example.lanapp", selfPkg), plan.disallowedApplications)
    }

    @Test
    fun softBlackholeExcludeSitesPreApi33SubtractsRanges() {
        val lan = InetNetwork("192.168.1.0", 24)
        val split = BlackholeSplitTunnelInput(
            siteMode = SplitTunnelMode.EXCLUDE,
            sites = listOf(lan)
        )
        val plan = KillSwitchPolicy.buildBlackholeTunPlan(
            mode = BlockMode.SOFT,
            splitTunnel = split,
            selfPackageName = selfPkg,
            isOsLockdown = false,
            sdkInt = 31,
            isSamsung = false
        )

        assertTrue(plan.routes.isNotEmpty())
        assertTrue(plan.routes.all { it.include })
        assertFalse(plan.routes.any { it.network == lan })
        assertFalse(plan.routes.any { it.network == InetNetwork("0.0.0.0", 0) })
    }
}
