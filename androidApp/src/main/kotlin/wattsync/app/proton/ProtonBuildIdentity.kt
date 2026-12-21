package wattsync.app.proton

import wattsync.app.BuildConfig
import wattsync.core.proton.ProtonIdentity

/**
 * The identity this build presents to Proton.
 *
 * Both parts come from the build itself: `versionName` is the version a user can read in the app, and the
 * commit is the one the APK was produced from. Neither is written by hand, because Proton's rule is that
 * the header identifies the application honestly and because a stale value is one support cannot use to
 * trace a report back to a build.
 *
 * It is an Android object rather than a `core` constant because `BuildConfig` is the only place the build
 * has anything honest to offer; `core` takes the two values as constructor arguments so a test can pin
 * them.
 */
object ProtonBuildIdentity {
    fun identity(): ProtonIdentity = ProtonIdentity(
        semver = BuildConfig.VERSION_NAME,
        buildSuffix = BuildConfig.GIT_COMMIT_SHORT,
    )
}
