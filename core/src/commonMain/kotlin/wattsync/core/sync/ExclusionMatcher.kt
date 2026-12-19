package wattsync.core.sync

import wattsync.core.paths.Paths

/**
 * Glob patterns for the per-pair exclusion list.
 *
 * The rules follow `.gitignore` so that a pattern means what a user expects:
 *
 * - a pattern without a slash matches a file or folder name at any depth, and a folder match also
 *   covers everything inside it (`cache` excludes `cache/`, `app/cache/` and `app/cache/x.bin`)
 * - a pattern with a slash is anchored to the pair root (`build/out` excludes `build/out`, not
 *   `src/build/out`)
 * - a leading slash anchors a single-segment pattern to the pair root (`/cache`)
 * - a trailing slash marks a folder pattern; `**` matches zero or more segments
 * - matching is case-sensitive, because the backends are (an SFTP server on Linux, a WebDAV server
 *   and a case-sensitive provider all distinguish `Cache` from `cache`)
 */
object ExclusionMatcher {

    fun isExcluded(path: String, patterns: List<String>): Boolean {
        if (patterns.isEmpty()) return false
        val normalized = try {
            Paths.normalize(path)
        } catch (e: IllegalArgumentException) {
            return false
        }
        if (normalized.isEmpty()) return false
        val segments = normalized.split('/')
        return patterns.any { pattern -> matches(segments, pattern.trim()) }
    }

    private fun matches(path: List<String>, pattern: String): Boolean {
        if (pattern.isEmpty()) return false
        val rooted = pattern.startsWith("/")
        val patternSegments = pattern.trim('/').split('/').filter { it.isNotEmpty() }
        if (patternSegments.isEmpty()) return false

        if (patternSegments.size == 1) {
            if (rooted) return matchSegment(path[0], patternSegments[0])
            return path.any { matchSegment(it, patternSegments[0]) }
        }

        return matchSegments(path, 0, patternSegments, 0, HashSet())
    }

    private fun matchSegments(
        path: List<String>,
        pathIndex: Int,
        pattern: List<String>,
        patternIndex: Int,
        failed: MutableSet<Long>,
    ): Boolean {
        if (patternIndex == pattern.size) return pathIndex == path.size
        val key = pathIndex.toLong() * (pattern.size + 1) + patternIndex
        if (key in failed) return false

        val pat = pattern[patternIndex]
        if (pat == "**") {
            for (skip in pathIndex..path.size) {
                if (matchSegments(path, skip, pattern, patternIndex + 1, failed)) return true
            }
            failed.add(key)
            return false
        }
        if (pathIndex == path.size) {
            failed.add(key)
            return false
        }
        if (!matchSegment(path[pathIndex], pat)) {
            failed.add(key)
            return false
        }
        if (!matchSegments(path, pathIndex + 1, pattern, patternIndex + 1, failed)) {
            failed.add(key)
            return false
        }
        return true
    }

    private fun matchSegment(value: String, pattern: String): Boolean {
        if (!pattern.contains('*') && !pattern.contains('?')) return value == pattern
        return matchSegmentRecursive(value, pattern, 0, 0)
    }

    private fun matchSegmentRecursive(value: String, pattern: String, vIndex: Int, pIndex: Int): Boolean {
        var vi = vIndex
        var pi = pIndex
        while (pi < pattern.length) {
            when (val pc = pattern[pi]) {
                '*' -> {
                    while (pi < pattern.length && pattern[pi] == '*') pi++
                    if (pi == pattern.length) return true
                    while (vi <= value.length) {
                        if (matchSegmentRecursive(value, pattern, vi, pi)) return true
                        vi++
                    }
                    return false
                }
                '?' -> {
                    if (vi >= value.length) return false
                    vi++
                    pi++
                }
                else -> {
                    if (vi >= value.length || value[vi] != pc) return false
                    vi++
                    pi++
                }
            }
        }
        return vi == value.length
    }
}
