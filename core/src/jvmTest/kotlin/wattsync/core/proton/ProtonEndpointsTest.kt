package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Where a Proton request is allowed to go, and what Proton's own base URLs are. */
class ProtonEndpointsTest {

    @Test
    fun theOnlyEndpointsAreProtonsOwnHosts() {
        for (url in ProtonEndpoints.ALL) {
            assertTrue(url.startsWith("https://"), "not TLS: $url")
            assertTrue(url.endsWith(".proton.me/api") || url.endsWith(".proton.me/"), "not a Proton host: $url")
            assertTrue(ProtonEndpoints.isOfficial(url), "not recognised as official: $url")
        }
        assertEquals(2, ProtonEndpoints.ALL.size)
    }

    @Test
    fun aLookalikeHostIsNotTheOfficialHost() {
        val lookalikes = listOf(
            "https://mail.proton.me.evil.example/api",
            "https://proton.me/api",
            "https://mail.proton.m/api",
            "http://mail.proton.me/api",
            "https://mail.proton.me@evil.example/api",
            "https://mail.proton.me:8443/api",
            "https://127.0.0.1:8080/api",
            "api.proton.me",
            "",
        )

        for (url in lookalikes) {
            assertFalse(ProtonEndpoints.isOfficial(url), "accepted $url")
        }
    }

    @Test
    fun theMailHostIsNotTheDriveHost() {
        assertTrue(ProtonEndpoints.isOfficial(ProtonEndpoints.MAIL))
        assertTrue(ProtonEndpoints.isOfficial(ProtonEndpoints.DRIVE))
        assertFalse(ProtonEndpoints.MAIL == ProtonEndpoints.DRIVE)
    }
}
