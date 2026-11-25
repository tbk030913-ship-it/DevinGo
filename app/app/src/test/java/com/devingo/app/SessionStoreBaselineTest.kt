package com.devingo.app

import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AcpException
import com.devingo.app.acp.ConfigOption
import com.devingo.app.acp.ConfigOptionChoice
import com.devingo.app.acp.SessionNewResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStoreBaselineTest {

    @Test
    fun `prompt response after turn_running false drains queue and unwedges running`() =
        sessionStoreHarnessTest {
            assertTrue(store.send("first"))
            assertTrue(store.send("second"))
            assertEquals(1, client.promptCount)
            assertEquals(listOf("second"), store.queuedPrompts.value.map { it.text })

            // The hub's authoritative end can arrive before our prompt response.
            store.onEvent(AcpEvent.TurnRunning(false))
            client.completePrompt(0)
            advanceUntilIdle()

            assertEquals(2, client.promptCount)
            assertTrue(store.queuedPrompts.value.isEmpty())
            assertTrue(store.ui.value.running) // the drained prompt now owns the turn

            client.completePrompt(1)
            advanceUntilIdle()
            assertFalse(store.ui.value.running)
        }

    @Test
    fun `send marks running before returning`() = sessionStoreHarnessTest {
        assertTrue(store.send("hello"))
        assertEquals(1, client.promptCount)
        assertTrue(store.ui.value.running)
    }

    @Test
    fun `finishLoad seeds hub running after an earlier signal`() = sessionStoreHarnessTest {
        store.onEvent(AcpEvent.TurnRunning(true))
        assertTrue(store.ui.value.running)

        store.onDisconnected("连接断开")
        assertFalse(store.ui.value.running)

        store.beginLoad()
        store.finishLoad(
            SessionNewResult(sessionId = store.sessionId),
            running = true,
        )

        assertTrue(store.ui.value.running)
    }

    @Test
    fun `failed config change rolls back optimistic model`() = sessionStoreHarnessTest {
        val modelOption = ConfigOption(
            id = "model",
            category = "model",
            currentValue = "old-model",
            options = listOf(
                ConfigOptionChoice(value = "old-model", name = "Old"),
                ConfigOptionChoice(value = "new-model", name = "New"),
            ),
        )
        store.applySessionConfig(SessionNewResult(configOptions = listOf(modelOption)))
        assertEquals("old-model", store.ui.value.currentModelId)

        client.configError = AcpException("Invalid value 'new-model' for config option 'model'", -32602)
        store.setModel("new-model")
        advanceUntilIdle()

        assertEquals("old-model", store.ui.value.currentModelId)
        assertEquals(1, client.configCalls.size)
        assertTrue(
            store.messages.value.any {
                it.kind == Kind.Error && it.text.contains("切换模型失败")
            },
        )
    }
}
