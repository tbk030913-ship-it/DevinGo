package com.devingo.app

import com.devingo.app.acp.AcpClient
import com.devingo.app.acp.AcpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpClient_BTest {

    private class FakeWebSocket : WebSocket {
        override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("http://localhost/").build()
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() = Unit
    }

    private fun installSocket(client: AcpClient) {
        val field = AcpClient::class.java.getDeclaredField("ws")
        field.isAccessible = true
        field.set(client, FakeWebSocket())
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
    fun `eventless journaled frames seed their seq`() {
        val client = AcpClient()
        val seeded = mutableListOf<Pair<String, Long>>()
        client.seqTracker = { sid, seq -> seeded += sid to seq }
        try {
            fun unknown(seq: Long) = """
                {"jsonrpc":"2.0","method":"unknown/eventless","_seq":$seq,
                 "params":{"sessionId":"s","update":{"sessionUpdate":"kind_the_app_does_not_know"}}}
            """.trimIndent()

            client.dispatch(unknown(2))
            client.dispatch(unknown(3))

            assertEquals(listOf("s" to 2L, "s" to 3L), seeded)
        } finally {
            client.shutdown()
        }
    }
}
