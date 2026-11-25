package com.devingo.app

import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AttachResult
import com.devingo.app.acp.InboundEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class Replay_BTest {

    @Test
    fun `deferred attach-window frames survive from replay base and dedupe by seq`() =
        sessionStoreHarnessTest {
            store.noteSeq(5)
            store.beginReplay()
            fun ev(seq: Long) = InboundEvent(store.sessionId, seq, AcpEvent.AgentChunk("x$seq"))

            // seq 5 is already consumed history; 6/7 reached the client in
            // the attach window and must not be dropped merely because the
            // attach result's high-water mark already covers them.
            store.deferIfReplaying(ev(5))
            store.deferIfReplaying(ev(6))
            store.deferIfReplaying(ev(6))
            store.deferIfReplaying(ev(7))
            store.markAttached(AttachResult(sessionId = store.sessionId, running = false, lastSeq = 7))
            store.endReplay()

            assertEquals(listOf(6L, 7L), store.drainDeferred().map { it.seq })
        }

    @Test
    fun `live copy drained before backlog copy reaches transcript exactly once`() =
        sessionStoreHarnessTest {
            fun route(ev: InboundEvent, fromDrain: Boolean = false) {
                if (!fromDrain && store.consumeBacklogEcho(ev)) return
                if (store.deferIfReplaying(ev)) return
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }
            fun chunk(seq: Long) = InboundEvent(
                store.sessionId, seq, AcpEvent.AgentChunk("x$seq"),
            )

            store.noteSeq(5)
            store.beginReplay()
            route(chunk(6)) // live copy: deferred while attach is in flight
            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 6))
            store.endReplay()
            store.drainDeferred().forEach { route(it, fromDrain = true) }

            route(chunk(6)) // backlog twin arrives only after the drain
            advanceTimeBy(121)
            advanceUntilIdle()

            assertEquals(
                listOf("x6"),
                store.messages.value.filter { it.kind == Kind.Agent }.map { it.text },
            )
        }

    @Test
    fun `failed load rewind restores pre-attach cursor rather than zero`() =
        sessionStoreHarnessTest {
            store.noteSeq(5)
            store.beginReplay()
            store.beginLoad()

            // Partial replay frames may have advanced the cursor before
            // devin answers the load with an error.
            store.noteSeq(8)
            store.endReplay()

            assertEquals(5L, store.lastSeq)
        }

    @Test
    fun `reset attach replay replaces existing transcript instead of appending`() =
        sessionStoreHarnessTest {
            fun route(ev: InboundEvent) {
                if (store.consumeBacklogEcho(ev)) return
                if (store.deferIfReplaying(ev)) return
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }

            store.append(Kind.User, "hello")
            store.append(Kind.Agent, "world")
            store.noteSeq(5)

            store.beginReplay(replayFromSeq = 0, replaceTranscript = true)
            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 7))
            store.endReplay()
            route(InboundEvent(store.sessionId, 6, AcpEvent.UserChunk("hello")))
            route(InboundEvent(store.sessionId, 7, AcpEvent.AgentChunk("world")))
            advanceTimeBy(121)
            advanceUntilIdle()

            assertEquals(
                1,
                store.messages.value.count { it.kind == Kind.User && it.text == "hello" },
            )
            assertEquals(
                1,
                store.messages.value.count { it.kind == Kind.Agent && it.text == "world" },
            )
            assertFalse(store.messages.value.any { it.text == "hellohello" })
        }
}
