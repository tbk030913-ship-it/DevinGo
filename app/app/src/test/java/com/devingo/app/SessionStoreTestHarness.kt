package com.devingo.app

import com.devingo.app.acp.AcpClient
import com.devingo.app.acp.ConfigOption
import com.devingo.app.acp.ContentBlock
import com.devingo.app.acp.PromptResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

/** Scriptable `AcpClient` — prompt calls park until the test completes them. */
class FakeAcpClient : AcpClient() {
    data class PromptCall(
        val sessionId: String,
        val blocks: List<ContentBlock>,
        internal val response: CompletableDeferred<PromptResult>,
    )

    data class ConfigCall(
        val sessionId: String,
        val configId: String,
        val value: String,
    )

    private val lock = Any()
    private val _promptCalls = mutableListOf<PromptCall>()
    private val _configCalls = mutableListOf<ConfigCall>()

    val promptCalls: List<PromptCall>
        get() = synchronized(lock) { _promptCalls.toList() }
    val promptCount: Int
        get() = synchronized(lock) { _promptCalls.size }
    val configCalls: List<ConfigCall>
        get() = synchronized(lock) { _configCalls.toList() }

    var socketOpenForTest = true
    override val socketOpen: Boolean get() = socketOpenForTest

    var configError: Throwable? = null
    var configResponse: List<ConfigOption> = emptyList()

    override suspend fun promptBlocks(
        sessionId: String,
        blocks: List<ContentBlock>,
    ): PromptResult {
        val call = PromptCall(sessionId, blocks, CompletableDeferred())
        synchronized(lock) { _promptCalls += call }
        return call.response.await()
    }

    fun completePrompt(index: Int, result: PromptResult = PromptResult()) {
        promptCalls[index].response.complete(result)
    }

    fun failPrompt(index: Int, error: Throwable) {
        promptCalls[index].response.completeExceptionally(error)
    }

    override suspend fun setConfigOption(
        sessionId: String,
        configId: String,
        value: String,
    ): List<ConfigOption> {
        synchronized(lock) { _configCalls += ConfigCall(sessionId, configId, value) }
        configError?.let { throw it }
        return configResponse
    }
}

/** Records the session notifications a store tried to post. */
class RecordingSessionNotifier : SessionNotifier {
    data class PermissionNotification(
        val title: String,
        val sessionId: String?,
        val id: Int,
        val headline: String,
    )

    val permissionNotifications = mutableListOf<PermissionNotification>()
    val turnDoneNotifications = mutableListOf<Pair<String, String?>>()

    override fun notifyPermissionPending(
        title: String,
        sessionId: String?,
        id: Int,
        headline: String,
    ) {
        permissionNotifications += PermissionNotification(title, sessionId, id, headline)
    }

    override fun notifyTurnDone(title: String, sessionId: String?) {
        turnDoneNotifications += title to sessionId
    }
}

/**
 * A store wired to a scriptable client and a recording notifier. The store's
 * scope uses [UnconfinedTestDispatcher] on the caller's test scheduler: LAZY
 * prompt jobs execute their rising edge synchronously (matching
 * `Main.immediate` in production) while delayed work still uses virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionStoreTestHarness(
    private val scheduler: TestCoroutineScheduler,
    sessionId: String = "session-test",
) {
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    val scope = TestScope(dispatcher)
    val client = FakeAcpClient()
    val notifier = RecordingSessionNotifier()
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    val store = SessionStore(
        sessionId = sessionId,
        cwd = "E:\\work",
        client = client,
        json = json,
        notifier = notifier,
        scope = scope,
        promptEncodingDispatcher = dispatcher,
    ).also { it.markSubscribed() }

    fun advanceUntilIdle() {
        scheduler.advanceUntilIdle()
    }

    fun advanceTimeBy(delayTimeMillis: Long) {
        scheduler.advanceTimeBy(delayTimeMillis)
    }

    fun close() {
        store.drop()
        client.shutdown()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun sessionStoreHarnessTest(body: suspend SessionStoreTestHarness.() -> Unit) = runTest {
    val harness = SessionStoreTestHarness(testScheduler)
    try {
        harness.body()
    } finally {
        harness.close()
    }
}
