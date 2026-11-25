package com.devingo.app

import com.devingo.app.ui.DiffKind
import com.devingo.app.ui.computeDiffRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.2.4 sub-agent C — transcript performance contracts:
 * T3.2 DiffStatsCache correctness/hits, T3.3 cache reuse across rebuilds,
 * T3.4 same-length diff recomputation.
 */
class TranscriptPerfCTest {

    // ---- T3.2: line-stats counting ----------------------------------------

    @Test
    fun `lineStats counts multiset additions and removals`() {
        val stats = DiffStatsCache.stats("a\nb\nc", "a\nx\nc")
        assertEquals(1, stats.added)
        assertEquals(1, stats.removed)
        assertEquals(3, stats.oldLines)
        assertEquals(3, stats.newLines)
    }

    @Test
    fun `lineStats treats a null oldText as a pure creation`() {
        val stats = DiffStatsCache.stats(null, "one\ntwo")
        assertEquals(2, stats.added)
        assertEquals(0, stats.removed)
        assertEquals(0, stats.oldLines)
        assertEquals(2, stats.newLines)
    }

    @Test
    fun `lineStats counts duplicate lines as a multiset`() {
        // "x" appears twice in new but once in old — exactly one addition.
        val stats = DiffStatsCache.stats("x\ny", "x\nx\ny")
        assertEquals(1, stats.added)
        assertEquals(0, stats.removed)
    }

    @Test
    fun `buildTurns enriches ToolDiff line stat fields`() {
        val turns = buildTurns(
            listOf(
                ChatItem(1, Kind.User, "go"),
                ChatItem(
                    2, Kind.Tool, "edit",
                    diffs = listOf(ToolDiff("f.kt", "a\nb\nc", "a\nx\nc")),
                ),
            ),
        )
        val diff = turns.single().work.single().diffs.single()
        assertEquals(1, diff.added)
        assertEquals(1, diff.removed)
        assertEquals(3, diff.oldLines)
        assertEquals(3, diff.newLines)
    }

    // ---- T3.2/T3.3: the cache actually caches ------------------------------

    @Test
    fun `repeated stats reads hit the cache`() {
        val tag = "cache-hit-test"
        DiffStatsCache.stats("o-$tag", "n-$tag")
        val before = DiffStatsCache.computationCount.get()
        repeat(5) { DiffStatsCache.stats("o-$tag", "n-$tag") }
        assertEquals(before, DiffStatsCache.computationCount.get())
    }

    @Test
    fun `rebuild with only the last diff changed rescans one entry`() {
        // T3.3's pinned scenario: a long session rebuilds because the tail
        // grew — every unchanged diff must come back as a cache hit.
        val tag = "rebuild-${System.nanoTime()}"
        fun diffAt(i: Int, extra: String = "") =
            ToolDiff("f$i.kt", "old-$tag-$i", "new-$tag-$i$extra")

        val first = (0 until 200).map { diffAt(it) }
        // Prime the cache the way buildTurns does.
        first.forEach { DiffStatsCache.stats(it.oldText, it.newText) }
        val before = DiffStatsCache.computationCount.get()

        val second = first.dropLast(1) + diffAt(199, extra = "-v2")
        second.forEach { DiffStatsCache.stats(it.oldText, it.newText) }

        assertEquals(1, DiffStatsCache.computationCount.get() - before)
    }

    // ---- T3.4: same-length edits recompute ----------------------------------

    @Test
    fun `computeDiffRows reflects same-length content changes`() {
        // The pre-fix cache key was (path, lengths) — "line2" → "lineX" is a
        // same-length edit that used to serve the stale rows. The engine must
        // report the swap.
        val rows = computeDiffRows("line1\nline2\nline3", "line1\nlineX\nline3")
        assertTrue(rows.any { it.kind == DiffKind.DEL && it.text == "line2" })
        assertTrue(rows.any { it.kind == DiffKind.ADD && it.text == "lineX" })
    }

    @Test
    fun `computeDiffRows of identical inputs is stable`() {
        val a = computeDiffRows("p\nq", "p\nr")
        val b = computeDiffRows("p\nq", "p\nr")
        assertEquals(a, b)
    }
}
