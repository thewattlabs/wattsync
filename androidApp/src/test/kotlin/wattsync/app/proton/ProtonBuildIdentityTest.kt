package wattsync.app.proton

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The identity a real build produces, checked against Proton's literal grammar.
 *
 * The values are the ones `BuildConfig` actually holds for this build — the version name a user reads and
 * the commit the APK was built from — because a test that passes its own version and hash measures the
 * grammar and not the build.
 */
class ProtonBuildIdentityTest {

    private val identity = ProtonBuildIdentity.identity()

    @Test
    fun theBuildsIdentityIsInProtonsGrammar() {
        val header = identity.appVersion()

        assertTrue(
            Regex("^external-drive-[a-z_]+@\\d+\\.\\d+\\.\\d+(-stable|-beta|-alpha)?(\\+[0-9a-z]+)?$")
                .matches(header),
            "not in Proton's grammar: $header",
        )
        assertTrue(header.startsWith("external-drive-wattsync@"), header)
        assertTrue(header.endsWith("-stable+${identity.buildSuffix}"), header)
    }

    @Test
    fun theVersionComesFromTheBuildsVersionName() {
        assertEquals(wattsync.app.BuildConfig.VERSION_NAME, identity.semver)
    }

    @Test
    fun theCommitComesFromTheBuildItself() {
        assertEquals(wattsync.app.BuildConfig.GIT_COMMIT_SHORT, identity.buildSuffix)
        assertTrue(identity.buildSuffix!!.isNotEmpty())
    }
}
