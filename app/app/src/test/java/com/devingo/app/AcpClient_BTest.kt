package com.devingo.app

import com.devingo.app.acp.AcpClient
import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AcpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpClient_BTest {

    private class FakeWebSocket : WebSocket {
        val sent = mutableListOf<String>()
        override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("http://localhost/").build()
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean {
            sent += text
            return true
        }
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() = Unit
    }

    private fun installSocket(client: AcpClient): FakeWebSocket {
        val socket = FakeWebSocket()
        val field = AcpClient::class.java.getDeclaredField("ws")
        field.isAccessible = true
        field.set(client, socket)
        return socket
    }

    @Test
    fun `request timeout surfaces as AcpException rather than cancellation`() = runTest {
        val client = AcpClient()
        installSocket(client)
        try {
            client.request("initialize", null, timeoutMs = 10)
            fail("expected timeout")
        } catch (e: AcpException) {
            assertTrue(e.message!!.contains("请求超时"))
            assertTrue(e.message!!.contains("initialize"))
        } finally {
            client.shutdown()
        }
    }

    @Test
    fun `eventless journaled frames emit ordered seq markers`() = runTest {
        val client = AcpClient()
        val events = mutableListOf<com.devingo.app.acp.InboundEvent>()
        val collect = launch {
            client.events.take(2).collect { events += it }
        }
        try {
            fun unknown(seq: Long) = """
                {"jsonrpc":"2.0","method":"unknown/eventless","_seq":$seq,
                 "params":{"sessionId":"s","update":{"sessionUpdate":"kind_the_app_does_not_know"}}}
            """.trimIndent()

            client.dispatch(unknown(2))
            client.dispatch(unknown(3))
            collect.join()

            assertEquals(listOf(2L, 3L), events.map { it.seq })
            assertTrue(events.all { it.event is AcpEvent.JournalSeq })
            assertEquals(listOf("s", "s"), events.map { it.sessionId })
        } finally {
            collect.cancel()
            client.shutdown()
        }
    }

    @Test
    fun `session resync reset field is optional and parsed`() = runTest {
        val client = AcpClient()
        val events = mutableListOf<com.devingo.app.acp.InboundEvent>()
        val collect = launch {
            client.events.take(2).collect { events += it }
        }
        try {
            client.dispatch("""
                {"jsonrpc":"2.0","method":"_devingo/session_resync","_seq":1,
                 "params":{"sessionId":"s","epoch":2}}
            """.trimIndent())
            client.dispatch("""
                {"jsonrpc":"2.0","method":"_devingo/session_resync","_seq":2,
                 "params":{"sessionId":"s","epoch":3,"reset":true}}
            """.trimIndent())
            collect.join()

            assertEquals(AcpEvent.SessionResync(reset = false, epoch = 2), events[0].event)
            assertEquals(AcpEvent.SessionResync(reset = true, epoch = 3), events[1].event)
        } finally {
            collect.cancel()
            client.shutdown()
        }
    }

    @Test
    fun `late response to timed out session request emits one ordered seq marker`() = runTest {
        val client = AcpClient()
        installSocket(client)
        val events = mutableListOf<com.devingo.app.acp.InboundEvent>()
        val collect = launch {
            client.events.take(1).collect { events += it }
        }
        try {
            try {
                client.request(
                    "session/set_mode",
                    buildJsonObject { put("sessionId", "s") },
                    timeoutMs = 10,
                )
                fail("expected timeout")
            } catch (e: AcpException) {
                assertTrue(e.message!!.contains("请求超时"))
            }

            // The eventual answer carries no result.sessionId — exactly the
            // response shape that used to fall out of sequence accounting.
            client.dispatch("""{"jsonrpc":"2.0","id":1,"result":{},"_seq":7}""")
            client.dispatch("""{"jsonrpc":"2.0","id":1,"result":{},"_seq":7}""")
            collect.join()

            // The tombstone is one-shot: a retransmitted late response cannot
            // consume the same journal sequence twice.
            assertEquals(1, events.size)
            assertEquals("s", events[0].sessionId)
            assertEquals(7L, events[0].seq)
            assertTrue(events[0].event is AcpEvent.JournalSeq)
        } finally {
            collect.cancel()
            client.shutdown()
        }
    }

    @Test
    fun `attach response emits its ordered boundary before completing`() = runTest {
        val client = AcpClient()
        installSocket(client)
        val events = mutableListOf<com.devingo.app.acp.InboundEvent>()
        val collect = launch {
            client.events.take(1).collect { events += it }
        }
        try {
            val call = async { client.attach("s", 0, boundaryToken = 99) }
            advanceUntilIdle()
            client.dispatch("""
                {"jsonrpc":"2.0","id":1,
                 "result":{"sessionId":"s","needLoad":false,"running":false,"lastSeq":0}}
            """.trimIndent())

            val result = call.await()
            collect.join()
            assertEquals("s", result.sessionId)
            assertEquals(AcpEvent.AttachResponseBoundary(99), events.single().event)
            assertEquals("s", events.single().sessionId)
        } finally {
            collect.cancel()
            client.shutdown()
        }
    }
}
