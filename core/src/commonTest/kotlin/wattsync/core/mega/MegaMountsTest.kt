package wattsync.core.mega

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MegaMountsTest {

    @Test
    fun aShareRootIsOwnerAndFolder() {
        val mounted = MegaMounts.parse("in-shares/alice@example.com/Photos")

        assertEquals("alice@example.com", mounted?.owner)
        assertEquals("Photos", mounted?.name)
        assertEquals("", mounted?.rest)
        assertEquals("in-shares/alice@example.com/Photos", mounted?.address)
    }

    @Test
    fun aPathInsideTheShareKeepsTheRest() {
        assertEquals("2024/cat.jpg", MegaMounts.parse("in-shares/alice@example.com/Photos/2024/cat.jpg")?.rest)
    }

    @Test
    fun theAddressRoundTrips() {
        val address = MegaMounts.address("bob@example.com", "Taxes")

        assertEquals("in-shares/bob@example.com/Taxes", address)
        assertEquals("bob@example.com", MegaMounts.parse(address)?.owner)
    }

    @Test
    fun ordinaryPathsAreNotMounts() {
        assertNull(MegaMounts.parse(""))
        assertNull(MegaMounts.parse("Photos"))
        assertNull(MegaMounts.parse("Photos/cat.jpg"))
        assertNull(MegaMounts.parse("mine/in-shares/alice/Photos"))
    }

    @Test
    fun anIncompleteMountIsNotAMount() {
        assertNull(MegaMounts.parse(MegaMounts.PREFIX))
        assertNull(MegaMounts.parse("in-shares/alice@example.com"))
        assertNull(MegaMounts.parse("in-shares//Photos"))
    }
}
