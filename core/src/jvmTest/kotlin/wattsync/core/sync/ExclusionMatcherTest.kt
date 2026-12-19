package wattsync.core.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExclusionMatcherTest {

    @Test
    fun emptyPatternsMatchNothing() {
        assertFalse(ExclusionMatcher.isExcluded("file.txt", emptyList()))
    }

    @Test
    fun exactMatch() {
        assertTrue(ExclusionMatcher.isExcluded("file.txt", listOf("file.txt")))
        assertFalse(ExclusionMatcher.isExcluded("other.txt", listOf("file.txt")))
    }

    @Test
    fun exactPathMatch() {
        assertTrue(ExclusionMatcher.isExcluded("sub/file.txt", listOf("sub/file.txt")))
        assertFalse(ExclusionMatcher.isExcluded("sub/other.txt", listOf("sub/file.txt")))
        assertFalse(ExclusionMatcher.isExcluded("file.txt", listOf("sub/file.txt")))
    }

    @Test
    fun starMatchesWithinSegment() {
        assertTrue(ExclusionMatcher.isExcluded("file.tmp", listOf("*.tmp")))
        assertTrue(ExclusionMatcher.isExcluded("sub/file.tmp", listOf("*.tmp")))
        assertFalse(ExclusionMatcher.isExcluded("file.txt", listOf("*.tmp")))
    }

    @Test
    fun questionMarkMatchesSingleChar() {
        assertTrue(ExclusionMatcher.isExcluded("file1.txt", listOf("file?.txt")))
        assertFalse(ExclusionMatcher.isExcluded("file10.txt", listOf("file?.txt")))
        assertFalse(ExclusionMatcher.isExcluded("file.txt", listOf("file?.txt")))
    }

    @Test
    fun doubleStarMatchesAcrossSegments() {
        assertTrue(ExclusionMatcher.isExcluded("a/b/c.txt", listOf("**/c.txt")))
        assertTrue(ExclusionMatcher.isExcluded("c.txt", listOf("**/c.txt")))
        assertTrue(ExclusionMatcher.isExcluded("a/b/c/d.txt", listOf("a/**/d.txt")))
    }

    @Test
    fun directoryPrefixPattern() {
        assertTrue(ExclusionMatcher.isExcluded("build/output.txt", listOf("build/**")))
        assertTrue(ExclusionMatcher.isExcluded("build", listOf("build/**")))
        assertTrue(ExclusionMatcher.isExcluded("build/sub/deep.txt", listOf("build/**")))
        assertFalse(ExclusionMatcher.isExcluded("src/build.txt", listOf("build/**")))
    }

    @Test
    fun cacheDirectoryAnywhere() {
        assertTrue(ExclusionMatcher.isExcluded("app/cache/data.bin", listOf("**/cache/**")))
        assertTrue(ExclusionMatcher.isExcluded("cache/data.bin", listOf("**/cache/**")))
    }

    @Test
    fun multiplePatterns() {
        val patterns = listOf("*.tmp", "build/**", "**/.git/**")
        assertTrue(ExclusionMatcher.isExcluded("file.tmp", patterns))
        assertTrue(ExclusionMatcher.isExcluded("build/output.txt", patterns))
        assertTrue(ExclusionMatcher.isExcluded("sub/.git/config", patterns))
        assertFalse(ExclusionMatcher.isExcluded("src/main.kt", patterns))
    }

    @Test
    fun blankPatternsAreIgnored() {
        assertFalse(ExclusionMatcher.isExcluded("file.txt", listOf("", "  ")))
    }

    @Test
    fun trailingSlashIsStripped() {
        assertTrue(ExclusionMatcher.isExcluded("build/output.txt", listOf("build/")))
    }

    @Test
    fun aFolderNameAtAnyDepthExcludesItsContents() {
        assertTrue(ExclusionMatcher.isExcluded("cache/data.bin", listOf("cache")))
        assertTrue(ExclusionMatcher.isExcluded("app/cache/data.bin", listOf("cache")))
        assertTrue(ExclusionMatcher.isExcluded("app/cache/deep/data.bin", listOf("cache")))
        assertFalse(ExclusionMatcher.isExcluded("app/cachex/data.bin", listOf("cache")))
        assertFalse(ExclusionMatcher.isExcluded("data.bin", listOf("cache")))
    }

    @Test
    fun aTrailingSlashFolderPatternMatchesAtAnyDepth() {
        assertTrue(ExclusionMatcher.isExcluded("build/output.txt", listOf("build/")))
        assertTrue(ExclusionMatcher.isExcluded("sub/build/output.txt", listOf("build/")))
    }

    @Test
    fun aLeadingSlashAnchorsThePatternToTheRoot() {
        assertTrue(ExclusionMatcher.isExcluded("build/output.txt", listOf("/build/**")))
        assertTrue(ExclusionMatcher.isExcluded("cache", listOf("/cache")))
        assertFalse(ExclusionMatcher.isExcluded("sub/build/output.txt", listOf("/build/**")))
        assertFalse(ExclusionMatcher.isExcluded("sub/cache", listOf("/cache")))
    }

    @Test
    fun aPatternWithASlashIsAnchoredToTheRoot() {
        assertTrue(ExclusionMatcher.isExcluded("build/out.txt", listOf("build/out.txt")))
        assertFalse(ExclusionMatcher.isExcluded("sub/build/out.txt", listOf("build/out.txt")))
    }

    @Test
    fun matchingIsCaseSensitive() {
        assertFalse(ExclusionMatcher.isExcluded("file.tmp", listOf("*.TMP")))
        assertFalse(ExclusionMatcher.isExcluded("Cache/data.bin", listOf("cache")))
    }

    @Test
    fun globMatchingStaysFastOnHostilePatterns() {
        val path = (1..40).joinToString("/") { "segment$it" }
        val pattern = (1..30).joinToString("/") { "**" } + "/missing"
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        assertFalse(ExclusionMatcher.isExcluded(path, listOf(pattern)))
        assertTrue(started.elapsedNow() < kotlin.time.Duration.parse("2s"))
    }

    @Test
    fun aPathThatCannotBeNormalisedIsNotExcluded() {
        assertFalse(ExclusionMatcher.isExcluded("../outside", listOf("**")))
    }
}
