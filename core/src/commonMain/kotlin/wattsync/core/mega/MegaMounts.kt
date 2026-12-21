package wattsync.core.mega

/**
 * The path language for folders other MEGA accounts share into this one.
 *
 * The SDK keeps inbound shares out of the account's own tree — they are separate root nodes, listed
 * by `MegaApi::getInSharesList`, whose keys it has already unwrapped — so a path walk from the
 * account root can never reach them. Rather than give a pair a second notion of "root", they are
 * addressed through a reserved prefix: `in-shares/<owner>/<folder>`. Everything below that point is
 * an ordinary MEGA path, which is what lets the pair rules, the engines and
 * `BackendConformance` stay unchanged.
 *
 * The name is reserved: a folder of the account's own called `in-shares` is shadowed by the mounts
 * rather than merged with them, so one address never means two things. Mutations anywhere under the
 * prefix are refused by [MegaBackend] — writing into a stranger's folder is the one direction not to
 * offer, and a missing mount must not be created as a same-named folder in the account's own drive.
 */
object MegaMounts {

    const val PREFIX = "in-shares"

    /** A path under the prefix, split into the share it names and the rest of the path inside it. */
    data class Mounted(val owner: String, val name: String, val rest: String) {

        val address: String get() = MegaMounts.address(owner, name)
    }

    fun address(owner: String, name: String): String = "$PREFIX/$owner/$name"

    /**
     * Parses an already normalised path; `null` when it is not under the prefix or does not name
     * both an owner and a folder. An incomplete mount is not a mount: it stays an ordinary path that
     * simply does not exist, so a half-typed pair root reports "not found" instead of reads.
     */
    fun parse(path: String): Mounted? {
        val segments = path.split('/')
        if (segments.size < 3 || segments[0] != PREFIX) return null
        val owner = segments[1]
        val name = segments[2]
        if (owner.isEmpty() || name.isEmpty()) return null
        return Mounted(owner = owner, name = name, rest = segments.drop(3).joinToString("/"))
    }
}
