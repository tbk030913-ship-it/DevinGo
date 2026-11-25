package com.devingo.app

import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AttachResult
import com.devingo.app.acp.InboundEvent
import org.junit.Assert.assertEquals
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
}
