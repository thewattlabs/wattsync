package wattsync.app

import kotlin.test.Test
import kotlin.test.assertEquals
import wattsync.core.model.BackendType

/**
 * Pins the type-to-construction table in [BackendFactory].
 *
 * The mapping is a `when` over an enum, so a missing type is a compile error already; what a
 * compiler cannot catch is two types that share one branch after a copy-paste, which silently builds
 * the wrong backend for one of them.
 */
class BackendKindTest {

    @Test
    fun everyBackendTypeHasItsOwnConstructionPath() {
        val kinds = BackendType.entries.map { backendKindFor(it) }

        assertEquals(
            BackendType.entries.size,
            kinds.toSet().size,
            "two backend types share a construction path, so one of them builds the wrong backend: $kinds",
        )
    }

    @Test
    fun theMappingIsTheOneTheAppImplements() {
        assertEquals(BackendKind.SAF, backendKindFor(BackendType.LOCAL))
        assertEquals(BackendKind.WEBDAV, backendKindFor(BackendType.WEBDAV))
        assertEquals(BackendKind.FILEN, backendKindFor(BackendType.FILEN_IO))
        assertEquals(BackendKind.SFTP, backendKindFor(BackendType.SFTP))
        assertEquals(BackendKind.SMB, backendKindFor(BackendType.SMB))
        assertEquals(BackendKind.MEGA, backendKindFor(BackendType.MEGA_IO))
        assertEquals(BackendKind.PROTON, backendKindFor(BackendType.PROTON_DRIVE))
    }
}
