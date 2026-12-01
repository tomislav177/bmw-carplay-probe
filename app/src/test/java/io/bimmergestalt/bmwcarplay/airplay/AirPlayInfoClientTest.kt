package io.bimmergestalt.bmwcarplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

class AirPlayInfoClientTest {

    @Test
    fun sortsIpv4CandidatesAheadOfIpv6WhilePreservingRelativeOrder() {
        val raw = listOf(
            AirPlayInfoClient.EndpointCandidate("fe80::f630:2ff:fefc:79a4", 7000, "mDNS IPv6"),
            AirPlayInfoClient.EndpointCandidate("172.16.222.49", 7000, "mDNS IPv4"),
            AirPlayInfoClient.EndpointCandidate("fe80::1", 7000, "Gateway IPv6"),
            AirPlayInfoClient.EndpointCandidate("172.16.222.1", 7000, "DHCP gateway IPv4"),
        )

        val sorted = AirPlayInfoClient.sortCandidatesIpv4First(raw)

        assertEquals(
            listOf("172.16.222.49", "172.16.222.1", "fe80::f630:2ff:fefc:79a4", "fe80::1"),
            sorted.map { it.host },
        )
    }
}
