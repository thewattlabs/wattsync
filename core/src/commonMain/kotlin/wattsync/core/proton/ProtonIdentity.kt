package wattsync.core.proton

/**
 * Who this app says it is, in the header Proton asks every third-party client to send.
 *
 * Proton's rule is that `x-pm-appversion` identifies the application *honestly*: two things follow from
 * that word. The value is not decorative — Proton can block a version that ships a serious bug, and a
 * value support cannot trace back to a build is worse than none — so it is assembled from the real
 * version name and the commit the build came from, never a hand-written constant. And the shape is
 * Proton's, not ours: `external-drive-<name>@<major>.<minor>.<patch>[-<channel>][+<suffix>]`, where
 * `external` is the part that says this is not a Proton first-party client. Claiming
 * `android-drive@…` or `web-drive@…` is the one thing Proton explicitly forbids, and a blocked header
 * is a blocked app.
 *
 * The grammar is enforced on construction rather than in a test of a string somewhere else: a name with
 * an uppercase letter or a hyphen would silently produce a header Proton's own regex rejects.
 */
data class ProtonIdentity(
    val name: String = DEFAULT_NAME,
    val semver: String,
    val channel: Channel? = Channel.STABLE,
    val buildSuffix: String? = null,
) {
    init {
        require(NAME.matches(name)) {
            "the application name in x-pm-appversion allows lowercase letters and underscores only: $name"
        }
        require(SEMVER.matches(semver)) {
            "the version in x-pm-appversion must be major.minor.patch: $semver"
        }
        buildSuffix?.let { suffix ->
            require(SUFFIX.matches(suffix)) {
                "the build suffix in x-pm-appversion allows lowercase letters and digits only: $suffix"
            }
        }
    }

    /** The header value, as Proton's grammar documents it. */
    fun appVersion(): String = buildString {
        append(PREFIX)
        append(name)
        append('@')
        append(semver)
        channel?.let {
            append('-')
            append(it.label)
        }
        buildSuffix?.let {
            append('+')
            append(it)
        }
    }

    /** The release channel of a build, which Proton documents as part of the version. */
    enum class Channel(val label: String) {
        STABLE("stable"),
        BETA("beta"),
        ALPHA("alpha"),
    }

    companion object {
        /** Proton's own prefix for a third-party (not first-party) client. */
        const val PREFIX: String = "external-drive-"

        const val DEFAULT_NAME: String = "wattsync"

        /** Proton's documented grammar, kept here so a test can assert against the literal text. */
        const val GRAMMAR: String =
            "^external-drive-[a-z_]+@\\d+\\.\\d+\\.\\d+(-stable|-beta|-alpha)?(\\+[0-9a-z]+)?$"

        private val NAME = Regex("^[a-z_]+$")
        private val SEMVER = Regex("^\\d+\\.\\d+\\.\\d+$")
        private val SUFFIX = Regex("^[0-9a-z]+$")
    }
}

/** The header Proton asks for, in one place so no call site has to spell it. */
const val PROTON_APP_VERSION_HEADER: String = "x-pm-appversion"
