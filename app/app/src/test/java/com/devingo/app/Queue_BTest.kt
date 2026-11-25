package com.devingo.app

import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AttachResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Queue_BTest {

    @Test
    fun `disconnect does not fail queued prompts and reattach drains them in order`() =
        sessionStoreHarnessTest {
            // A hub-reported remote turn makes both sends queue behind it.
            store.onEvent(AcpEvent.TurnRunning(true))
            assertTrue(store.send("first"))
            assertTrue(store.send("second"))
            assertEquals(listOf("first", "second"), store.queuedPrompts.value.map { it.text })
            assertEquals(0, client.promptCount)

            client.socketOpenForTest = false
            store.onDisconnected("连接已断开")
            advanceUntilIdle()

            assertEquals(listOf("first", "second"), store.queuedPrompts.value.map { it.text })
            assertEquals(0, client.promptCount)
            assertFalse(store.messages.value.any { it.failed })
            assertFalse(store.messages.value.any { it.text.contains("消息可能未送达") })

            client.socketOpenForTest = true
            store.beginReplay()
            store.markAttached(AttachResult(sessionId = store.sessionId, running = false, lastSeq = 1))
            store.endReplay()
            // lastSeq=1 means one backlog entry must arrive; a silent seq-only
            // frame is enough to prove coverage and keep the attach alive.
            store.noteSeq(1)
            advanceUntilIdle()
            assertEquals(1, client.promptCount)
            assertEquals(listOf("second"), store.queuedPrompts.value.map { it.text })

            client.completePrompt(0)
            advanceUntilIdle()
            assertEquals(2, client.promptCount)
            assertTrue(store.queuedPrompts.value.isEmpty())

            client.completePrompt(1)
            advanceUntilIdle()
            assertFalse(store.ui.value.running)
            assertFalse(store.messages.value.any { it.failed })
        }
}
