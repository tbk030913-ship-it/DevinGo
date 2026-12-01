package com.devingo.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptModelTest {

    private fun item(
        id: Long,
        kind: Kind,
        transport: Boolean = false,
    ) = ChatItem(id, kind, "t$id", transport = transport)

    @Test
    fun `transport banners render below the work fold`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Agent),
                item(3, Kind.System, transport = true),
                item(4, Kind.Thought),
            ),
            running = false,
        )
        // Rows are bottom-up (reverseLayout): index 0 is the visual bottom.
        assertTrue(model.rows[0] is RowKind.Status)
        assertEquals(RowKind.Body(3, 1L), model.rows[1])
        assertEquals(RowKind.Work(1, live = false), model.rows[2])
        assertEquals(RowKind.Body(2, 1L), model.rows[3])
        assertEquals(RowKind.User(1), model.rows[4])
    }

    @Test
    fun `non-transport system lines stay inline`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Agent),
                item(3, Kind.System),
                item(4, Kind.Thought),
            ),
            running = false,
        )
        assertTrue(model.rows[0] is RowKind.Status)
        assertEquals(RowKind.Work(1, live = false), model.rows[1])
        assertEquals(RowKind.Body(3, 1L), model.rows[2])
        assertEquals(RowKind.Body(2, 1L), model.rows[3])
        assertEquals(RowKind.User(1), model.rows[4])
    }

    @Test
    fun `running detail carries the live turn's step count`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Thought),
                ChatItem(3, Kind.Tool, "读取文件", status = "in_progress"),
            ),
            running = true,
        )
        assertEquals("读取文件 · 2 步", model.runningDetail)
    }

    // ---- T4.1: activity detection -----------------------------------------

    @Test
    fun `isActiveTool covers pending and in_progress only`() {
        assertTrue(ChatItem(1, Kind.Tool, "t", status = "pending").isActiveTool())
        assertTrue(ChatItem(1, Kind.Tool, "t", status = "in_progress").isActiveTool())
        assertTrue(!ChatItem(1, Kind.Tool, "t", status = "completed").isActiveTool())
        assertTrue(!ChatItem(1, Kind.Tool, "t", status = "failed").isActiveTool())
        assertTrue(!ChatItem(1, Kind.Tool, "t", status = null).isActiveTool())
        assertTrue(!ChatItem(1, Kind.Thought, "t", status = "pending").isActiveTool())
    }

    @Test
    fun `runningDetail ignores stale in_progress tools of earlier turns`() {
        // T4.1's pinned case: an interrupted tool lingers in the PREVIOUS
        // turn while the live one only has a pending tool — the detail must
        // be the live turn's pending title, not the stale residue.
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                ChatItem(2, Kind.Tool, "陈旧工具", status = "in_progress"),
                item(3, Kind.User),
                ChatItem(4, Kind.Tool, "本轮工具", status = "pending"),
            ),
            running = true,
        )
        assertEquals("本轮工具 · 1 步", model.runningDetail)
    }

    @Test
    fun `runningDetail is null when the live turn has no activity yet`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                ChatItem(2, Kind.Tool, "陈旧工具", status = "in_progress"),
                item(3, Kind.User),
            ),
            running = true,
        )
        assertEquals(null, model.runningDetail)
    }

    @Test
    fun `runningDetail reads agent text as replying`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Thought),
                item(3, Kind.Agent),
            ),
            running = true,
        )
        assertEquals("回复中 · 1 步", model.runningDetail)
    }

    @Test
    fun `runningDetail reads a trailing thought as thinking`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Agent),
                item(3, Kind.Thought),
            ),
            running = true,
        )
        assertEquals("思考中 · 1 步", model.runningDetail)
    }

    @Test
    fun `runningDetail skips transport banners when reading the tail`() {
        // A reconnect banner landing mid-turn is not the turn's activity —
        // without the skip the label would blank exactly across a reconnect.
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Thought),
                item(3, Kind.System, transport = true),
            ),
            running = true,
        )
        assertEquals("思考中 · 1 步", model.runningDetail)
    }

    // ---- T3.8: replay-stable expansion keys --------------------------------

    @Test
    fun `turn stable keys survive regenerated item ids`() {
        // simulate a session/load replay: same texts, fresh ids.
        fun messages(base: Long) = listOf(
            ChatItem(base + 1, Kind.User, "先做个计划"),
            ChatItem(base + 2, Kind.Agent, "好的"),
            ChatItem(base + 3, Kind.User, "继续"),
            ChatItem(base + 4, Kind.Agent, "完成"),
        )
        val first = buildTurns(messages(0))
        val replayed = buildTurns(messages(100))
        assertEquals(first.map { it.stableKey }, replayed.map { it.stableKey })
        // …while the item-id keys did regenerate (the replay hazard is real).
        assertTrue(first.map { it.key } != replayed.map { it.key })
    }

    @Test
    fun `identical user texts key apart by occurrence ordinal`() {
        val turns = buildTurns(
            listOf(
                ChatItem(1, Kind.User, "继续"),
                item(2, Kind.Agent),
                ChatItem(3, Kind.User, "继续"),
                item(4, Kind.Agent),
            ),
        )
        assertEquals(2, turns.size)
        assertTrue(turns[0].stableKey != turns[1].stableKey)
        assertTrue(turns[0].stableKey.endsWith("#0"))
        assertTrue(turns[1].stableKey.endsWith("#1"))
    }

    @Test
    fun `turns without a user item fall back to the item key`() {
        val turns = buildTurns(listOf(item(7, Kind.System)))
        assertEquals("k7", turns.single().stableKey)
    }

    // ---- T3.2 / C4: turn diff stats precomputed ----------------------------

    @Test
    fun `turn diff stats merge repeat edits per file`() {
        val v0 = "a\nb\nc"
        val v1 = "a\nx\nc"
        val v2 = "a\ny\nc"
        val tool = ChatItem(
            2, Kind.Tool, "编辑",
            status = "completed",
            diffs = listOf(
                ToolDiff("f.kt", v0, v1),
                ToolDiff("f.kt", v1, v2),
            ),
        )
        val turn = buildTurns(listOf(item(1, Kind.User), tool)).single()
        // Net per-file merge (v0 → v2): one line swapped, once — gross
        // per-diff churn would read (2, 2).
        assertEquals(1 to 1, turn.diffStats)
        assertEquals(1, turn.filesChanged)
    }

    @Test
    fun `turn diff stats count distinct files`() {
        val tool = ChatItem(
            2, Kind.Tool, "编辑",
            status = "completed",
            diffs = listOf(
                ToolDiff("a.kt", null, "new\nfile"),
                ToolDiff("b.kt", "x\ny", "x"),
            ),
        )
        val turn = buildTurns(listOf(item(1, Kind.User), tool)).single()
        assertEquals(2, turn.filesChanged)
        // a.kt: 2 lines added; b.kt: 1 line removed.
        assertEquals(2 to 1, turn.diffStats)
    }

    @Test
    fun `turns without diffs have zeroed stats`() {
        val turn = buildTurns(listOf(item(1, Kind.User), item(2, Kind.Agent))).single()
        assertEquals(0 to 0, turn.diffStats)
        assertEquals(0, turn.filesChanged)
    }

    // ---- T4.2: the running turn expands into per-step rows -----------------

    @Test
    fun `running turn emits header plus steps and bodies in wire order`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Thought),
                item(3, Kind.Agent),
                ChatItem(4, Kind.Tool, "读取", status = "in_progress",
                    toolKind = "execute"),
                item(5, Kind.Agent),
            ),
            running = true,
        )
        // Bottom-up (index 0 = visual bottom): the live turn's section is
        // newest-first, header last (section top), user bubble above it.
        assertTrue(model.rows[0] is RowKind.Status)
        assertEquals(RowKind.Body(5, 1L), model.rows[1])
        assertEquals(RowKind.WorkStep(1, "s4", newest = true), model.rows[2])
        assertEquals(RowKind.Body(3, 1L), model.rows[3])
        assertEquals(RowKind.WorkStep(1, "s2", newest = false), model.rows[4])
        assertEquals(RowKind.WorkHeader(1), model.rows[5])
        assertEquals(RowKind.User(1), model.rows[6])
        // Emitted entries resolve against workEntryByKey.
        assertEquals(
            4L,
            (model.workEntryByKey.getValue("s4") as WorkEntry.Step).item.id,
        )
        assertEquals(
            2L,
            (model.workEntryByKey.getValue("s2") as WorkEntry.Step).item.id,
        )
        // A single WorkStep carries newest — the live preview/shimmer flag.
        assertEquals(
            1,
            model.rows.filterIsInstance<RowKind.WorkStep>().count { it.newest },
        )
    }

    @Test
    fun `settling the same turn folds back to a single work row`() {
        val messages = listOf(
            item(1, Kind.User),
            item(2, Kind.Thought),
            item(3, Kind.Agent),
        )
        val live = buildTranscriptModel(messages, running = true)
        assertTrue(live.rows.any { it is RowKind.WorkHeader })
        assertTrue(live.rows.any { it is RowKind.WorkStep })

        val settled = buildTranscriptModel(messages, running = false)
        assertTrue(settled.rows.none { it is RowKind.WorkHeader })
        assertTrue(settled.rows.none { it is RowKind.WorkStep })
        assertTrue(settled.rows.none { it is RowKind.WorkOlder })
        assertEquals(RowKind.Work(1, live = false), settled.rows[1])
        assertTrue(settled.workEntryByKey.isEmpty())
    }

    @Test
    fun `live step keys stay stable across rebuilds`() {
        val messages = listOf(
            item(1, Kind.User),
            item(2, Kind.Thought),
            ChatItem(3, Kind.Tool, "读取", status = "in_progress",
                toolKind = "read"),
            ChatItem(4, Kind.Tool, "读取", status = "pending",
                toolKind = "read"),
        )
        val first = buildTranscriptModel(messages, running = true)
        val second = buildTranscriptModel(messages, running = true)
        assertEquals(
            first.rows.filterIsInstance<RowKind.WorkStep>(),
            second.rows.filterIsInstance<RowKind.WorkStep>(),
        )
        // The two consecutive read tools grouped — anchored on the first
        // member's id; the thought stays its own step ahead of the group.
        assertEquals(
            listOf(
                RowKind.WorkStep(1, "g3", newest = true),
                RowKind.WorkStep(1, "s2", newest = false),
            ),
            first.rows.filterIsInstance<RowKind.WorkStep>(),
        )
    }

    @Test
    fun `read tools group only within an uninterrupted run`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                ChatItem(2, Kind.Tool, "a", status = "completed", toolKind = "read"),
                ChatItem(3, Kind.Tool, "b", status = "completed", toolKind = "read"),
                item(4, Kind.Agent),
                ChatItem(5, Kind.Tool, "c", status = "completed", toolKind = "read"),
                ChatItem(6, Kind.Tool, "d", status = "completed", toolKind = "read"),
            ),
            running = true,
        )
        assertEquals(RowKind.WorkStep(1, "g5", newest = true), model.rows[1])
        assertEquals(RowKind.Body(4, 1L), model.rows[2])
        assertEquals(RowKind.WorkStep(1, "g2", newest = false), model.rows[3])
        assertEquals(RowKind.WorkHeader(1), model.rows[4])
        assertEquals(
            2,
            (model.workEntryByKey.getValue("g5") as WorkEntry.ToolGroup)
                .items.size,
        )
    }

    @Test
    fun `steps past the live cap fold into one older row`() {
        val messages = buildList {
            add(item(1, Kind.User))
            for (i in 0 until 45) {
                add(
                    ChatItem(10 + i.toLong(), Kind.Tool, "t$i",
                        status = "completed", toolKind = "execute"),
                )
            }
        }
        val model = buildTranscriptModel(messages, running = true)
        assertEquals(
            LIVE_STEP_CAP,
            model.rows.count { it is RowKind.WorkStep },
        )
        val older = model.rows.filterIsInstance<RowKind.WorkOlder>().single()
        assertEquals(5, older.hidden)
        // The fold line sits right above the newest visible steps (a
        // higher index in the reversed list) and below the header.
        val lastStep = model.rows.indexOfLast { it is RowKind.WorkStep }
        assertEquals(lastStep + 1, model.rows.indexOf(older))
        assertEquals(
            RowKind.WorkHeader(1),
            model.rows[model.rows.indexOf(older) + 1],
        )
        assertEquals(LIVE_STEP_CAP, model.workEntryByKey.size)
    }

    @Test
    fun `showAllLiveSteps lifts the live cap`() {
        val messages = buildList {
            add(item(1, Kind.User))
            for (i in 0 until 45) {
                add(
                    ChatItem(10 + i.toLong(), Kind.Tool, "t$i",
                        status = "completed", toolKind = "execute"),
                )
            }
        }
        val model = buildTranscriptModel(
            messages, running = true, showAllLiveSteps = setOf(1),
        )
        assertEquals(45, model.rows.count { it is RowKind.WorkStep })
        assertTrue(model.rows.none { it is RowKind.WorkOlder })
        // The oldest step is still emitted — right under the header.
        assertEquals(
            RowKind.WorkStep(1, "s10", newest = false),
            model.rows[model.rows.indexOfFirst { it is RowKind.WorkHeader } - 1],
        )
    }

    @Test
    fun `collapsed live turn keeps the compact work row`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Thought),
                item(3, Kind.Agent),
            ),
            running = true,
            collapsedLiveTurns = setOf(1),
        )
        assertTrue(model.rows.none { it is RowKind.WorkHeader })
        assertTrue(model.rows.none { it is RowKind.WorkStep })
        assertEquals(RowKind.Work(1, live = true), model.rows[1])
        assertEquals(RowKind.Body(3, 1L), model.rows[2])
    }

    @Test
    fun `live turn transport banners stay at the bottom edge`() {
        val model = buildTranscriptModel(
            listOf(
                item(1, Kind.User),
                item(2, Kind.Thought),
                item(3, Kind.System, transport = true),
                item(4, Kind.Agent),
            ),
            running = true,
        )
        assertTrue(model.rows[0] is RowKind.Status)
        assertEquals(RowKind.Body(3, 1L), model.rows[1])
        assertEquals(RowKind.Body(4, 1L), model.rows[2])
        assertEquals(RowKind.WorkStep(1, "s2", newest = true), model.rows[3])
        assertEquals(RowKind.WorkHeader(1), model.rows[4])
    }

    @Test
    fun `create then edit in one turn merges as net creation`() {
        // A file written then immediately patched is still a creation —
        // the merged oldText must stay null, not adopt the second edit's
        // oldText (the pre-fix elvis bug).
        val tool = ChatItem(
            2, Kind.Tool, "编辑",
            status = "completed",
            diffs = listOf(
                ToolDiff("new.kt", null, "v1-line1\nv1-line2"),
                ToolDiff("new.kt", "v1-line1\nv1-line2", "v2-line1\nv1-line2"),
            ),
        )
        val model = buildTranscriptModel(
            listOf(item(1, Kind.User), tool),
            running = false,
        )
        val merged = model.diffs.byTurn.values.single().single()
        assertEquals(null, merged.oldText)
        assertEquals("v2-line1\nv1-line2", merged.newText)
        assertEquals(2, merged.additions)
        assertEquals(0, merged.deletions)
    }
}
