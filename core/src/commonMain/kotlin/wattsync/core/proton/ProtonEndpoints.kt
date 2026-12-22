package wattsync.core.proton

/**
 * The only places a Proton request may go.
 *
 * Proton's rule is that every request goes to an official Proton domain, and that a client may not
 * modify or proxy an endpoint. A base URL taken as a constructor parameter is exactly the seam through
 * which a mirror or a proxy appears, so the two hosts live here and the clients that take a base URL
 * take it `internal`: a test in this module can point at a loopback server, and nothing outside the
 * module can point anywhere at all.
 *
 * Auth and the Core API are answered by the mail host and Drive's own API by the drive host — the Drive
 * SDK's own default is the latter, and pointing Drive's traffic at `mail.proton.me` would be a different
 * mistake than a proxy, but a mistake either way.
 */
object ProtonEndpoints {

    /** `/auth` and the Core API: keys, salts, addresses, public keys. */
    const val MAIL: String = "https://mail.proton.me/api"

    /**
     * Drive's API, as the Drive SDK's own client defaults to it.
     *
     * Proton also serves Drive's web API at `https://drive.proton.me/api`; both hosts are Proton's, and
     * [isOfficial] accepts either, but this constant holds the one the SDK this app embeds was published
     * with rather than a value inferred from the other.
     */
    const val DRIVE: String = "https://drive-api.proton.me/"

    /**
     * Drive's API root: the host above, with the API segment every Drive path hangs off.
     *
     * [DRIVE] is a host and this is an address, and a client that appends `drive/shares` to a host gets a 404 from
     * Proton's web front end rather than from the API. Kept beside the host so both are named in one place.
     */
    const val DRIVE_API: String = "https://drive-api.proton.me/api"

    /** Both official base URLs, for a test that has to enumerate them. */
    val ALL: List<String> = listOf(MAIL, DRIVE)

    /**
     * Whether [url] is one of the official endpoints, by host.
     *
     * Compared by host rather than by prefix, because `https://mail.proton.me.evil.example/api` starts with
     * the official string and is not the official host; over TLS only, because Proton's endpoints are
     * nothing but that; and with no user info and no port, because neither appears in an official URL and
     * both are ways to mean a different destination while looking like the right one.
     */
    fun isOfficial(url: String): Boolean {
        if (!url.startsWith(HTTPS)) return false
        val authority = url.removePrefix(HTTPS).substringBefore('/')
        if (authority.isEmpty() || authority.contains('@') || authority.contains(':')) return false
        return authority.lowercase() in OFFICIAL_HOSTS
    }

    private const val HTTPS = "https://"

    private val OFFICIAL_HOSTS = setOf("mail.proton.me", "drive.proton.me", "drive-api.proton.me")
}
