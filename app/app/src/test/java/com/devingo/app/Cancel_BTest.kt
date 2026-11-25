package com.devingo.app

import com.devingo.app.acp.AcpEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Cancel_BTest {

    @Test
    fun `cancel watchdog force ends unanswered prompt and later hub signal revives running`() =
        sessionStoreHarnessTest {
            assertTrue(store.send("hello"))
            assertTrue(store.ui.value.running)

            store.cancelTurn()
            assertTrue(store.ui.value.cancelling)

            advanceTimeBy(10_001)
            advanceUntilIdle()

            assertFalse(store.ui.value.running)
            assertFalse(store.ui.value.cancelling)
            assertTrue(
                store.messages.value.any {
                    it.kind == Kind.System && it.text == "已强制结束本轮，等待 Devin 确认"
                },
            )

            store.onEvent(AcpEvent.TurnRunning(true))
            assertTrue(store.ui.value.running)
        }

    @Test
    fun `cancelling re-arms on falling edge before queued prompt drains`() =
        sessionStoreHarnessTest {
            assertTrue(store.send("first"))
            assertTrue(store.send("second"))
            store.cancelTurn()
            assertTrue(store.ui.value.cancelling)

            client.completePrompt(0)
            advanceUntilIdle()

            // The falling edge cleared cancelling even though the queued send
            // immediately made running true again.
            assertFalse(store.ui.value.cancelling)
            assertTrue(store.ui.value.running)
            assertTrue(store.queuedPrompts.value.isEmpty())
        }

    @Test
    fun `cancel watchdog reaps simultaneous prompt and steer jobs`() =
        sessionStoreHarnessTest {
            assertTrue(store.send("prompt"))
            store.steer("steer")
            assertEquals(2, client.promptCount)
            assertTrue(store.ui.value.running)

            store.cancelTurn()
            advanceTimeBy(10_001)
            advanceUntilIdle()

            // Cancelling only the first job used to leave the steer request
            // active, which kept running=true forever after the forced end.
            assertFalse(store.ui.value.running)
            assertFalse(store.ui.value.cancelling)
        }
}
