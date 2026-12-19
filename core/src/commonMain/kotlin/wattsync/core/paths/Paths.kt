package wattsync.core.paths

object Paths {
    fun normalize(path: String): String {
        if (path.isEmpty()) return ""
        val segments = path.split('/')
            .filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw IllegalArgumentException("path must not contain '..': $path")
        }
        return segments.joinToString("/")
    }

    fun join(vararg parts: String): String =
        parts.filter { it.isNotEmpty() }.joinToString("/") { normalize(it) }.let { normalize(it) }

    fun parent(path: String): String {
        val normalized = normalize(path)
        if (normalized.isEmpty()) return ""
        return normalized.substringBeforeLast('/', "")
    }

    fun name(path: String): String {
        val normalized = normalize(path)
        if (normalized.isEmpty()) return ""
        return normalized.substringAfterLast('/')
    }

    fun conflictPath(path: String, runId: String): String {
        val normalized = normalize(path)
        val parent = parent(normalized)
        val fileName = name(normalized)
        val dot = fileName.lastIndexOf('.')
        val conflictName = if (dot > 0) {
            fileName.substring(0, dot) + ".conflict-" + runId + fileName.substring(dot)
        } else {
            "$fileName.conflict-$runId"
        }
        return if (parent.isEmpty()) conflictName else "$parent/$conflictName"
    }

    fun percentEncodeSegment(segment: String): String {
        val out = StringBuilder()
        for (b in segment.encodeToByteArray()) {
            val c = b.toInt() and 0xff
            if (isUnreserved(c)) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(c.toString(16).uppercase().padStart(2, '0'))
            }
        }
        return out.toString()
    }

    fun percentDecode(value: String): String {
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val decoded = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (decoded != null) {
                    bytes.add(decoded.toByte())
                    i += 3
                    continue
                }
            }
            for (b in c.toString().encodeToByteArray()) {
                bytes.add(b)
            }
            i++
        }
        return bytes.toByteArray().decodeToString()
    }

    private fun isUnreserved(c: Int): Boolean =
        c in 'a'.code..'z'.code ||
            c in 'A'.code..'Z'.code ||
            c in '0'.code..'9'.code ||
            c == '-'.code ||
            c == '.'.code ||
            c == '_'.code ||
            c == '~'.code
}
