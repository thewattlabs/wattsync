package wattsync.core.sync

import wattsync.core.paths.Paths

object ExclusionMatcher {

    fun isExcluded(path: String, patterns: List<String>): Boolean {
        if (patterns.isEmpty()) return false
        val normalized = try {
            Paths.normalize(path)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return patterns.any { pattern -> matches(normalized, pattern.trim()) }
    }

    private fun matches(path: String, pattern: String): Boolean {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return false

        val isDirPattern = trimmed.endsWith('/')
        val normalized = trimmed.trimEnd('/')
        if (normalized.isEmpty()) return false

        if (isDirPattern) {
            return path == normalized || path.startsWith("$normalized/")
        }

        if (normalized.startsWith("**/")) {
            val rest = normalized.removePrefix("**/")
            if (rest.endsWith("/**")) {
                val middle = rest.removeSuffix("/**")
                if (!middle.contains('/')) {
                    return path.split('/').any { it == middle } || matchGlob(path, normalized)
                }
            }
            return path == rest || path.endsWith("/$rest") || matchGlob(path, normalized)
        }

        if (normalized.endsWith("/**")) {
            val prefix = normalized.removeSuffix("/**")
            return path == prefix || path.startsWith("$prefix/")
        }

        if (!normalized.contains('/')) {
            val filename = path.substringAfterLast('/')
            return matchSegment(filename, normalized)
        }

        return matchGlob(path, normalized)
    }

    private fun matchGlob(path: String, pattern: String): Boolean {
        val pathSegments = path.split('/')
        val patternSegments = pattern.split('/')
        return matchSegments(pathSegments, patternSegments, 0, 0)
    }

    private fun matchSegments(
        path: List<String>,
        pattern: List<String>,
        pathIndex: Int,
        patternIndex: Int,
    ): Boolean {
        if (patternIndex == pattern.size) return pathIndex == path.size
        val pat = pattern[patternIndex]
        if (pat == "**") {
            for (skip in pathIndex..path.size) {
                if (matchSegments(path, pattern, skip, patternIndex + 1)) return true
            }
            return false
        }
        if (pathIndex == path.size) return false
        if (!matchSegment(path[pathIndex], pat)) return false
        return matchSegments(path, pattern, pathIndex + 1, patternIndex + 1)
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
