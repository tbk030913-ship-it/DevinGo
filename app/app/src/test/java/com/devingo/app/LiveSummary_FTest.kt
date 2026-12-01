package com.devingo.app

import com.devingo.app.acp.PlanEntry
import com.devingo.app.notification.SessionStatus
import com.devingo.app.notification.activityRows
import com.devingo.app.notification.aggregateActivity
import com.devingo.app.notification.activityLineKey
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * T6.3/T6.6/T6.7: the LiveSummary fold (C7), the aggregate row meta, and
 * the per-card volatile throttle — pure/transcript-level, no service needed.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LiveSummary_FTest {

    private fun tool(id: Long, text: String, status: String) = ChatItem(
        id = id, kind = Kind.Tool, text = text, status = status,
    )

    @Test
    fun `active tool drives action and work rows drive steps`() {
        val model = buildTranscriptModel(
            listOf(
                ChatItem(id = 1, kind = Kind.User, text = "go"),
                tool(2, "读取 main.kt", "completed"),
                tool(3, "编辑 App.kt", "in_progress"),
            ),
            running = true,
        )
        val s = liveSummaryOf(model, queued = 2)
        assertEquals("编辑 App.kt", s.action)
        assertEquals(2, s.steps)
        assertEquals(2, s.queued)
    }

    @Test
    fun `thought tail reads as 思考中 and agent tail as 回复中`() {
        val thinking = buildTranscriptModel(
            listOf(
                ChatItem(id = 1, kind = Kind.User, text = "go"),
                ChatItem(id = 2, kind = Kind.Thought, text = "hmm"),
            ),
            running = true,
        )
        assertEquals("思考中", liveSummaryOf(thinking, 0).action)

        val replying = buildTranscriptModel(
            listOf(
                ChatItem(id = 1, kind = Kind.User, text = "go"),
                ChatItem(id = 2, kind = Kind.Agent, text = "回答"),
            ),
            running = true,
        )
        assertEquals("回复中", liveSummaryOf(replying, 0).action)
    }

    @Test
    fun `plan progress comes off the last plan item`() {
        val model = buildTranscriptModel(
            listOf(
                ChatItem(id = 1, kind = Kind.User, text = "go"),
                ChatItem(
                    id = 2, kind = Kind.Plan, text = "plan",
                    planEntries = listOf(
                        PlanEntry("第一步", status = "completed"),
                        PlanEntry("第二步", status = "in_progress"),
                        PlanEntry("第三步", status = "pending"),
                    ),
                ),
            ),
            running = true,
        )
        val s = liveSummaryOf(model, 0)
        assertEquals(3, s.planTotal)
        assertEquals(1, s.planDone)
        assertEquals("第二步", s.planCurrent)
    }

    @Test
    fun `last error feeds the Failed card reason`() {
        val model = buildTranscriptModel(
            listOf(
                ChatItem(id = 1, kind = Kind.User, text = "go"),
                ChatItem(id = 2, kind = Kind.Error, text = "第一行\n第二行"),
            ),
            running = false,
        )
        assertEquals("第一行", liveSummaryOf(model, 0).errorSummary)
    }

    @Test
    fun `working status maps the summary onto the card fields`() {
        val status = deriveLiveStatus(
            ui = UiState(sessionId = "s1", sessionTitle = "demo", running = true),
            runningDetail = null,
            summary = LiveSummary(
                action = "编辑 App.kt", steps = 3,
                filesChanged = 2, added = 10, removed = 4,
                planDone = 3, planTotal = 7, queued = 1,
            ),
            pendingPermission = null,
            pendingElicitation = null,
            turnStartedAtMillis = 1000L,
        )
        assertEquals(LiveStatus.State.Working, status.state)
        assertEquals("编辑 App.kt", status.detail)
        assertEquals(3, status.steps)
        assertEquals(2, status.filesChanged)
        assertEquals(10, status.added)
        assertEquals(4, status.removed)
        assertEquals("3/7", "${status.planDone}/${status.planTotal}")
        assertEquals(1, status.queued)
    }

    @Test
    fun `done detail carries elapsed and diff while failed carries the error`() {
        val summary = LiveSummary(filesChanged = 3, added = 12, removed = 5)
        val done = deriveLiveStatus(
            ui = UiState(sessionId = "s1", sessionTitle = "demo"),
            runningDetail = null,
            summary = summary,
            pendingPermission = null,
            pendingElicitation = null,
            turnStartedAtMillis = 0L,
            finished = LiveStatus.State.Done,
            finishedElapsedMs = 65_000,
        )
        assertEquals("已完成 · 用时 1:05 · 3 个文件 +12 −5", done.detail)

        val failed = deriveLiveStatus(
            ui = UiState(sessionId = "s1", sessionTitle = "demo"),
            runningDetail = null,
            summary = LiveSummary(errorSummary = "配额耗尽"),
            pendingPermission = null,
            pendingElicitation = null,
            turnStartedAtMillis = 0L,
            finished = LiveStatus.State.Failed,
        )
        assertEquals("失败：配额耗尽", failed.detail)
    }

    private fun sessionStatus(
        id: String,
        status: LiveStatus,
    ) = id to SessionStatus(status = status, project = "proj")

    @Test
    fun `aggregate rows carry action steps and plan in the meta field`() {
        val working = LiveStatus(
            state = LiveStatus.State.Working, title = "alpha", detail = "x",
            startedAtMillis = 1L, sessionId = "a",
            action = "编辑 App.kt", steps = 2, planDone = 1, planTotal = 4,
        )
        val done = LiveStatus(
            state = LiveStatus.State.Done, title = "beta", detail = "已完成",
            startedAtMillis = 1L, sessionId = "b",
            filesChanged = 2, added = 8, removed = 3,
        )
        val snap = aggregateActivity(
            statuses = mapOf(
                sessionStatus("a", working),
                sessionStatus("b", done),
            ),
            currentSessionId = "a",
            pendingCount = 0,
        )
        val line0 = snap.extras[activityLineKey(0)]!!.split('\t', limit = 4)
        val line1 = snap.extras[activityLineKey(1)]!!.split('\t', limit = 4)
        assertEquals(4, line0.size)
        assertEquals("编辑 App.kt · 第 2 步 · 1/4", line0[3])
        assertEquals("2 个文件 +8 −3", line1[3])
    }

    @Test
    fun `legacy three-field activity lines still parse`() {
        val rows = activityRows(mapOf(activityLineKey(0) to "[工作中]\tt\tproj"))
        assertEquals(1, rows.size)
        assertEquals("", rows[0].meta)
    }

    // ---- T6.7 throttle ----------------------------------------------------

    private fun statusOf(
        state: LiveStatus.State,
        steps: Int = 0,
        action: String? = null,
    ) = SessionStatus(
        status = LiveStatus(
            state = state, title = "t", detail = action ?: "",
            startedAtMillis = 0L, sessionId = "s",
            action = action, steps = steps,
        ),
        project = "p",
    )

    @Test
    fun `volatile-only churn collapses to the latest inside the window`() = runTest {
        // steps 1..4 differ only in volatile fields — the first passes, the
        // middle two are cancelled by the next arrival, the last trails out.
        val out = flowOf(
            statusOf(LiveStatus.State.Working, steps = 1, action = "a"),
            statusOf(LiveStatus.State.Working, steps = 2, action = "b"),
            statusOf(LiveStatus.State.Working, steps = 3, action = "c"),
            statusOf(LiveStatus.State.Working, steps = 4, action = "d"),
        ).throttleVolatileEmissions(60_000).toList()

        assertEquals(listOf(1, 4), out.map { it.status.steps })
    }

    @Test
    fun `a significant change emits immediately`() = runTest {
        val out = flowOf(
            statusOf(LiveStatus.State.Working, steps = 1),
            statusOf(LiveStatus.State.NeedsPermission),
        ).throttleVolatileEmissions(60_000).toList()

        assertEquals(
            listOf(LiveStatus.State.Working, LiveStatus.State.NeedsPermission),
            out.map { it.status.state },
        )
    }

    @Test
    fun `a trailing volatile update still lands`() = runTest {
        val out = flowOf(
            statusOf(LiveStatus.State.Working, steps = 1),
            statusOf(LiveStatus.State.Working, steps = 2),
        ).throttleVolatileEmissions(60_000).toList()

        assertEquals(listOf(1, 2), out.map { it.status.steps })
    }

    @Test
    fun `empty summary folds to EMPTY fields`() {
        val s = liveSummaryOf(TranscriptModel.EMPTY, queued = 0)
        assertNull(s.action)
        assertEquals(0, s.steps)
        assertEquals(0, s.planTotal)
    }
}
