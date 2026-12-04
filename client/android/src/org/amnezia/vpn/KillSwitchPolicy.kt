package org.amnezia.vpn

import org.amnezia.vpn.protocol.ProtocolState
import org.amnezia.vpn.util.net.InetNetwork
import org.amnezia.vpn.util.net.IpRange
import org.amnezia.vpn.util.net.IpRangeSet

enum class BlockMode {
    SOFT,
    STRICT
}

data class KillSwitchConfig(
    val softEnabled: Boolean = false,
    val strictEnabled: Boolean = false
) {
    /** Enabling Strict always implies Soft protections are active too. */
    val effectiveSoftEnabled: Boolean
        get() = softEnabled || strictEnabled
}

enum class SplitTunnelMode(val value: Int) {
    DISABLE(0),
    INCLUDE(1),
    EXCLUDE(2);

    companion object {
        fun fromInt(value: Int): SplitTunnelMode =
            entries.firstOrNull { it.value == value } ?: DISABLE
    }
}

data class BlackholeSplitTunnelInput(
    val siteMode: SplitTunnelMode = SplitTunnelMode.DISABLE,
    val sites: List<InetNetwork> = emptyList(),
    val appMode: SplitTunnelMode = SplitTunnelMode.DISABLE,
    val apps: List<String> = emptyList()
)

data class BlackholeRoute(
    val network: InetNetwork,
    val include: Boolean
)

data class BlackholeTunPlan(
    val ipv4Address: InetNetwork,
    val ipv6Address: InetNetwork,
    val dnsServer: String,
    val mtu: Int,
    val routes: List<BlackholeRoute>,
    val allowedApplications: List<String>,
    val disallowedApplications: List<String>,
    val addSamsungDnsRoute: Boolean
)

object KillSwitchPolicy {

    const val BLACKHOLE_IPV4_ADDRESS = "10.0.0.1"
    const val BLACKHOLE_IPV6_ADDRESS = "fd00::1"
    const val BLACKHOLE_DUMMY_DNS = "192.0.2.1"
    const val BLACKHOLE_MTU = 1280
    private const val ANDROID_TIRAMISU_API = 33

    fun shouldBlockBeforeConnect(config: KillSwitchConfig): Boolean =
        config.effectiveSoftEnabled

    fun shouldBlockOnUnexpectedDrop(config: KillSwitchConfig): Boolean =
        config.effectiveSoftEnabled

    fun shouldBlockOnUserDisconnect(config: KillSwitchConfig): Boolean =
        config.strictEnabled

    fun blockModeForDrop(config: KillSwitchConfig): BlockMode =
        if (config.strictEnabled) BlockMode.STRICT else BlockMode.SOFT

    fun blockModeForUserDisconnect(): BlockMode = BlockMode.STRICT

    fun shouldBlockAfterConfigChange(
        previous: KillSwitchConfig,
        updated: KillSwitchConfig,
        protocolState: ProtocolState,
        isCurrentlyBlocking: Boolean
    ): Boolean {
        if (protocolState == ProtocolState.CONNECTED) return false
        if (updated.strictEnabled) return true
        if (!updated.effectiveSoftEnabled) return false

        // Updated config is Soft-only (softEnabled = true, strictEnabled = false).
        // If user just turned Strict OFF while disconnected/blocking, unblock immediately.
        if (previous.strictEnabled && !updated.strictEnabled &&
            (protocolState == ProtocolState.DISCONNECTED || protocolState == ProtocolState.UNKNOWN)
        ) {
            return false
        }

        if (protocolState == ProtocolState.CONNECTING || protocolState == ProtocolState.RECONNECTING) {
            return true
        }

        return isCurrentlyBlocking
    }

    fun shouldKeepServiceAlive(
        protocolState: ProtocolState,
        isBlocking: Boolean,
        isServiceBound: Boolean
    ): Boolean =
        isServiceBound ||
            isBlocking ||
            (protocolState != ProtocolState.DISCONNECTED && protocolState != ProtocolState.UNKNOWN)

    fun buildBlackholeTunPlan(
        mode: BlockMode,
        splitTunnel: BlackholeSplitTunnelInput,
        selfPackageName: String,
        isOsLockdown: Boolean,
        sdkInt: Int,
        isSamsung: Boolean
    ): BlackholeTunPlan {
        val routes = buildRoutes(mode, splitTunnel, sdkInt)
        val (allowedApps, disallowedApps) = buildAppRules(mode, splitTunnel, selfPackageName, isOsLockdown)

        return BlackholeTunPlan(
            ipv4Address = InetNetwork(BLACKHOLE_IPV4_ADDRESS, 32),
            ipv6Address = InetNetwork(BLACKHOLE_IPV6_ADDRESS, 128),
            dnsServer = BLACKHOLE_DUMMY_DNS,
            mtu = BLACKHOLE_MTU,
            routes = routes,
            allowedApplications = allowedApps,
            disallowedApplications = disallowedApps,
            addSamsungDnsRoute = isSamsung
        )
    }

    private fun buildRoutes(
        mode: BlockMode,
        splitTunnel: BlackholeSplitTunnelInput,
        sdkInt: Int
    ): List<BlackholeRoute> {
        if (mode == BlockMode.STRICT) {
            return listOf(
                BlackholeRoute(InetNetwork("0.0.0.0", 0), include = true),
                BlackholeRoute(InetNetwork("::", 0), include = true)
            )
        }

        // SOFT mode: honor profile split-tunneling routes (matching Desktop soft KS semantics)
        return when (splitTunnel.siteMode) {
            SplitTunnelMode.INCLUDE -> {
                val filteredSites = splitTunnel.sites.filterNot(::isLoopback)
                if (filteredSites.isEmpty()) {
                    defaultSoftRoutes()
                } else {
                    val result = filteredSites.map { BlackholeRoute(it, include = true) }.toMutableList()
                    val dummyDnsRoute = InetNetwork(BLACKHOLE_DUMMY_DNS, 32)
                    if (result.none { it.network == dummyDnsRoute }) {
                        result += BlackholeRoute(dummyDnsRoute, include = true)
                    }
                    result
                }
            }

            SplitTunnelMode.EXCLUDE -> {
                val excludedSites = splitTunnel.sites
                if (excludedSites.isEmpty()) {
                    defaultSoftRoutes()
                } else if (sdkInt >= ANDROID_TIRAMISU_API) {
                    buildList {
                        add(BlackholeRoute(InetNetwork("0.0.0.0", 0), include = true))
                        add(BlackholeRoute(InetNetwork("2000::", 3), include = true))
                        excludedSites.forEach { add(BlackholeRoute(it, include = false)) }
                    }
                } else {
                    val ipRangeSet = IpRangeSet()
                    ipRangeSet.add(IpRange("0.0.0.0", 0))
                    ipRangeSet.add(IpRange("2000::", 3))
                    excludedSites.forEach { ipRangeSet.remove(IpRange(it)) }
                    ipRangeSet.remove(IpRange("127.0.0.0", 8))
                    ipRangeSet.remove(IpRange("::1", 128))
                    ipRangeSet.subnets()
                        .filterNot(::isLoopback)
                        .map { BlackholeRoute(it, include = true) }
                }
            }

            SplitTunnelMode.DISABLE -> defaultSoftRoutes()
        }
    }

    private fun defaultSoftRoutes(): List<BlackholeRoute> = listOf(
        BlackholeRoute(InetNetwork("0.0.0.0", 0), include = true),
        BlackholeRoute(InetNetwork("2000::", 3), include = true)
    )

    private fun buildAppRules(
        mode: BlockMode,
        splitTunnel: BlackholeSplitTunnelInput,
        selfPackageName: String,
        isOsLockdown: Boolean
    ): Pair<List<String>, List<String>> {
        val selfExclusion = if (!isOsLockdown && selfPackageName.isNotBlank()) {
            listOf(selfPackageName)
        } else {
            emptyList()
        }

        if (mode == BlockMode.STRICT) {
            return emptyList<String>() to selfExclusion
        }

        return when (splitTunnel.appMode) {
            SplitTunnelMode.INCLUDE -> {
                // Never include selfPackageName so Amnezia can resolve DNS and reconnect.
                // Android forbids setting both allowed and disallowed apps on the same Builder.
                val allowed = splitTunnel.apps
                    .filter { it.isNotBlank() && it != selfPackageName }
                    .distinct()
                if (allowed.isNotEmpty()) {
                    allowed to emptyList()
                } else {
                    emptyList<String>() to selfExclusion
                }
            }

            SplitTunnelMode.EXCLUDE -> {
                val disallowed = buildList {
                    addAll(splitTunnel.apps.filter { it.isNotBlank() })
                    addAll(selfExclusion)
                }.distinct()
                emptyList<String>() to disallowed
            }

            SplitTunnelMode.DISABLE -> emptyList<String>() to selfExclusion
        }
    }

    private fun isLoopback(network: InetNetwork): Boolean {
        val ipv6Loopback = InetNetwork("::1", 128)
        return if (network.isIpv4) {
            network.address.address[0] == 127.toByte()
        } else {
            network == ipv6Loopback
        }
    }
}
