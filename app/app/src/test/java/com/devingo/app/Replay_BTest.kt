package com.devingo.app

import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AttachResult
import com.devingo.app.acp.InboundEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.coroutineContext

class Replay_BTest {

    @Test
    fun `drain drops pre-boundary twins for incremental attach and keeps post-boundary stream`() =
        sessionStoreHarnessTest {
            store.noteSeq(5)
            val token = store.beginReplay()
            fun ev(seq: Long) = InboundEvent(store.sessionId, seq, AcpEvent.AgentChunk("x$seq"))

            // P1-1: frames that reached the socket BEFORE the attach response
            // are covered by the backlog the bridge enqueued atomically with
            // that response — for every attach shape, not just replacements.
            // Re-routing them here would consume them ahead of earlier
            // backlog frames and could commit the staged copy early.
            store.deferIfReplaying(ev(6))
            store.deferIfReplaying(ev(7))
            store.noteAttachResponseBoundary(token)
            // Post-boundary frames ARE the backlog/live stream itself: they
            // keep their single copy, in wire order.
            store.deferIfReplaying(ev(8))
            store.deferIfReplaying(ev(9))
            store.markAttached(AttachResult(sessionId = store.sessionId, running = false, lastSeq = 9))
            store.endReplay()

            assertEquals(listOf(8L, 9L), store.drainDeferred().map { it.seq })
        }

    @Test
    fun `drain keeps frames below replay base dropped and is empty after failed attach`() =
        sessionStoreHarnessTest {
            store.noteSeq(5)
            val token = store.beginReplay()
            fun ev(seq: Long) = InboundEvent(store.sessionId, seq, AcpEvent.AgentChunk("x$seq"))

            // Already-consumed history never re-surfaces, boundary or not.
            store.deferIfReplaying(ev(5))
            store.noteAttachResponseBoundary(token)
            store.deferIfReplaying(ev(6))
            store.markAttached(AttachResult(sessionId = store.sessionId, running = false, lastSeq = 6))
            store.endReplay()
            assertEquals(listOf(6L), store.drainDeferred().map { it.seq })

            // A failed attach drops the window outright: the retry's backlog
            // re-covers everything from the journal.
            store.beginReplay()
            store.deferIfReplaying(ev(6))
            store.endReplay()
            assertTrue(store.drainDeferred().isEmpty())
        }

    @Test
    fun `silent final backlog response completes replacement coverage`() =
        sessionStoreHarnessTest {
            fun route(ev: InboundEvent) {
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }

            store.noteSeq(4)
            store.append(Kind.User, "old")
            store.beginReplay(0, replaceTranscript = true)
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    lastSeq = 6,
                    reset = true,
                ),
            )
            store.endReplay()

            route(InboundEvent(store.sessionId, 5, AcpEvent.AgentChunk("fresh")))
            // The last journaled backlog entry is a session/load response that
            // surfaces no transcript event; seq-only ordered accounting must
            // still close coverage without waiting for the watchdog.
            route(InboundEvent(store.sessionId, 6, AcpEvent.JournalSeq))
            advanceUntilIdle()

            assertFalse(store.resetReplayPending)
            assertEquals(
                listOf("fresh"),
                store.messages.value.filter { it.kind == Kind.Agent }.map { it.text },
            )
        }

    @Test
    fun `watchdog aborts incomplete replacement instead of committing it`() =
        sessionStoreHarnessTest {
            var aborts = 0
            store.onReplayAborted = { aborts++ }
            store.noteSeq(4)
            store.append(Kind.User, "old")
            store.beginReplay(0, replaceTranscript = true)
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    lastSeq = 6,
                    reset = true,
                ),
            )
            store.endReplay()

            store.noteSeq(5)
            store.onEvent(AcpEvent.AgentChunk("partial"), 5)
            advanceTimeBy(45_000)
            advanceUntilIdle()

            assertEquals(1, aborts)
            assertTrue(store.resetReplayPending)
            assertEquals(
                listOf("old"),
                store.messages.value.filter { it.kind == Kind.User }.map { it.text },
            )
            assertTrue(
                store.messages.value.none { it.kind == Kind.Agent && it.text == "partial" },
            )
        }

    @Test
    fun `replacement drain drops superseded stream frames before response boundary`() =
        sessionStoreHarnessTest {
            fun chunk(seq: Long) = InboundEvent(
                store.sessionId, seq, AcpEvent.AgentChunk("x$seq"),
            )

            store.noteSeq(4)
            val token = store.beginReplay()
            // Old-epoch backlog/live copies that reached the socket before the
            // attach response. They are numerically covered by the replacement
            // backlog high-water, but do not belong to the replacement stream.
            store.deferIfReplaying(chunk(5))
            store.deferIfReplaying(chunk(6))
            store.noteAttachResponseBoundary(token)
            // Fresh replacement backlog copies written after the response.
            store.deferIfReplaying(chunk(7))
            store.deferIfReplaying(chunk(8))
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    lastSeq = 8,
                    reset = true,
                ),
            )
            store.endReplay()

            assertEquals(listOf(7L, 8L), store.drainDeferred().map { it.seq })
        }

    @Test
    fun `pre-boundary live copy dropped at drain and backlog twin delivers exactly once`() =
        sessionStoreHarnessTest {
            fun route(ev: InboundEvent) {
                if (store.deferIfReplaying(ev)) return
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }
            fun chunk(seq: Long) = InboundEvent(
                store.sessionId, seq, AcpEvent.AgentChunk("x$seq"),
            )

            store.noteSeq(5)
            val token = store.beginReplay()
            route(chunk(6)) // live copy: deferred while attach is in flight
            store.noteAttachResponseBoundary(token)
            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 6))
            store.endReplay()
            // The deferred live copy is a pre-boundary twin: the drain drops
            // it because the atomically-enqueued backlog re-delivers it.
            assertTrue(store.drainDeferred().isEmpty())

            route(chunk(6)) // the backlog twin is the copy that lands
            advanceTimeBy(121)
            advanceUntilIdle()

            assertEquals(
                listOf("x6"),
                store.messages.value.filter { it.kind == Kind.Agent }.map { it.text },
            )
        }

    @Test
    fun `beginLoad drops deferred frames aliasing the whole-history replay`() =
        sessionStoreHarnessTest {
            fun chunk(seq: Long) = InboundEvent(
                store.sessionId, seq, AcpEvent.AgentChunk("x$seq"),
            )

            store.noteSeq(5)
            val token = store.beginReplay()
            store.deferIfReplaying(chunk(6))
            store.noteAttachResponseBoundary(token)
            store.deferIfReplaying(chunk(7))

            // P1-5: a needLoad fallback switches to devin's whole-history
            // replay, which re-covers every journaled frame of the window —
            // and the successful load resets the epoch underneath their
            // seqs. Draining the old-epoch copies into the fresh replay
            // would alias/duplicate them.
            store.beginLoad()
            store.endReplay()
            assertTrue(store.drainDeferred().isEmpty())
        }

    @Test
    fun `agent request does not commit staged replay ahead of ordered accounting`() =
        sessionStoreHarnessTest {
            store.noteSeq(4)
            store.append(Kind.User, "old")
            store.beginReplay(0, replaceTranscript = true)
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    lastSeq = 6,
                    reset = true,
                ),
            )
            store.endReplay()

            // A journaled agent->client request whose seq is the backlog's
            // high-water. Its ordered JournalSeq marker has NOT been routed
            // yet — the request handler must not jump coverage ahead of the
            // ordered demux and commit the partial stage.
            val req = com.devingo.app.acp.IncomingRequest(
                JsonPrimitive(42),
                "unsupported/method",
                buildJsonObject { put("sessionId", store.sessionId) },
                store.sessionId,
                seq = 6,
            )
            // No time advance: the harness dispatcher is unconfined, so a
            // misplaced coverage hop would commit synchronously right here.
            store.handleAgentRequest(req)

            assertTrue(store.resetReplayPending)
            assertEquals(
                listOf("old"),
                store.messages.value.filter { it.kind == Kind.User }.map { it.text },
            )

            // The ordered accounting of the same seq is what closes coverage.
            store.noteSeq(6)
            assertFalse(store.resetReplayPending)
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

    @Test
    fun `reset resync marker skipping ahead is not swallowed as a live gap`() =
        sessionStoreHarnessTest {
            var resetReattaches = 0
            var incrementalReattaches = 0

            // Same ordering as ConnectionManager.route for this control-frame
            // edge: the resync marker gets its recovery before the generic
            // live-gap drop, and the pre-gap cursor is left untouched.
            fun route(ev: InboundEvent) {
                if (store.deferIfReplaying(ev)) return
                val resync = ev.event as? AcpEvent.SessionResync
                if (resync != null && ev.seq > 0 && store.liveGap(ev.seq)) {
                    if (resync.reset) resetReattaches++ else incrementalReattaches++
                    return
                }
                if (ev.seq > 0 && store.liveGap(ev.seq)) {
                    incrementalReattaches++
                    return
                }
                if (ev.seq > 0) store.noteSeq(ev.seq)
                if (resync != null && store.isLive(ev.seq)) {
                    if (resync.reset) {
                        resetReattaches++
                    } else {
                        incrementalReattaches++
                    }
                }
            }

            store.noteSeq(5)
            route(InboundEvent(store.sessionId, 9, AcpEvent.SessionResync(reset = true, epoch = 2)))

            assertEquals(1, resetReattaches)
            assertEquals(0, incrementalReattaches)
            assertEquals(5L, store.lastSeq)
        }

    @Test
    fun `pending reset survives failed re-read and clears when replacement commits`() =
        sessionStoreHarnessTest {
            fun route(ev: InboundEvent) {
                if (store.deferIfReplaying(ev)) return
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }

            store.append(Kind.Agent, "old transcript")
            store.noteSeq(5)
            store.markResetReplayPending()

            // First reset re-read fails after staging had started: the old
            // transcript and pre-attach cursor survive, and the reset need
            // remains pending for the next reconnect/reattach.
            store.beginReplay(replayFromSeq = 0, replaceTranscript = true)
            store.noteSeq(8)
            store.endReplay()
            assertTrue(store.resetReplayPending)
            assertEquals(5L, store.lastSeq)
            assertEquals(listOf("old transcript"), store.messages.value.map { it.text })

            // The retry's attach result alone does not clear the need: the
            // replacement backlog must actually commit. Frames 6/7 stand in
            // for the fresh epoch streamed after the attach response.
            store.beginReplay(replayFromSeq = 0, replaceTranscript = true)
            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 7))
            store.endReplay()
            assertTrue(store.resetReplayPending)

            route(InboundEvent(store.sessionId, 6, AcpEvent.UserChunk("fresh")))
            route(InboundEvent(store.sessionId, 7, AcpEvent.SessionResync(reset = true, epoch = 2)))
            advanceUntilIdle()

            assertFalse(store.resetReplayPending)
            assertEquals(listOf("fresh"), store.messages.value.map { it.text })
        }

    @Test
    fun `reset attach result converts incremental replay stage to replacement`() =
        sessionStoreHarnessTest {
            fun route(ev: InboundEvent) {
                if (store.deferIfReplaying(ev)) return
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }

            store.append(Kind.User, "old user")
            store.append(Kind.Agent, "old agent")
            store.noteSeq(5)

            // A reconnect started as an ordinary incremental attach. Frames
            // reaching the socket before the attach response are already inside
            // the replacement backlog the bridge writes after that response, so
            // conversion must drop this deferred superseded copy rather than
            // interleaving it ahead of the replacement stream.
            val token = store.beginReplay(replayFromSeq = 5, replaceTranscript = false)
            val deferred = InboundEvent(store.sessionId, 6, AcpEvent.UserChunk("fresh user"))
            assertTrue(store.deferIfReplaying(deferred))
            store.noteAttachResponseBoundary(token)

            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 7, reset = true))
            store.endReplay()

            assertTrue(store.resetReplayPending)
            assertTrue(store.stagedIsReplacement)
            store.drainDeferred().forEach { route(it) }
            route(InboundEvent(store.sessionId, 6, AcpEvent.UserChunk("fresh user")))
            route(InboundEvent(store.sessionId, 7, AcpEvent.AgentChunk("fresh agent")))
            advanceTimeBy(121)
            advanceUntilIdle()

            val texts = store.messages.value.map { it.text }
            assertFalse(store.resetReplayPending)
            assertFalse(store.stagedIsReplacement)
            assertFalse(texts.any { it == "old user" || it == "old agent" })
            assertEquals(1, texts.count { it == "fresh user" })
            assertEquals(1, texts.count { it == "fresh agent" })
        }

    @Test
    fun `watchdog re-arms while backlog progresses and aborts only when stalled`() =
        sessionStoreHarnessTest {
            var aborts = 0
            store.onReplayAborted = { aborts++ }
            store.noteSeq(4)
            store.append(Kind.User, "old")
            store.beginReplay(0, replaceTranscript = true)
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    lastSeq = 8,
                    reset = true,
                ),
            )
            store.endReplay()

            // A slow but progressing backlog: frames every 15s must re-arm the
            // watchdog — a fixed 20s timeout would abort a healthy large replay.
            advanceTimeBy(15_000)
            store.noteSeq(5)
            advanceTimeBy(15_000)
            store.noteSeq(6)
            assertEquals(0, aborts) // 30s in — past any fixed timeout
            advanceTimeBy(15_000)
            store.noteSeq(7)
            assertEquals(0, aborts)

            // Once the stream stalls for a full window the abort still fires.
            advanceTimeBy(45_000)
            advanceUntilIdle()
            assertEquals(1, aborts)
            assertTrue(store.resetReplayPending)
        }

    @Test
    fun `late tail frames after abort neither consume nor advance cursor`() =
        sessionStoreHarnessTest {
            // Mirrors the ordering of ConnectionManager.route for this edge.
            fun route(ev: InboundEvent) {
                if (store.deferIfReplaying(ev)) return
                if (store.dropStaleJournaled(ev.seq)) return
                if (ev.seq > 0) store.noteSeq(ev.seq)
                store.onEvent(ev.event, ev.seq)
            }

            var aborts = 0
            store.onReplayAborted = { aborts++ }
            store.noteSeq(4)
            store.append(Kind.User, "old")
            store.beginReplay(0, replaceTranscript = true)
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    lastSeq = 6,
                    reset = true,
                ),
            )
            store.endReplay()
            advanceTimeBy(45_000)
            advanceUntilIdle()
            assertEquals(1, aborts)
            assertEquals(4L, store.lastSeq) // cursor rewound to the pre-attach value

            // Frames still draining off the dead generation must not consume
            // into the transcript nor re-advance the rewound cursor: the
            // re-attach re-covers every one of them from the journal.
            route(InboundEvent(store.sessionId, 5, AcpEvent.AgentChunk("late")))
            route(InboundEvent(store.sessionId, 6, AcpEvent.AgentChunk("tail")))
            advanceUntilIdle()

            assertEquals(4L, store.lastSeq)
            assertTrue(store.messages.value.none { it.text == "late" || it.text == "tail" })
            assertTrue(store.resetReplayPending)

            // Seq-0 frames are unjournaled live traffic — never replayable,
            // so the stale fence must not swallow them.
            assertTrue(store.dropStaleJournaled(5))
            assertFalse(store.dropStaleJournaled(0))
        }

    @Test
    fun `backlog reset marker requests replacement once but not inside replacement replay`() =
        sessionStoreHarnessTest {
            var resetReattaches = 0
            fun routeBacklogControl(ev: InboundEvent) {
                // Same ordering as ConnectionManager.route: classify the
                // backlog marker before noteSeq can synchronously commit the
                // replacement stage it terminates.
                val needsReplacement = (ev.event as? AcpEvent.SessionResync)
                    ?.takeIf { it.reset && store.needsResetReattachForBacklog(ev.seq) } != null
                if (ev.seq > 0) store.noteSeq(ev.seq)
                if (needsReplacement) {
                    resetReattaches++
                    store.markResetReplayPending()
                }
            }

            store.noteSeq(5)
            store.beginReplay(replayFromSeq = 5, replaceTranscript = false)
            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 7))
            store.endReplay()

            // The marker was missed while offline and is now discovered inside
            // an incremental backlog: exactly one replacement recovery starts.
            routeBacklogControl(InboundEvent(
                store.sessionId, 6, AcpEvent.SessionResync(reset = true, epoch = 2),
            ))
            routeBacklogControl(InboundEvent(
                store.sessionId, 7, AcpEvent.SessionResync(reset = true, epoch = 2),
            ))
            assertEquals(1, resetReattaches)

            // Inside the replacement re-read itself the same journaled marker is
            // history of the recovery, not a reason to schedule another one.
            store.beginReplay(replayFromSeq = 0, replaceTranscript = true)
            store.markAttached(AttachResult(sessionId = store.sessionId, lastSeq = 9, reset = true))
            store.endReplay()
            routeBacklogControl(InboundEvent(
                store.sessionId, 9, AcpEvent.SessionResync(reset = true, epoch = 2),
            ))
            assertEquals(1, resetReattaches)
        }

    @Test
    fun `drop cancels a pending attach response boundary wait`() =
        sessionStoreHarnessTest {
            val token = store.beginReplay()
            val waiter = CoroutineScope(coroutineContext).async {
                store.awaitAttachResponseBoundary(token)
            }
            advanceUntilIdle()
            assertTrue(waiter.isActive)

            // SessionDeleted can drop the store before the ordered boundary
            // event is routed. The wait must end with the store instead of
            // parking the serial reattach path forever.
            store.drop()
            advanceUntilIdle()

            assertTrue(waiter.isCancelled)
            waiter.cancel()
        }

    @Test
    fun `resolution tombstone suppresses a late permission request copy`() =
        sessionStoreHarnessTest {
            // The ordered resolution can win the race with the concurrently
            // launched request handler. The late request copy belongs to an
            // already-settled bridge request: no ghost card, no answer.
            store.resolvePeerRequest(42)
            val req = com.devingo.app.acp.IncomingRequest(
                JsonPrimitive(42),
                "session/request_permission",
                buildJsonObject {
                    put("sessionId", store.sessionId)
                    put("toolCall", buildJsonObject {
                        put("toolCallId", "tc-1")
                        put("title", "dangerous tool")
                    })
                    put("options", JsonArray(emptyList()))
                },
                store.sessionId,
                seq = 7,
            )
            var responded = false
            req.responder = { _, _ -> responded = true }

            store.handleAgentRequest(req)

            assertEquals(0, store.pendingPermissionCount.value)
            assertFalse(responded)
        }

}
