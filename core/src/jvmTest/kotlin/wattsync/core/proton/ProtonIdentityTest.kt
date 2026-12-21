package wattsync.core.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The header Proton asks for, in the grammar Proton documents it in. */
class ProtonIdentityTest {

    private val grammar = Regex(ProtonIdentity.GRAMMAR)

    @Test
    fun aShippingBuildsHeaderIsInProtonsGrammar() {
        val identity = ProtonIdentity(semver = "1.2.3", buildSuffix = "abc123f")

        val header = identity.appVersion()

        assertEquals("external-drive-wattsync@1.2.3-stable+abc123f", header)
        assertTrue(grammar.matches(header), "not in Proton's grammar: $header")
    }

    @Test
    fun everyChannelAndAnAbsentOneAreInTheGrammar() {
        val suffixes = listOf(null, "abc123f")
        val headers = ProtonIdentity.Channel.entries.flatMap { channel ->
            suffixes.map { suffix ->
                ProtonIdentity(semver = "0.1.0", channel = channel, buildSuffix = suffix).appVersion()
            }
        } + suffixes.map { ProtonIdentity(semver = "0.1.0", channel = null, buildSuffix = it).appVersion() }

        assertTrue(
            headers.all { grammar.matches(it) },
            "outside Proton's grammar: ${headers.filterNot { grammar.matches(it) }}",
        )
        assertTrue(headers.contains("external-drive-wattsync@0.1.0+abc123f"))
        assertTrue(headers.contains("external-drive-wattsync@0.1.0-alpha"))
        assertTrue(headers.contains("external-drive-wattsync@0.1.0-alpha+abc123f"))
        assertTrue(headers.contains("external-drive-wattsync@0.1.0-stable"))
    }

    @Test
    fun theNameAllowsOnlyLowercaseLettersAndUnderscores() {
        assertFailsWith<IllegalArgumentException> { ProtonIdentity(name = "wattsyncApp", semver = "1.0.0") }
        assertFailsWith<IllegalArgumentException> { ProtonIdentity(name = "wattsync-app", semver = "1.0.0") }
        assertFailsWith<IllegalArgumentException> { ProtonIdentity(name = "", semver = "1.0.0") }

        assertEquals(
            "external-drive-watt_sync@1.0.0-stable",
            ProtonIdentity(name = "watt_sync", semver = "1.0.0").appVersion(),
        )
    }

    @Test
    fun theVersionIsThreeNumbersAndNothingElse() {
        for (version in listOf("1.0", "1", "1.0.0.0", "v1.0.0", "1.0.0-alpha", "")) {
            assertFailsWith<IllegalArgumentException>("accepted $version") {
                ProtonIdentity(semver = version)
            }
        }
        assertEquals("external-drive-wattsync@10.20.30-stable", ProtonIdentity(semver = "10.20.30").appVersion())
    }

    @Test
    fun theBuildSuffixCarriesNoSeparatorsAndNoUppercase() {
        for (suffix in listOf("abc-123", "ABC123", "abc.123", "abc 123")) {
            assertFailsWith<IllegalArgumentException>("accepted $suffix") {
                ProtonIdentity(semver = "1.0.0", buildSuffix = suffix)
            }
        }
        assertEquals(
            "external-drive-wattsync@1.0.0-beta+0123abcd",
            ProtonIdentity(semver = "1.0.0", channel = ProtonIdentity.Channel.BETA, buildSuffix = "0123abcd")
                .appVersion(),
        )
    }

    @Test
    fun theValueNeverClaimsToBeAProtonFirstPartyClient() {
        val header = ProtonIdentity(semver = "1.0.0").appVersion()

        assertTrue(header.startsWith(ProtonIdentity.PREFIX), header)
        assertEquals("external-drive-wattsync@1.0.0-stable", header)
        for (firstParty in listOf("android-drive@", "web-drive@", "ios-drive@")) {
            assertFalse(header.startsWith(firstParty))
        }
    }
}
