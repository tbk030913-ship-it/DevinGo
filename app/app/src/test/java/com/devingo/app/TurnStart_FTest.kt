package com.devingo.app

import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AttachResult
import com.devingo.app.acp.SessionNewResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T6.2 / C1: the hub's `startedAt`/`turnStartedAt` drives turn timing so a
 * reconnect keeps the real 0→1 wall-clock instead of restarting at 0.
 * Old bridges (field absent) fall back to local timing.
 */
class TurnStart_FTest {

    @Test
    fun `turn_running marker carries the hub turn start into UiState`() =
        sessionStoreHarnessTest {
            store.onEvent(AcpEvent.TurnRunning(running = true, startedAt = 1_700_000_000_000L))

            assertTrue(store.ui.value.running)
            assertEquals(1_700_000_000_000L, store.ui.value.turnStartedAtMs)
            assertEquals(1_700_000_000_000L, store.ui.value.activeTurnStartMs)
        }

    @Test
    fun `turn_running false clears the mirrored hub start`() =
        sessionStoreHarnessTest {
            store.onEvent(AcpEvent.TurnRunning(running = true, startedAt = 1_700_000_000_000L))
            store.onEvent(AcpEvent.TurnRunning(running = false))

            assertFalse(store.ui.value.running)
            assertEquals(0L, store.ui.value.turnStartedAtMs)
            assertEquals(0L, store.ui.value.activeTurnStartMs)
        }

    @Test
    fun `attach result seeds the hub start so the clock survives reconnect`() =
        sessionStoreHarnessTest {
            store.onEvent(AcpEvent.TurnRunning(running = true, startedAt = 1_700_000_000_000L))
            store.onDisconnected("连接断开")
            assertFalse(store.ui.value.running)
            assertEquals(0L, store.ui.value.turnStartedAtMs)

            // Reconnect: attachStore replays then marks — beginReplay opens
            // the attach window the same way ConnectionManager does.
            store.beginReplay(0)
            // The attach result reports the same turn still live.
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = true,
                    turnStartedAt = 1_700_000_000_000L,
                    lastSeq = 5,
                ),
            )

            assertTrue(store.ui.value.running)
            assertEquals(1_700_000_000_000L, store.ui.value.turnStartedAtMs)
            assertEquals(1_700_000_000_000L, store.ui.value.activeTurnStartMs)
        }

    @Test
    fun `marker inside the attach window beats the attach snapshot`() =
        sessionStoreHarnessTest {
            store.beginReplay()
            // The marker lands mid-attach: newer than the result snapshot.
            store.onEvent(AcpEvent.TurnRunning(running = true, startedAt = 1_700_000_000_000L))
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = false,
                    turnStartedAt = null,
                    lastSeq = 5,
                ),
            )

            assertTrue(store.ui.value.running)
            assertEquals(1_700_000_000_000L, store.ui.value.turnStartedAtMs)
        }

    @Test
    fun `finishLoad seeds the hub start from the needLoad result`() =
        sessionStoreHarnessTest {
            store.beginLoad()
            store.finishLoad(
                SessionNewResult(sessionId = store.sessionId),
                running = true,
                turnStartedAtMs = 1_700_000_000_000L,
            )

            assertTrue(store.ui.value.running)
            assertEquals(1_700_000_000_000L, store.ui.value.turnStartedAtMs)
            assertEquals(1_700_000_000_000L, store.ui.value.activeTurnStartMs)
        }

    @Test
    fun `old bridge without startedAt keeps local timing`() =
        sessionStoreHarnessTest {
            store.onEvent(AcpEvent.TurnRunning(running = true))

            assertTrue(store.ui.value.running)
            // No hub value exposed — the local effective start still runs.
            assertEquals(0L, store.ui.value.turnStartedAtMs)
            assertTrue(store.ui.value.activeTurnStartMs > 0)
        }

    @Test
    fun `attach on old bridge without turnStartedAt keeps local timing`() =
        sessionStoreHarnessTest {
            store.onDisconnected("连接断开")
            store.markAttached(
                AttachResult(
                    sessionId = store.sessionId,
                    running = true,
                    lastSeq = 5,
                ),
            )

            assertTrue(store.ui.value.running)
            assertEquals(0L, store.ui.value.turnStartedAtMs)
            assertTrue(store.ui.value.activeTurnStartMs > 0)
        }
}
