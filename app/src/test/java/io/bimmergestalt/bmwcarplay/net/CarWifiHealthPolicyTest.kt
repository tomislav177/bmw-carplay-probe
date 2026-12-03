package io.bimmergestalt.bmwcarplay.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException

class CarWifiHealthPolicyTest {

    @Test
    fun detectsExactLiveLogEnonetBindSocketFailureAsDefiniteDeadNetwork() {
        val exactLogError = SocketException(
            "Binding socket to network 133 failed: ENONET (Machine is not on the network)",
        )
        assertTrue(CarWifiHealthPolicy.isDefiniteDeadNetworkError(exactLogError))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkSocketCreateError(exactLogError))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkConnectError(exactLogError, isIpv6Target = false))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkConnectError(exactLogError, isIpv6Target = true))
        assertTrue(CarWifiHealthPolicy.isLikelyWifiCollapseReason(exactLogError.message))
    }

    @Test
    fun detectsNestedCauseDeadNetworkErrors() {
        val wrapped = IOException(
            "connect failed",
            SocketException("sendto failed: ENETDOWN (Network is down)"),
        )
        assertTrue(CarWifiHealthPolicy.isDefiniteDeadNetworkError(wrapped))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkSocketCreateError(wrapped))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkConnectError(wrapped, isIpv6Target = false))

        val noDev = IOException("setsockopt failed: ENODEV (No such device)")
        assertTrue(CarWifiHealthPolicy.isDefiniteDeadNetworkError(noDev))
    }

    @Test
    fun doesNotFlagTransientPeerErrorsAsDeadNetwork() {
        val peerErrors = listOf(
            ConnectException("failed to connect to /172.16.222.49 (port 7000): ECONNREFUSED (Connection refused)"),
            SocketTimeoutException("failed to connect to /172.16.222.49 (port 7000) after 2500ms"),
            NoRouteToHostException("EHOSTUNREACH (No route to host)"),
            EOFException("BMW zatvorio RTSP kontrolni socket (EOF)"),
            SocketException("Broken pipe"),
            SocketException("Connection reset by peer"),
        )
        for (err in peerErrors) {
            assertFalse("Should not flag ${err.message}", CarWifiHealthPolicy.isDefiniteDeadNetworkError(err))
            assertFalse("Should not flag ${err.message}", CarWifiHealthPolicy.isDeadNetworkSocketCreateError(err))
            assertFalse("Should not flag ${err.message}", CarWifiHealthPolicy.isDeadNetworkConnectError(err, isIpv6Target = false))
        }
    }

    @Test
    fun ignoresIpv6LinkLocalEnetunreachWhileFlaggingIpv4AndCreateSocketEnetunreach() {
        val enetunreach = SocketException("connect failed: ENETUNREACH (Network is unreachable)")
        assertFalse(CarWifiHealthPolicy.isDefiniteDeadNetworkError(enetunreach))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkSocketCreateError(enetunreach))
        assertTrue(CarWifiHealthPolicy.isDeadNetworkConnectError(enetunreach, isIpv6Target = false))
        assertFalse(CarWifiHealthPolicy.isDeadNetworkConnectError(enetunreach, isIpv6Target = true))
    }

    @Test
    fun identifiesSoftwareCausedConnectionAbortAsLikelyWifiCollapseReason() {
        assertTrue(CarWifiHealthPolicy.isLikelyWifiCollapseReason("RTSP /feedback prekinut: Software caused connection abort"))
        assertTrue(CarWifiHealthPolicy.isLikelyWifiCollapseReason("ECONNABORTED"))
        assertFalse(CarWifiHealthPolicy.isLikelyWifiCollapseReason("BMW zatvorio RTSP kontrolni socket (EOF)"))
        assertFalse(CarWifiHealthPolicy.isLikelyWifiCollapseReason(null))
    }

    @Test
    fun forcesFreshWifiConnectWhenCachedCarNetworkIsDeadOnRepeated0x5703() {
        // Exact 17:20:51 bug scenario: same SSID/password, stale activeCarNetInfo (net=133) + stale specifier,
        // but Android ConnectivityManager says net=133 is dead -> MUST connect Wi-Fi fresh!
        val action = CarWifiHealthPolicy.decideActionOnWifiCredentials(
            sameConfigAsPrevious = true,
            hasActiveCarNetwork = true,
            activeCarNetworkAlive = false,
            specifierRequestActive = true,
            airPlayInfoSucceeded = false,
        )
        assertEquals(CarWifiHealthPolicy.WifiCredentialsAction.CONNECT_WIFI_FRESH, action)
    }

    @Test
    fun reusesLiveWifiWhenReallyAliveAfterRtspDrop() {
        // Exact 16:59:40 / 17:19:47 healthy scenario: same config, net=133 genuinely alive, RTSP dropped -> probe /info immediately
        val action = CarWifiHealthPolicy.decideActionOnWifiCredentials(
            sameConfigAsPrevious = true,
            hasActiveCarNetwork = true,
            activeCarNetworkAlive = true,
            specifierRequestActive = true,
            airPlayInfoSucceeded = false,
        )
        assertEquals(CarWifiHealthPolicy.WifiCredentialsAction.REUSE_LIVE_WIFI_FOR_AIRPLAY, action)
    }

    @Test
    fun keepsActiveSessionWhenLiveWifiAndAirPlayBothActive() {
        val action = CarWifiHealthPolicy.decideActionOnWifiCredentials(
            sameConfigAsPrevious = true,
            hasActiveCarNetwork = true,
            activeCarNetworkAlive = true,
            specifierRequestActive = true,
            airPlayInfoSucceeded = true,
        )
        assertEquals(CarWifiHealthPolicy.WifiCredentialsAction.KEEP_ACTIVE_SESSION, action)
    }

    @Test
    fun waitsForInFlightSpecifierOnlyWhenNoDeadNetworkWasCached() {
        val waiting = CarWifiHealthPolicy.decideActionOnWifiCredentials(
            sameConfigAsPrevious = true,
            hasActiveCarNetwork = false,
            activeCarNetworkAlive = false,
            specifierRequestActive = true,
            airPlayInfoSucceeded = false,
        )
        assertEquals(CarWifiHealthPolicy.WifiCredentialsAction.WAIT_FOR_IN_FLIGHT_SPECIFIER, waiting)

        val freshWhenNoSpecifier = CarWifiHealthPolicy.decideActionOnWifiCredentials(
            sameConfigAsPrevious = true,
            hasActiveCarNetwork = false,
            activeCarNetworkAlive = false,
            specifierRequestActive = false,
            airPlayInfoSucceeded = false,
        )
        assertEquals(CarWifiHealthPolicy.WifiCredentialsAction.CONNECT_WIFI_FRESH, freshWhenNoSpecifier)

        val freshWhenCredentialsChanged = CarWifiHealthPolicy.decideActionOnWifiCredentials(
            sameConfigAsPrevious = false,
            hasActiveCarNetwork = true,
            activeCarNetworkAlive = true,
            specifierRequestActive = true,
            airPlayInfoSucceeded = true,
        )
        assertEquals(CarWifiHealthPolicy.WifiCredentialsAction.CONNECT_WIFI_FRESH, freshWhenCredentialsChanged)
    }

    @Test
    fun choosesHandsFreeBackgroundAutoReconnectOnlyAfterPriorConnectionToSameWifi() {
        assertEquals(
            CarWifiHealthPolicy.WifiJoinLaunchMode.FOREGROUND_IMMEDIATE,
            CarWifiHealthPolicy.decideWifiJoinLaunchMode(
                forceImmediate = false,
                activityInForeground = true,
                previouslyConnectedSameConfig = false,
            ),
        )
        assertEquals(
            CarWifiHealthPolicy.WifiJoinLaunchMode.FOREGROUND_IMMEDIATE,
            CarWifiHealthPolicy.decideWifiJoinLaunchMode(
                forceImmediate = true,
                activityInForeground = false,
                previouslyConnectedSameConfig = false,
            ),
        )
        assertEquals(
            CarWifiHealthPolicy.WifiJoinLaunchMode.DEFER_TO_FOREGROUND_ALERT,
            CarWifiHealthPolicy.decideWifiJoinLaunchMode(
                forceImmediate = false,
                activityInForeground = false,
                previouslyConnectedSameConfig = false,
            ),
        )
        assertEquals(
            CarWifiHealthPolicy.WifiJoinLaunchMode.BACKGROUND_AUTO_RECONNECT_WITH_FALLBACK,
            CarWifiHealthPolicy.decideWifiJoinLaunchMode(
                forceImmediate = false,
                activityInForeground = false,
                previouslyConnectedSameConfig = true,
            ),
        )
    }
}
