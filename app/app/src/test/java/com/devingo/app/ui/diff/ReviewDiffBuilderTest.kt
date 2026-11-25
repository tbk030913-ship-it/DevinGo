package com.devingo.app.ui.diff

import com.devingo.app.ToolDiff
import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewDiffBuilderTest {

    @Test
    fun `create then edit same path remains a net creation`() {
        val files = buildReviewFilesFromToolDiffs(
            listOf(
                ToolDiff(path = "src/new.txt", oldText = null, newText = "one\n"),
                ToolDiff(path = "src/new.txt", oldText = "one\n", newText = "one\ntwo\n"),
            ),
        )

        assertEquals(1, files.size)
        val file = files.single()
        assertEquals("new", file.changeType)
        assertEquals(2, file.additions)
        assertEquals(0, file.deletions)
    }
}
