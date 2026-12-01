package com.devingo.app

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.devingo.app.acp.ACP_ERROR_AUTH_REQUIRED
import com.devingo.app.acp.AcpClient
import com.devingo.app.acp.AgentCaps
import com.devingo.app.acp.AgentType
import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AcpException
import com.devingo.app.acp.AcpMethods
import com.devingo.app.acp.AcpSession
import com.devingo.app.acp.InboundEvent
import com.devingo.app.acp.IncomingRequest
import com.devingo.app.acp.JSONRPC_METHOD_NOT_FOUND
import com.devingo.app.acp.BRIDGE_PROBE_TIMEOUT_MS
import com.devingo.app.acp.SessionModel
import com.devingo.app.acp.fetchBridgeHealth
import com.devingo.app.acp.fetchBridgeModels
import com.devingo.app.acp.getBridgeFsRead
import com.devingo.app.acp.getBridgeFsSearch
import com.devingo.app.acp.getBridgeFsTree
import com.devingo.app.acp.EcoItem
import com.devingo.app.acp.EcoList
import com.devingo.app.acp.McpAuthResult
import com.devingo.app.acp.McpLoginState
import com.devingo.app.acp.getBridgeDoctor
import com.devingo.app.acp.getBridgeEcoList
import com.devingo.app.acp.getBridgeEcoShow
import com.devingo.app.acp.getBridgeGitBranches
import com.devingo.app.acp.getBridgeGitStatus
import com.devingo.app.acp.getBridgeMcpList
import com.devingo.app.acp.getBridgeMcpLoginStatus
import com.devingo.app.acp.postBridgeFile
import com.devingo.app.acp.postBridgeFsList
import com.devingo.app.acp.postBridgeGitCheckout
import com.devingo.app.acp.postBridgeGitCommit
import com.devingo.app.acp.getBridgeGitDiff
import com.devingo.app.acp.postBridgeGitPull
import com.devingo.app.acp.postBridgeGitPush
import com.devingo.app.acp.postBridgeMcpAuthCallback
import com.devingo.app.acp.postBridgeMcpLogin
import com.devingo.app.acp.postBridgeMcpToggle
import com.devingo.app.acp.probeBridgeHealth
import com.devingo.app.notification.ActivitySnapshot
import com.devingo.app.notification.DONE_VISIBLE_MS
import com.devingo.app.notification.SessionStatus
import com.devingo.app.notification.aggregateActivity
import com.devingo.app.tailnet.TailnetManager
import com.devingo.app.tailnet.TailnetState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

/**
 * Application-level owner of the single ACP WebSocket. One instance per
 * process (held by [SessionService]); the chat ViewModel and the session
 * list only ever talk to the store/demux surface it exposes — never to the
 * socket itself.
 *
 * Responsibilities:
 *  - connect/initialize/`_devingo/hello`, auto-reconnect with backoff;
 *  - demultiplex inbound frames to the right [SessionStore] by sessionId;
 *  - host one store per visited session (transcript survives switching);
 *  - the shared `_devingo/sessions` cache + per-session badges;
 *  - cross-session alerts (permission while you're looking elsewhere).
 */
class ConnectionManager private constructor(private val app: Application) {

    /** Connection-level half of the UI state (merged into [UiState] by the VM). */
    data class ConnState(
        val phase: Phase = Phase.Idle,
        val statusText: String = "",
        val error: String? = null,
        val agentTitle: String? = null,
        val awaitingBrowserLogin: Boolean = false,
        val reconnecting: Boolean = false,
        /**
         * Wall-clock when the loop's next dial attempt fires — the floating
         * capsule reads it for its "重连中 (Ns)" countdown. Null while a dial
         * is actually in flight (nothing left to count down to).
         */
        val reconnectRetryAtMs: Long? = null,
        /**
         * The shared socket is established + handshaken — independent of
         * whether a session is bound (background sessions still stream).
         */
        val connected: Boolean = false,
        /**
         * Whether the agent's revert surface is usable — seeded from the
         * negotiated [agentCaps] at handshake; a `_cognition.ai/revert/…`
         * call returning method_not_found still flips it off (per-bridge —
         * the capability belongs to the resident devin build, not to one
         * session).
         */
        val revertSupported: Boolean = false,
        /** Same contract as [revertSupported], for `_cognition.ai/subagent/…`. */
        val subagentSupported: Boolean = false,
        /**
         * `_devingo/hello` advertised the W8.3 spawn-profile surface
         * (`_meta` agentType/refusalFallback on session/new|load). Optimistic
         * until hello answers — a hello failure can't tell old from new.
         */
        val agentTypesSupported: Boolean = true,
    )

    companion object {
        /** Reconnect backoff: 2s → 4s → … capped at 30s, jittered per wait. */
        private const val RECONNECT_BASE_DELAY_MS = 2_000L
        private const val RECONNECT_MAX_DELAY_MS = 30_000L
        /** `session/close` gets this long to answer before teardown proceeds. */
        private const val CLOSE_TIMEOUT_MS = 2_000L
        /** Cold-tunnel retry budget: a just-Running tsnet node's first peer
         *  dial pays the WireGuard handshake inside /healthz — well past the
         *  shared 1.5s probe budget. */
        private const val TAILNET_RETRY_PROBE_MS = 6_000L
        /** Transcript cache writes ride a debounce — one save per quiet stretch. */
        private const val CACHE_SAVE_DEBOUNCE_MS = 5_000L

        /** T6.7: volatile-only card updates (action/step churn) — 1/s per card. */
        private const val LIVE_STEP_THROTTLE_MS = 1_000L
        /** Draft persistence is per keystroke-burst, not per keystroke. */
        private const val DRAFT_SAVE_DEBOUNCE_MS = 500L
        private const val TAG = "ConnectionManager"
        /** Identifier this client reports in `_devingo/hello`. */
        private const val clientId = "devingo-android"

        @Volatile private var instance: ConnectionManager? = null

        /** Process-wide singleton — service/activity restarts reuse it. */
        fun get(app: Application): ConnectionManager =
            instance ?: synchronized(this) {
                instance ?: ConnectionManager(app.applicationContext as Application)
                    .also { instance = it }
            }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
    private val client = AcpClient(json)
    private val notifier = Notifier(app)
    private val cache = TranscriptCache(app, json)
    private val drafts = DraftStore(app)

    /** All session/connection work serializes here (the demux included). */
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // ---- exposed state ----------------------------------------------------

    private val _conn = MutableStateFlow(ConnState())
    val conn = _conn.asStateFlow()

    /**
     * The negotiated agent capability set (A7.1) — parsed from the
     * `initialize` result's `agentCapabilities._meta`; UI gating reads it.
     * Empty until the first handshake completes (all flags unsupported).
     */
    private val _agentCaps = MutableStateFlow(AgentCaps())
    val agentCaps = _agentCaps.asStateFlow()

    /** `_devingo/sessions` cache — null until the first successful load. */
    private val _sessions = MutableStateFlow<List<AcpSession>?>(null)
    val sessions = _sessions.asStateFlow()
    /**
     * Server-side content-search results (M9.1): the matched session list
     * with `excerpts` populated. Null = no active search — Home falls back
     * to the plain list + its client-side title filter.
     */
    private val _searchResults = MutableStateFlow<List<AcpSession>?>(null)
    val searchResults = _searchResults.asStateFlow()
    private val _sessionsLoading = MutableStateFlow(false)
    val sessionsLoading = _sessionsLoading.asStateFlow()
    private val _sessionsError = MutableStateFlow<String?>(null)
    val sessionsError = _sessionsError.asStateFlow()

    private val _badges = MutableStateFlow<Map<String, SessionBadge>>(emptyMap())
    val badges = _badges.asStateFlow()

    /**
     * Per-session pending-approval counts — summed into [pendingApprovals]
     * for the live notification's "N 个审批" surface. Updated by
     * [watchStore]; keyed so one store's queue contributes its real depth.
     */
    private val _permissionCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val pendingApprovals: StateFlow<Int> = _permissionCounts
        .map { it.values.sum() }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    /** The same total, synchronously — the broadcast answer path can't wait. */
    fun pendingApprovalCount(): Int =
        stores.values.sumOf { it.pendingPermissionCount.value }

    /**
     * Every live store's notification status — [watchStore] keeps one entry
     * per session so the persistent card can aggregate ALL sessions, not
     * just the one on screen (N6.3). Includes Idle entries: the aggregate's
     * zero-row hero fallback needs a title for the idle card.
     */
    private val _sessionStatuses =
        MutableStateFlow<Map<String, SessionStatus>>(emptyMap())
    internal val sessionStatuses = _sessionStatuses.asStateFlow()

    /**
     * The persistent card's aggregate payload: ordered rows + the hero
     * [LiveStatus] + relay-shaped extras. [collapseFinishedFor] names the
     * on-screen session whose finished card stays collapsed — the
     * foreground-only tweak MainActivity applies.
     */
    internal fun activitySnapshot(
        collapseFinishedFor: String? = null,
        pendingCount: Int = pendingApprovalCount(),
    ): ActivitySnapshot = aggregateActivity(
        statuses = _sessionStatuses.value,
        currentSessionId = _currentStore.value?.sessionId,
        pendingCount = pendingCount,
        collapseFinishedFor = collapseFinishedFor,
    )

    private var liveActivityPipelineJob: Job? = null

    /**
     * Application-scoped owner of the persistent notification's update chain.
     * The service survives Activity destruction, so this must not collect in
     * composition; repeated service restarts are idempotent.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    internal fun startLiveActivityPipeline() {
        if (liveActivityPipelineJob?.isActive == true) return
        val prefs = Prefs(app)
        liveActivityPipelineJob = scope.launch {
            combine(
                sessionStatuses,
                conn,
                pendingApprovals,
                prefs.settingsVersion,
            ) { _, conn, pendingCount, _ -> conn to pendingCount }
                .map { (conn, pendingCount) ->
                    if ((conn.connected || conn.reconnecting) && prefs.keepAlive) {
                        val collapseFor =
                            if (AppVisibility.isForeground && AppVisibility.chatVisible) {
                                AppVisibility.chatSessionId
                            } else {
                                null
                            }
                        activitySnapshot(collapseFor, pendingCount)
                            .withPromote(prefs.liveUpdates)
                    } else {
                        null
                    }
                }
                .flowOn(Dispatchers.Default)
                .filterNotNull()
                .distinctUntilChanged()
                .debounce(300)
                .collect { snapshot -> SessionService.update(app, snapshot) }
        }
    }

    /** Heads-up events for sessions other than the one on screen. */
    private val _alerts = MutableSharedFlow<SessionAlert>(extraBufferCapacity = 8)
    val alerts = _alerts.asSharedFlow()

    /** The store currently bound to the chat UI; null = Home. */
    private val _currentStore = MutableStateFlow<SessionStore?>(null)
    val currentStore = _currentStore.asStateFlow()

    /**
     * Which top-level screen is up — U6. Decoupled from [ConnState.phase]:
     * the socket dropping while a session is open changes the chat page's
     * connection banner, never the page.
     */
    val page = _currentStore
        .map { it?.let { s -> Page.Chat(s.sessionId) } ?: Page.Home }
        .stateIn(scope, SharingStarted.Eagerly, Page.Home)

    /** `/models` fallback list when the session reports no model picker. */
    private val _bridgeModels = MutableStateFlow<List<SessionModel>>(emptyList())
    val bridgeModels = _bridgeModels.asStateFlow()

    /** Persist-last-session hook wired by the VM to Prefs. */
    var onSessionReady: ((sessionId: String, cwd: String) -> Unit)? = null

    /** The open request in flight — drives the drawer row's switch spinner. */
    private val _openTarget = MutableStateFlow<OpenTarget?>(null)
    val openTarget = _openTarget.asStateFlow()

    // ---- internals --------------------------------------------------------

    // Session lookup/replacement is coordinated across connection, UI and
    // lifecycle coroutines; keep the maps concurrency-safe even though the
    // ordered event demux is the only seq-accounting path.
    private val stores = java.util.concurrent.ConcurrentHashMap<String, SessionStore>()
    private val storeWatchJobs = mutableMapOf<String, Job>()
    private val reattachJobs = mutableMapOf<String, Job>()
    private val resetReattachJobs = mutableMapOf<String, Job>()
    private val reloadJobs = mutableMapOf<String, Job>()
    /** `_seq`s seen before their store existed (session/new result frames). */
    private val seqStash = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private var openJob: Job? = null
    private var reconnectJob: Job? = null
    private var listJob: Job? = null
    private var searchJob: Job? = null
    /** Completed to cut short the reconnect loop's current backoff wait. */
    private var reconnectKick: CompletableDeferred<Unit>? = null
    /** Close reason of the last drop — reused when a kick restarts the loop. */
    private var dropDetail = "连接已断开"
    /** Serializes ensureSocket so a list refresh can't race a session open. */
    private val socketMutex = Mutex()
    @Volatile private var socketLive = false
    @Volatile private var intentionalDisconnect = false
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)

    private var lastHost = ""
    /** Candidate-list snapshot adopted with [lastHost] — detects a re-pair. */
    private var lastCandKey = ""
    /** The address the live socket actually dials (loopback for tailnet). */
    private var dialHost = ""
    private var lastToken: String? = null
    private var lastApiKey: String? = null
    private var pendingOpen: OpenTarget? = null
    private var pendingCwd = ""
    private var defaultCwd = ""
    private var canAuthenticate = false

    /**
     * Terminal reset-recovery failure: the bridge cannot serve the reset
     * replacement and no automatic retry can change that — surfaces as a
     * plain error instead of an infinite re-read loop.
     */
    private class ResetRecoveryUnavailableException(message: String) : Exception(message)

    init {
        client.requestHandler = { req -> routeRequest(req) }
        scope.launch { client.events.collect { route(it) } }
        // Network recovery/foregrounding cuts the reconnect wait short — a
        // process-lifetime registration, never unregistered (same lifetime
        // as this singleton). The callback thread differs; the handlers only
        // launch work onto `scope`.
        connectivity?.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = kickReconnect()

                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) {
                    // A LAN bridge answers before internet validation, but a
                    // captive portal only opens at VALIDATED — kick on both.
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        kickReconnect()
                    }
                }

                override fun onLost(network: Network) {
                    // Default network lost AND nothing else up = truly offline.
                    if (connectivity?.activeNetwork == null) onNetworkDown()
                }
            },
        )
    }

    // ---- connection -------------------------------------------------------

    /**
     * Point the manager at a different bridge: old epoch's stores die with
     * it. C5: another stored CANDIDATE of the same pairing (same token,
     * unchanged candidate list) is a new address for the same bridge —
     * adopted without an epoch drop so sessions survive a LAN↔tailnet
     * switch driven by [probeActiveHost].
     */
    private fun noteHost(host: String, token: String) {
        if (host.isNotBlank()) {
            val cand = Prefs(app).hostCandidates
            if (host != lastHost) {
                val sameBridge = token.isNotBlank() && token == lastToken &&
                    host in cand && cand.joinToString("|") == lastCandKey
                if (!sameBridge) {
                    // The socket may already be dead (socketLive false) while
                    // stores still wait on a reconnect — the epoch must drop
                    // either way or the old bridge's sessions would leak
                    // into the new host.
                    client.disconnect()
                    socketLive = false
                    dropEpoch()
                    // A different bridge may run a different devin build —
                    // drop the negotiated caps; the next initialize
                    // repopulates them.
                    _agentCaps.value = AgentCaps()
                    _conn.update { it.copy(revertSupported = false) }
                }
            }
            lastCandKey = cand.joinToString("|")
        }
        lastHost = host
        lastToken = token.ifBlank { null }
    }

    /** Cancel all work + drop every store; the caller closes the socket. */
    private fun dropEpoch() {
        intentionalDisconnect = true
        openJob?.cancel()
        reconnectJob?.cancel()
        listJob?.cancel()
        searchJob?.cancel()
        _searchResults.value = null
        _mcpServers.value = null
        _mcpServersError.value = null
        _mcpServersOutput.value = null
        _mcpAuthRequest.value = null
        stores.keys.toList().forEach { dropStore(it) }
    }

    /**
     * Establish the socket + ACP handshake when they aren't already up.
     * Idempotent on a live socket; the [socketMutex] keeps a concurrent list
     * refresh from superseding an in-flight session-open handshake. Returns
     * false on failure — [ConnState.error] already carries the reason.
     */
    private suspend fun ensureSocket(): Boolean = socketMutex.withLock {
        if (socketLive) return true
        if (lastHost.isBlank()) {
            // Cold-start entries (e.g. a notification tap as the app's first
            // action) never passed host/token — fall back to persisted prefs.
            // The candidate probe below resolves routing (incl. tailnet).
            val prefs = Prefs(app)
            val raw = prefs.host.trim()
            if (raw.isNotBlank()) {
                noteHost(raw, prefs.token.trim())
                lastApiKey = prefs.apiKey.trim().ifBlank { null }
            }
        }
        val token = lastToken
        if (lastHost.isBlank()) {
            _conn.update { it.copy(phase = Phase.Error, error = "未配置 bridge") }
            return false
        }
        reconnectJob?.cancel()
        reconnectJob = null
        try {
            _conn.update {
                it.copy(
                    phase = Phase.Checking,
                    statusText = "检查 bridge…",
                    error = null,
                    reconnecting = false,
                )
            }
            // C5: race every stored candidate — the first reachable one in
            // LAN-first order becomes the dial target (and active host).
            val dial = probeActiveHost()
            if (dial == null) {
                _conn.update {
                    it.copy(
                        phase = Phase.Error,
                        error = probeErrorText(),
                        connected = false,
                    )
                }
                return false
            }
            val health = runCatching { fetchBridgeHealth(healthUrl(dial), token) }
                .getOrNull()
            if (health != null && !health.devinFound) {
                _conn.update {
                    it.copy(phase = Phase.Error, error = "bridge 上找不到 devin CLI（${health.devin}）")
                }
                return false
            }
            defaultCwd = health?.defaultCwd.orEmpty()
            _conn.update { it.copy(phase = Phase.Connecting, statusText = "建立 WebSocket…") }
            intentionalDisconnect = false
            client.connect(wsUrl(dial), token)
            _conn.update { it.copy(statusText = "ACP 握手…") }
            val init = client.initialize()
            // Introduce ourselves to the gateway (attach/journal/…); the
            // app ships against _devingo/* but a stale bridge must not wedge
            // the connection over the hello alone.
            val helloCaps = runCatching { client.hello(clientId) }
                .onFailure { e -> Log.w(TAG, "_devingo/hello: ${e.message}") }
                .getOrNull()
                ?.get("capabilities") as? JsonObject
            // socketLive flips only once the handshake is done — a cancel
            // mid-handshake must not leave a believed-live half-init socket.
            socketLive = true
            canAuthenticate = init.authMethods.isNotEmpty()
            val caps = AgentCaps.from(init)
            _agentCaps.value = caps
            _conn.update {
                it.copy(
                    phase = Phase.Ready,
                    statusText = "",
                    agentTitle = init.agentInfo?.title ?: init.agentInfo?.name,
                    connected = true,
                    // No cognition.ai echo at all → pre-negotiation
                    // counterpart: stay optimistic and let -32601 decide.
                    revertSupported = !caps.metaNegotiated || caps.revert,
                    subagentSupported = !caps.metaNegotiated || caps.subagentSupport,
                    // Only an explicit agentTypes:true earns the mode menu —
                    // a missing or failed hello means a bridge that would
                    // forward the _meta and silently spawn a default agent.
                    agentTypesSupported =
                        (helloCaps?.get("agentTypes") as? JsonPrimitive)
                            ?.booleanOrNull == true,
                )
            }
            // Stores that outlived a dead socket (reconnect exhausted, or a
            // manual retry beat the loop) re-subscribe at their cursors.
            if (stores.isNotEmpty()) reattachStores()
            if (_bridgeModels.value.isEmpty()) loadBridgeModels()
            refreshSessions()
            return true
        } catch (e: CancellationException) {
            client.disconnect()
            socketLive = false
            throw e
        } catch (e: Exception) {
            // The socket may be live even though the handshake failed —
            // drop it or the next ensureSocket would skip straight past
            // initialize onto a half-broken connection.
            client.disconnect()
            socketLive = false
            _conn.update {
                it.copy(
                    phase = Phase.Error,
                    error = e.display(),
                    reconnecting = false,
                    connected = false,
                )
            }
            return false
        }
    }

    // ---- open / switch ------------------------------------------------------

    /**
     * The one entry point for "be in this session": ensures the socket, then
     * binds [resumeId] (or creates a session when null) — the same connection
     * serves Home, open, create, switch and delete.
     */
    fun connect(
        host: String,
        token: String,
        cwd: String,
        resumeSessionId: String? = null,
        apiKey: String? = null,
        agentType: AgentType = AgentType.Default,
    ) {
        noteHost(host, token)
        lastApiKey = apiKey?.trim()?.ifBlank { null }
        pendingOpen = OpenTarget(resumeSessionId, cwd, agentType)
        pendingCwd = cwd
        openJob?.cancel()
        openJob = scope.launch {
            try {
                if (!ensureSocket()) return@launch
                openOrCreate(resumeSessionId, cwd.ifBlank { defaultCwd }, agentType)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _conn.update {
                    it.copy(phase = Phase.Error, statusText = "", error = e.display())
                }
            }
        }
    }

    /**
     * Switch to an already-listed session (drawer/Home tap). Same socket.
     * [host]/[token] are the *current* prefs values — passing them lets a
     * settings-changed host drop the old epoch before the open.
     */
    fun openSession(
        sessionId: String,
        cwd: String? = null,
        host: String = "",
        token: String = "",
    ) {
        if (host.isNotBlank()) noteHost(host, token)
        // Bound AND subscribed = a genuine no-op re-tap. A bound-but-
        // unattached store (attach failed on a live socket) must fall
        // through so openOrCreate re-attaches it.
        val current = _currentStore.value
        if (current != null && current.sessionId == sessionId && current.attached) {
            current.unread.value = false
            return
        }
        val knownCwd = stores[sessionId]?.cwd
            ?: _sessions.value?.firstOrNull { it.sessionId == sessionId }?.cwd
        pendingOpen = OpenTarget(sessionId, cwd ?: knownCwd)
        pendingCwd = cwd ?: knownCwd.orEmpty()
        openJob?.cancel()
        openJob = scope.launch {
            try {
                if (!ensureSocket()) return@launch
                openOrCreate(sessionId, (cwd ?: knownCwd).orEmpty().ifBlank { defaultCwd })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _conn.update {
                    it.copy(phase = Phase.Error, statusText = "", error = e.display())
                }
            }
        }
    }

    /** Fresh session rooted at [cwd] (or the bridge default), spawned on
     *  [agentType]'s `devin acp` profile (W8.3 — Default = resident proc). */
    fun newSession(
        cwd: String? = null,
        host: String = "",
        token: String = "",
        agentType: AgentType = AgentType.Default,
    ) {
        if (host.isNotBlank()) noteHost(host, token)
        pendingOpen = OpenTarget(null, cwd, agentType)
        pendingCwd = cwd.orEmpty()
        openJob?.cancel()
        openJob = scope.launch {
            try {
                if (!ensureSocket()) return@launch
                openOrCreate(null, cwd.orEmpty().ifBlank { defaultCwd }, agentType)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _conn.update {
                    it.copy(phase = Phase.Error, statusText = "", error = e.display())
                }
            }
        }
    }

    private suspend fun openOrCreate(
        resumeId: String?,
        cwd: String,
        agentType: AgentType = AgentType.Default,
    ) {
        _openTarget.value = OpenTarget(resumeId, cwd, agentType)
        _conn.update { it.copy(phase = Phase.StartingSession, statusText = "打开会话…") }
        try {
            if (resumeId == null) {
                val s = client.newSession(
                    cwd,
                    agentType,
                    refusalFallback = Prefs(app).refusalFallbackModel,
                )
                Prefs(app).setAgentType(s.sessionId, agentType.wire)
                val store = createStore(s.sessionId, cwd)
                store.markSubscribed()
                store.applySessionConfig(s)
                store.append(Kind.System, "会话已建立 · $cwd", transport = true)
                bindStore(store)
                onSessionReady?.invoke(s.sessionId, cwd)
                refreshSessions()
            } else {
                val existing = stores[resumeId]
                if (existing != null) {
                    if (existing.attached) {
                        // Store stayed subscribed — transcript already live.
                        bindStore(existing)
                        onSessionReady?.invoke(resumeId, existing.cwd)
                        return
                    }
                    // Outlived a socket drop but never re-attached (the
                    // reconnect loop may have given up first): re-attach at
                    // the store's cursor instead of re-binding a deaf store.
                    bindStore(existing)
                    try {
                        attachRecovery(existing, announce = false)
                        existing.append(
                            Kind.System, "已重连并恢复会话", transport = true,
                        )
                    } catch (e: AcpException) {
                        if (e.isAuthError() && canAuthenticate) {
                            authenticateAndReopen()
                            return
                        }
                        throw e
                    }
                    _conn.update { it.copy(phase = Phase.Ready, statusText = "", error = null) }
                    onSessionReady?.invoke(resumeId, existing.cwd)
                    return
                }
                val store = createStore(resumeId, cwd)
                bindStore(store) // chat shows the replay streaming in
                try {
                    attachStore(store, announce = true)
                } catch (e: AcpException) {
                    if (e.isAuthError() && canAuthenticate) {
                        authenticateAndReopen()
                        return
                    }
                    dropStore(resumeId)
                    throw e
                }
                _conn.update { it.copy(phase = Phase.Ready, statusText = "", error = null) }
                onSessionReady?.invoke(resumeId, cwd)
            }
        } finally {
            _openTarget.value = null
        }
    }

    /** `_devingo/attach` → journal replay; `needLoad` falls back to session/load. */
    private suspend fun attachStore(
        store: SessionStore,
        announce: Boolean,
        replayFromSeq: Long? = null,
        replaceTranscript: Boolean = false,
    ) {
        store.attachMutex.withLock {
            val afterSeq = replayFromSeq ?: store.lastSeq
            val boundaryToken = store.beginReplay(afterSeq, replaceTranscript)
            try {
                val r = client.attach(
                    store.sessionId, afterSeq, store.cwd,
                    boundaryToken = boundaryToken,
                )
                // The response continuation can overtake frames that the bridge
                // wrote after it. Wait for the client-side ordered boundary so
                // deferred frames are split exactly at the response's wire
                // position before endReplay/drainDeferred runs.
                store.awaitAttachResponseBoundary(boundaryToken)
                // A session_deleted frame ordered before this response may
                // already have dropped/replaced the store. Continuing would
                // revive transcript state nobody owns; end this attempt and
                // let the deletion stand.
                if (stores[store.sessionId] !== store) {
                    throw CancellationException("session store replaced during attach")
                }
                if (r.needLoad) {
                    // needLoad + reset: even the fresh epoch no longer fits
                    // the bridge's ring — the replacement this client needs
                    // is unservable, and another session/load would only
                    // mint the next oversized epoch. Terminal: surface it
                    // instead of retrying forever. A plain needLoad (first
                    // epoch truncation, bridge state loss) still recovers
                    // through an ordinary session/load.
                    if (r.reset) {
                        throw ResetRecoveryUnavailableException(
                            "重置后的历史超出 bridge 可回放范围，请升级/重启 bridge 或手动重新加载会话",
                        )
                    }
                    loadInto(store, r.running, r.turnStartedAt)
                } else {
                    store.markAttached(r)
                }
                // The pending reset clears when the replacement backlog
                // commits inside the store — not here, where a mid-backlog
                // disconnect could still lose it.
                if (announce) {
                    store.append(
                        Kind.System, "会话已恢复 · ${store.cwd}",
                        transport = true,
                    )
                }
            } finally {
                store.endReplay()
                // Usually empty — a frame only parks here when it arrived
                // (we were already subscribed) while the attach RPC was in
                // flight AND the backlog didn't cover it (seq past the
                // replayed cursor). Those are real live traffic, re-routed
                // in order; a failed attach drops them so a later attach
                // can re-cover them from the journal instead of consuming
                // them twice.
                store.drainDeferred().forEach { route(it) }
            }
        }
    }

    /** Recovery attach: a pending epoch reset always re-reads from zero first. */
    private suspend fun attachRecovery(store: SessionStore, announce: Boolean) {
        if (store.resetReplayPending) {
            attachStore(
                store,
                announce = announce,
                replayFromSeq = 0,
                replaceTranscript = true,
            )
        } else {
            attachStore(store, announce = announce)
        }
    }

    /** `session/load` replay (journal no longer reaches back far enough).
     *  [running]/[turnStartedAtMs] are the attach result's hub-side turn
     *  state — the load response itself doesn't carry it. */
    private suspend fun loadInto(
        store: SessionStore,
        running: Boolean,
        turnStartedAtMs: Long? = null,
    ) {
        store.beginLoad()
        // Re-declare the session's spawn profile (W8.3): a hub-unknown sid
        // (idle evict, bridge restart) would otherwise silently land on the
        // resident default agent and lose refusalFallback too.
        val prefs = Prefs(app)
        val profile = AgentType.entries.firstOrNull {
            it.wire == prefs.agentTypeFor(store.sessionId)
        } ?: AgentType.Default
        val r = client.loadSession(
            store.sessionId, store.cwd,
            agentType = profile,
            refusalFallback = prefs.refusalFallbackModel,
        )
        store.finishLoad(r, running, turnStartedAtMs)
    }

    private suspend fun createStore(sessionId: String, cwd: String): SessionStore {
        val store = SessionStore(
            sessionId = sessionId,
            cwd = cwd,
            client = client,
            json = json,
            notifier = notifier,
            scope = CoroutineScope(
                scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]),
            ),
            onSessionReady = { sid, c -> onSessionReady?.invoke(sid, c) },
            onRevertUnsupported = {
                _conn.update { it.copy(revertSupported = false) }
                _agentCaps.update { it.copy(revert = false) }
            },
            onSubagentUnsupported = {
                _conn.update { it.copy(subagentSupported = false) }
                _agentCaps.update { it.copy(subagentSupport = false) }
            },
            // Read at call time so a re-dialed host/token is picked up.
            workspaceFileWriter = { path, content ->
                postBridgeFile(healthUrl(dialHost), lastToken, sessionId, path, content)
            },
            gitDiffFetcher = { mode ->
                getBridgeGitDiff(healthUrl(dialHost), lastToken, sessionId, cwd, mode)
            },
            workspaceFileLister = {
                postBridgeFsList(healthUrl(dialHost), lastToken, sessionId)
            },
            workspaceSearcher = { query ->
                getBridgeFsSearch(healthUrl(dialHost), lastToken, sessionId, query)
            },
            // W8.2: the Git sheet's status/branches and mutations, bound
            // to this session's recorded cwd.
            gitStatusFetcher = {
                getBridgeGitStatus(healthUrl(dialHost), lastToken, sessionId, cwd)
            },
            gitBranchesLister = {
                getBridgeGitBranches(healthUrl(dialHost), lastToken, sessionId, cwd)
            },
            gitCheckoutRunner = { branch, create ->
                postBridgeGitCheckout(
                    healthUrl(dialHost), lastToken, sessionId, cwd, branch, create)
            },
            gitCommitter = { files, message, create ->
                postBridgeGitCommit(
                    healthUrl(dialHost), lastToken, sessionId, cwd,
                    files, message, create)
            },
            gitPusher = {
                postBridgeGitPush(healthUrl(dialHost), lastToken, sessionId, cwd)
            },
            gitPuller = {
                postBridgeGitPull(healthUrl(dialHost), lastToken, sessionId, cwd)
            },
            workspaceDirLister = { path ->
                getBridgeFsTree(healthUrl(dialHost), lastToken, sessionId, cwd, path)
            },
            workspaceFileReader = { path ->
                getBridgeFsRead(healthUrl(dialHost), lastToken, sessionId, cwd, path)
            },
            // `!` shell prompts ride the negotiated surface (A7.6): absent
            // a meta echo assume support, like revertSupported.
            userShellCommandsEnabled = {
                val caps = _agentCaps.value
                !caps.metaNegotiated || caps.userShellCommand
            },
        )
        store.onReplayAborted = {
            val current = storeFor(sessionId)
            if (current === store && socketLive) {
                // The backlog stream is wedged. Re-attaching on the same
                // socket would race the dead generation's tail still draining
                // off it, so cycle the socket: the tail dies with the
                // connection and the reconnect loop re-attaches every store
                // at its rewound cursor. The store's own stale-generation
                // fence covers frames already read off the old socket.
                Log.w(TAG, "attach backlog incomplete for $sessionId; cycling socket")
                client.disconnect()
                onSocketDropped("会话回放不完整")
            }
        }
        // U7: show the last cached transcript right away — the attach replay
        // aligns it with the hub behind the staged commit.
        cache.load(sessionId)
            ?.takeIf { it.host == lastHost }
            ?.let { store.restoreFromCache(it) }
        // C6: a draft that outlived the process comes back with the session
        // — and the verbatim mention refs its spaced paths need (W8.1).
        drafts.load(sessionId)?.let(store::setDraft)
        store.setMentionRefHints(drafts.loadRefs(sessionId))
        seqStash.remove(sessionId)?.let { store.seedSeq(it) }
        stores[sessionId] = store
        watchStore(store)
        return store
    }

    private fun bindStore(store: SessionStore) {
        // The session going off-screen gets its transcript cached — the
        // next open renders it before the attach replay lands.
        _currentStore.value?.takeIf { it !== store }?.let { prev ->
            scope.launch { cache.save(prev.cacheSnapshot(lastHost)) }
        }
        _currentStore.value = store
        store.unread.value = false
        _conn.update { it.copy(phase = Phase.Ready, statusText = "", error = null) }
    }

    /**
     * Tear down a session's store. [gone] means the session no longer exists
     * server-side — only then is it also filtered out of the cached list;
     * epoch teardowns and attach failures must not flicker the list.
     */
    private fun dropStore(sessionId: String, gone: Boolean = false) {
        val store = stores.remove(sessionId) ?: return
        storeWatchJobs.remove(sessionId)?.cancel()
        reattachJobs.remove(sessionId)?.cancel()
        resetReattachJobs.remove(sessionId)?.cancel()
        reloadJobs.remove(sessionId)?.cancel()
        if (gone) {
            scope.launch { cache.remove(sessionId) }
            scope.launch { runCatching { drafts.remove(sessionId) } }
        } else {
            scope.launch { cache.save(store.cacheSnapshot(lastHost)) }
            // The cancelled draft watcher's debounce may hold the newest
            // text — flush it now so the drop loses nothing. The session
            // still exists hub-side, so its draft does too.
            scope.launch {
                runCatching {
                    drafts.save(
                        sessionId, store.draft.value, store.mentionRefHintsSnapshot(),
                    )
                }
            }
        }
        store.drop()
        seqStash.remove(sessionId)
        // Non-delete drops leave the hub hosting (and fanning out to) the
        // session — unsubscribe so the subscription doesn't ghost on.
        if (!gone && socketLive) {
            scope.launch { runCatching { client.detach(sessionId) } }
        }
        _badges.update { it - sessionId }
        _permissionCounts.update { it - sessionId }
        _sessionStatuses.update { it - sessionId }
        if (gone) _sessions.update { list -> list?.filterNot { it.sessionId == sessionId } }
        if (_currentStore.value === store) {
            _currentStore.value = null
        }
    }

    /** The store hosting [sessionId], when it's subscribed this epoch. */
    fun storeFor(sessionId: String): SessionStore? = stores[sessionId]

    /** Unbind without unsubscribing — the session keeps running off-screen. */
    fun leaveSession() {
        val leaving = _currentStore.value ?: return
        _currentStore.value = null
        scope.launch { cache.save(leaving.cacheSnapshot(lastHost)) }
    }

    /** Re-attach to repair a journal gap or a non-reset session_resync hint. */
    private fun reattach(store: SessionStore) {
        if (!socketLive) return // the reconnect loop re-attaches everything
        // A replacement re-read supersedes every incremental repair; never
        // run the two shapes in parallel behind the store's attach mutex.
        if (store.resetReplayPending || resetReattachJobs[store.sessionId]?.isActive == true) {
            reattachReset(store)
            return
        }
        if (reattachJobs[store.sessionId]?.isActive == true) return
        reattachJobs[store.sessionId] = scope.launch {
            try {
                attachRecovery(store, announce = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "reattach ${store.sessionId}: ${e.message}")
                if (store.resetReplayPending && socketLive) reattachReset(store)
            }
        }
    }

    /**
     * A committed load reset supersedes the whole local transcript. Re-read
     * the fresh journal epoch from afterSeq=0; never fall back to
     * session/load here, which would reset the bridge journal yet again.
     * The pending flag is set before scheduling so a socket drop or an
     * attach failure cannot make the reset requirement disappear.
     */
    private fun reattachReset(store: SessionStore) {
        store.markResetReplayPending()
        if (!socketLive) return
        if (resetReattachJobs[store.sessionId]?.isActive == true) return
        // A plain incremental reattach is superseded by the replacement read.
        reattachJobs.remove(store.sessionId)?.cancel()
        resetReattachJobs[store.sessionId] = scope.launch {
            var backoff = RECONNECT_BASE_DELAY_MS
            var failures = 0
            try {
                while (socketLive && stores[store.sessionId] === store && store.resetReplayPending) {
                    try {
                        attachStore(
                            store,
                            announce = false,
                            replayFromSeq = 0,
                            replaceTranscript = true,
                        )
                        // The replacement backlog commit owns clearing
                        // resetReplayPending; the loop re-checks that durable
                        // flag before any further attempt.
                        return@launch
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!socketLive || stores[store.sessionId] !== store ||
                            !store.resetReplayPending
                        ) {
                            return@launch
                        }
                        if (e is ResetRecoveryUnavailableException) {
                            val msg = "会话重置恢复失败: ${e.message}"
                            Log.w(TAG, msg)
                            store.append(Kind.Error, msg, transport = true)
                            return@launch
                        }
                        failures++
                        val msg = "reset reattach ${store.sessionId} failed " +
                            "(attempt $failures), retrying in ${backoff / 1000}s: ${e.message}"
                        if (failures == 1) Log.w(TAG, msg) else Log.d(TAG, msg)
                        delay(backoff)
                        backoff = (backoff * 2).coerceAtMost(RECONNECT_MAX_DELAY_MS)
                    }
                }
            } finally {
                // A socket-drop cleanup cancels and clears this job while a
                // reconnect may already have installed its replacement; only
                // remove the map entry that still points at THIS coroutine.
                resetReattachJobs.remove(store.sessionId, coroutineContext[Job])
            }
        }
    }

    /**
     * A7.5: rebuild the transcript after a server-side history rewind
     * (`revert/execute`, ours or a peer client's). The attach journal only
     * appends, so a `session/load` replay is the only way to drop rows.
     */
    fun requestTranscriptReload(store: SessionStore) {
        if (!socketLive) return
        if (reloadJobs[store.sessionId]?.isActive == true) return
        reloadJobs[store.sessionId] = scope.launch {
            try {
                store.attachMutex.withLock {
                    store.beginReplay()
                    try {
                        // session/load doesn't carry the turn state — keep the
                        // one the store currently shows so a running turn
                        // survives the rebuild.
                        loadInto(store, store.ui.value.running)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "transcript reload ${store.sessionId}: ${e.message}")
                    } finally {
                        store.endReplay()
                        store.drainDeferred().forEach { route(it) }
                    }
                }
            } finally {
                // Dead jobs mustn't park in the map — the dedup check needs
                // isActive, and a stale entry would hide it forever.
                reloadJobs.remove(store.sessionId)
            }
        }
    }

    // ---- session list -------------------------------------------------------

    /**
     * Refresh the `_devingo/sessions` cache. Cancellation-aware: a newer call
     * supersedes the in-flight one (the hub also collapses concurrent list
     * calls per client).
     */
    fun refreshSessions(cwd: String? = null) {
        if (!socketLive) return
        listJob?.cancel()
        listJob = scope.launch {
            _sessionsLoading.value = true
            _sessionsError.value = null
            try {
                val list = client.devingoSessions(cwd?.ifBlank { null })
                _sessions.value = list
                mergeBadgesFromList(list)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sessionsError.value = e.display()
            } finally {
                _sessionsLoading.value = false
            }
        }
    }

    /**
     * Connect (if needed) then refresh — Home's boot path when no socket
     * exists yet. Runs on the list job so it never cancels a session open.
     */
    fun connectAndRefresh(host: String, token: String) {
        noteHost(host, token)
        listJob?.cancel()
        listJob = scope.launch {
            _sessionsLoading.value = true
            _sessionsError.value = null
            try {
                if (ensureSocket()) {
                    val list = client.devingoSessions(null)
                    _sessions.value = list
                    mergeBadgesFromList(list)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sessionsError.value = e.display()
            } finally {
                _sessionsLoading.value = false
            }
        }
    }

    /** List overlay for sessions without a local store; stores win live. */
    private fun mergeBadgesFromList(list: List<AcpSession>) {
        val keep = list.map { it.sessionId }.toSet() + stores.keys
        _badges.update { cur ->
            cur.filterKeys { it in keep }.toMutableMap().apply {
                list.forEach { s ->
                    if (stores[s.sessionId] == null) {
                        put(
                            s.sessionId,
                            SessionBadge(
                                pendingPermission = s.pendingPermission,
                                running = s.running,
                            ),
                        )
                    }
                }
            }
        }
    }

    /** Track a store's live flags into the badge map for the drawer, and
     *  debounce-save its transcript so a later open renders instantly. */
    @OptIn(
        kotlinx.coroutines.FlowPreview::class,
        kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    )
    private fun watchStore(store: SessionStore) {
        storeWatchJobs[store.sessionId] = scope.launch {
            launch {
                combine(
                    store.pendingPermission,
                    store.pendingElicitation,
                    store.pendingSecret,
                    store.ui,
                    store.unread,
                ) { p, e, s, u, unread ->
                    SessionBadge(
                        pendingPermission = p != null,
                        pendingInput = e != null || s != null,
                        running = u.running,
                        unread = unread,
                    )
                }.collect { b ->
                    _badges.update { it + (store.sessionId to b) }
                }
            }
            launch {
                // A needs-user card on an off-screen session alerts once per
                // pending→present transition — unparseable forms never push,
                // attach re-deliveries keep the state true and don't re-fire.
                combine(
                    store.pendingPermission,
                    store.pendingElicitation,
                    store.pendingSecret,
                ) { p, e, s -> Triple(p != null, e != null, s != null) }
                    .distinctUntilChanged()
                    .collect { (hasP, hasE, hasS) ->
                        if (!hasP && !hasE && !hasS) return@collect
                        if (store === _currentStore.value) return@collect
                        val needsUser = when {
                            hasP -> "需要你的授权"
                            hasS -> "需要你提供密钥"
                            else -> "有问题需要你回答"
                        }
                        val title =
                            store.ui.value.sessionTitle?.takeIf { it.isNotBlank() }
                                ?: store.cwd
                                    .substringAfterLast('/')
                                    .substringAfterLast('\\')
                        _alerts.tryEmit(
                            SessionAlert(store.sessionId, "「$title」$needsUser"),
                        )
                    }
            }
            launch {
                combine(
                    store.pendingPermissionCount,
                    store.pendingElicitationCount,
                    store.pendingSecretCount,
                ) { p, e, s -> p + e + s }.collect { n ->
                    _permissionCounts.update {
                        if (n == 0) it - store.sessionId else it + (store.sessionId to n)
                    }
                }
            }
            launch {
                store.messages.debounce(CACHE_SAVE_DEBOUNCE_MS).collect {
                    runCatching { cache.save(store.cacheSnapshot(lastHost)) }
                }
            }
            launch {
                store.draft.debounce(DRAFT_SAVE_DEBOUNCE_MS).collect {
                    runCatching {
                        drafts.save(
                            store.sessionId, it, store.mentionRefHintsSnapshot(),
                        )
                    }
                }
            }
            launch {
                // N6.3: this store's own LiveStatus for the aggregated
                // notification — the turnStart/finish edge tracking that
                // used to run in MainActivity for the bound session alone,
                // so a background session's card reflects ITS turn.
                var turnStart = 0L
                var wasRunning = false
                var finished: LiveStatus.State? = null
                var finishedAt = 0L
                // A running turn watched die to a socket drop (not to a real
                // end): on an old bridge without turnStartedAt, the preserved
                // local start is still the best clock the next edge can use.
                var droppedMidTurn = false
                combine(
                    combine(store.ui, store.queuedPrompts) { u, q -> u to q.size },
                    store.transcript,
                    store.pendingPermission,
                    store.pendingElicitation,
                    _conn.map { Triple(it.reconnecting, it.phase, it.error) }
                        .distinctUntilChanged(),
                ) { (u, queued), m, p, e, (reconnecting, connPhase, connError) ->
                    if (u.running && !wasRunning) {
                        // C1/T6.2: the hub's turnStartedAt is the real 0→1
                        // wall-clock — it predates this observation and
                        // survives reconnects. Without it, a turn that only
                        // lost its socket mid-run keeps the local start.
                        turnStart = u.turnStartedAtMs.takeIf { it > 0 }
                            ?: if (droppedMidTurn) {
                                turnStart
                            } else {
                                System.currentTimeMillis()
                            }
                        finished = null
                        droppedMidTurn = false
                    }
                    if (!u.running && wasRunning) {
                        if (reconnecting) {
                            // Disconnect artifact, not a turn end — no fake
                            // Done card, and the local start stays put for
                            // the (old-bridge) resuming turn.
                            droppedMidTurn = true
                        } else {
                            finished = if (connPhase == Phase.Error ||
                                !connError.isNullOrBlank()
                            ) {
                                LiveStatus.State.Failed
                            } else {
                                LiveStatus.State.Done
                            }
                            finishedAt = System.currentTimeMillis()
                            droppedMidTurn = false
                        }
                    }
                    if (u.attached && !reconnecting) {
                        // The attach result has spoken: a dropped turn that
                        // did not resume really ended during the outage —
                        // its preserved local start must not leak into the
                        // NEXT turn's rising edge.
                        droppedMidTurn = false
                    }
                    wasRunning = u.running
                    // The card only lives for DONE_VISIBLE_MS; expiry is
                    // evaluated lazily on emission, like before.
                    if (finished != null &&
                        System.currentTimeMillis() - finishedAt >= DONE_VISIBLE_MS
                    ) {
                        finished = null
                    }
                    val project = store.cwd
                        .substringAfterLast('/')
                        .substringAfterLast('\\')
                    // C7: fold the transcript here (Default via flowOn below)
                    // so deriveLiveStatus never scans the message list.
                    val summary = liveSummaryOf(m, queued)
                    SessionStatus(
                        status = deriveLiveStatus(
                            ui = UiState(
                                sessionId = store.sessionId,
                                sessionTitle = u.sessionTitle?.takeIf { it.isNotBlank() }
                                    ?: project,
                                running = u.running,
                                reconnecting = reconnecting,
                            ),
                            runningDetail = m.runningDetail,
                            summary = summary,
                            pendingPermission = p,
                            pendingElicitation = e,
                            turnStartedAtMillis = turnStart,
                            finished = finished,
                            finishedElapsedMs = if (finished != null && turnStart > 0) {
                                finishedAt - turnStart
                            } else {
                                0L
                            },
                        ),
                        project = project,
                        finishedAtMillis = if (finished != null) finishedAt else 0L,
                    )
                }
                    .flowOn(Dispatchers.Default)
                    .distinctUntilChanged()
                    .throttleVolatileEmissions(LIVE_STEP_THROTTLE_MS)
                    .collect { status ->
                        _sessionStatuses.update { it + (store.sessionId to status) }
                    }
            }
        }
    }

    /**
     * Snapshot every live store — called when the app goes to background.
     * Drafts flush too: a process killed inside the debounce window still
     * keeps the text typed moments before.
     */
    fun persistCaches() {
        stores.values.forEach { s ->
            scope.launch { runCatching { cache.save(s.cacheSnapshot(lastHost)) } }
            scope.launch {
                runCatching {
                    drafts.save(
                        s.sessionId, s.draft.value, s.mentionRefHintsSnapshot(),
                    )
                }
            }
        }
    }

    /** `session/delete` over the shared socket; updates the cache on success. */
    suspend fun deleteSession(sessionId: String) {
        client.deleteSession(sessionId)
        dropStore(sessionId, gone = true)
    }

    /**
     * `_cognition.ai/session/rename` (M9.1) — mirrors the new title into the
     * shared list cache and the live store's header. Error text on failure,
     * null on success (the UI's snackbar path, like [forceCloseSession]).
     */
    suspend fun renameSession(sessionId: String, title: String): String? = try {
        client.renameSession(sessionId, title)
        _sessions.update { list ->
            list?.map { if (it.sessionId == sessionId) it.copy(title = title) else it }
        }
        _searchResults.update { list ->
            list?.map { if (it.sessionId == sessionId) it.copy(title = title) else it }
        }
        stores[sessionId]?.setTitleLocal(title)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.display()
    }

    /**
     * `session/close` with `_meta["cognition.ai/force"]` — evicts the lock a
     * peer client holds so a tap on a locked row can proceed to load (M9.1).
     * Error text on failure — a failed force-close means the lock is held
     * hard and the caller must NOT attempt the open anyway.
     */
    suspend fun forceCloseSession(sessionId: String): String? = try {
        client.closeSession(sessionId, force = true)
        // Clear the lock on the cached row too — otherwise it keeps
        // showing 占用中 until the next refresh and re-prompts takeover.
        _sessions.update { list ->
            list?.map {
                if (it.sessionId == sessionId) it.copy(
                    isLocked = false,
                    lockHolderClient = null,
                    lockHolderPid = null,
                ) else it
            }
        }
        _searchResults.update { list ->
            list?.map {
                if (it.sessionId == sessionId) it.copy(
                    isLocked = false,
                    lockHolderClient = null,
                    lockHolderPid = null,
                ) else it
            }
        }
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.display()
    }

    /**
     * `_devingo/sessions?contentSearch` — the server-side full-text search
     * behind Home's search box (M9.1), used when the agent negotiated
     * `cognition.ai/sessionListContentSearch`. Each call supersedes the
     * in-flight one; a blank [query] disarms it and a failure degrades to
     * the client-side title filter (results = null).
     */
    fun searchSessions(query: String) {
        searchJob?.cancel()
        // Drop the previous query's answer up front — stale excerpts
        // rendering under a newer query reads as a match.
        _searchResults.value = null
        if (query.isBlank() || !socketLive) {
            return
        }
        searchJob = scope.launch {
            try {
                _searchResults.value = client.devingoSessions(contentSearch = query)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _searchResults.value = null
            }
        }
    }

    // ---- disconnect / reconnect ----------------------------------------------

    /** Intentional full disconnect (chat menu) — drops the socket and stores. */
    fun disconnect() {
        // Flag the socket dead up front: the teardown below closes it, so
        // per-store detaches during dropEpoch would only race a dying wire —
        // the close itself releases every subscription hub-side.
        socketLive = false
        // Tell the agent to release the session lock before the socket dies —
        // the disconnect lands after it in the same coroutine.
        val sid = _currentStore.value?.sessionId
        scope.launch {
            if (sid != null) {
                runCatching { withTimeoutOrNull(CLOSE_TIMEOUT_MS) { client.closeSession(sid) } }
            }
            client.disconnect()
        }
        pendingOpen = null
        dropEpoch()
        _conn.value = ConnState()
        _agentCaps.value = AgentCaps()
    }

    private fun onSocketDropped(reason: String) {
        socketLive = false
        // Reset retry sleeps must not survive into the reconnect: recovery is
        // re-armed by reattachStores/attachRecovery on the fresh socket.
        resetReattachJobs.values.forEach { it.cancel() }
        resetReattachJobs.clear()
        if (intentionalDisconnect) return
        // e.g. "连接已断开 (1011): devin acp exited" — the wire close detail
        // is why the socket dropped, so it belongs on screen (B3).
        val detail = reason.ifBlank { "连接已断开" }
        dropDetail = detail
        // Conn state lands BEFORE the stores' running=false edges — the
        // live-activity watcher must read that edge as a disconnect artifact
        // (T6.2), not as the turn finishing (a false "已完成" card).
        if (lastHost.isBlank()) {
            _conn.update {
                it.copy(
                    phase = Phase.Error,
                    statusText = detail,
                    error = reason,
                    reconnecting = false,
                    connected = false,
                )
            }
            stores.values.forEach { it.onDisconnected(detail) }
            return
        }
        _conn.update {
            it.copy(
                reconnecting = true,
                connected = false,
                statusText = detail,
            )
        }
        stores.values.forEach { it.onDisconnected(detail) }
        startReconnectLoop(detail, immediate = false)
    }

    /**
     * Reconnect cycle after the socket went down: unlimited attempts —
     * the foreground service keeps the process alive in the background, so
     * the loop only stops on success, a manual retry (ensureSocket cancels
     * it) or an intentional disconnect/epoch drop. Backoff is exponential
     * (2s → 30s cap) with equal jitter, and each wait can be cut short by a
     * recovery kick (network regained, app foregrounded). [immediate]
     * skips the wait before the first attempt — used by kicks that start
     * the loop for a socket that died outside the drop path (e.g. a failed
     * ensureSocket while the network was down).
     */
    private fun startReconnectLoop(detail: String, immediate: Boolean) {
        if (reconnectJob?.isActive == true) return
        _conn.update {
            it.copy(
                reconnecting = true,
                connected = false,
                statusText = detail,
            )
        }
        reconnectJob = scope.launch {
            var backoff = RECONNECT_BASE_DELAY_MS
            var attempt = 0
            while (true) {
                attempt++
                _conn.update {
                    it.copy(statusText = "$detail · 重连中（第 $attempt 次）…")
                }
                if (attempt > 1 || !immediate) {
                    // Equal jitter on half the backoff; a kick completes
                    // `reconnectKick` and short-circuits the wait — no
                    // cancel/relaunch race with an in-flight connect.
                    val kick = CompletableDeferred<Unit>()
                    reconnectKick = kick
                    try {
                        val waitMs = backoff / 2 + Random.nextLong(backoff / 2 + 1)
                        _conn.update {
                            it.copy(
                                reconnectRetryAtMs =
                                    System.currentTimeMillis() + waitMs,
                            )
                        }
                        withTimeoutOrNull(waitMs) { kick.await() }
                    } finally {
                        reconnectKick = null
                        _conn.update { it.copy(reconnectRetryAtMs = null) }
                    }
                }
                try {
                    // C5: re-probe candidates every attempt — a drop may
                    // mean the network changed and another address now
                    // answers first (LAN back, or only tailnet left).
                    val dial = probeActiveHost()
                        ?: throw AcpException("bridge 不可达")
                    client.connect(wsUrl(dial), lastToken)
                    val init = client.initialize()
                    val helloCaps = runCatching { client.hello(clientId) }
                        .getOrNull()
                        ?.get("capabilities") as? JsonObject
                    // Live only once the handshake completed — a cancel
                    // mid-handshake must not leave a believed-live socket.
                    socketLive = true
                    val caps = AgentCaps.from(init)
                    _agentCaps.value = caps
                    _conn.update {
                        it.copy(
                            phase = if (_currentStore.value != null) Phase.Ready else it.phase,
                            statusText = "",
                            error = null,
                            reconnecting = false,
                            reconnectRetryAtMs = null,
                            connected = true,
                            // Same stale-bridge fallback as ensureSocket.
                            revertSupported = !caps.metaNegotiated || caps.revert,
                            subagentSupported = !caps.metaNegotiated ||
                                caps.subagentSupport,
                            agentTypesSupported =
                                (helloCaps?.get("agentTypes") as? JsonPrimitive)
                                    ?.booleanOrNull == true,
                        )
                    }
                    // Re-attach every store at its journal cursor — the
                    // replayed gap lands as ordinary events.
                    reattachStores()
                    refreshSessions()
                    return@launch
                } catch (e: CancellationException) {
                    client.disconnect()
                    socketLive = false
                    throw e
                } catch (e: Exception) {
                    // A post-connect failure can leave the socket open —
                    // close it or the next attempt orphans it bridge-side.
                    client.disconnect()
                    socketLive = false
                }
                backoff = (backoff * 2).coerceAtMost(RECONNECT_MAX_DELAY_MS)
            }
        }
    }

    /**
     * Recovery hint — the network regained a usable route, the app came
     * back to the foreground, or the user tapped the floating capsule's
     * retry: if the socket is down and shouldn't stay that way, retry NOW
     * instead of waiting out the backoff. A connect already in flight
     * (socketMutex held by ensureSocket) is left alone rather than raced.
     */
    internal fun kickReconnect() {
        scope.launch {
            if (socketLive || intentionalDisconnect || lastHost.isBlank()) return@launch
            if (socketMutex.isLocked) return@launch
            if (reconnectJob?.isActive == true) {
                reconnectKick?.complete(Unit) // parked in a backoff wait — cut it
            } else {
                startReconnectLoop(dropDetail, immediate = true)
            }
        }
    }

    /** App returned to the foreground — same recovery hint as network regain. */
    fun onAppForeground() = kickReconnect()

    /** The last network went away: say so while the reconnect banner is up. */
    private fun onNetworkDown() {
        scope.launch {
            if (socketLive || intentionalDisconnect || !_conn.value.reconnecting) return@launch
            _conn.update { it.copy(statusText = "无网络，等待网络恢复…") }
        }
    }

    /**
     * Re-attach every store at its journal cursor (socket recovery paths —
     * the reconnect loop and ensureSocket when stores outlived a drop).
     * A store whose attach fails keeps its transcript and stays flagged
     * unattached so the next open/reattach retries it — only an explicit
     * session_deleted/session/delete may drop a store, not a transient
     * attach error.
     */
    private suspend fun reattachStores() {
        for (store in stores.values) {
            if (store.attached) continue
            try {
                attachRecovery(store, announce = false)
                store.append(Kind.System, "已重连并恢复会话", transport = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "reattach ${store.sessionId}: ${e.message}")
                store.append(
                    Kind.System, "会话恢复失败: ${e.display()}",
                    transport = true,
                )
                // A terminal reset-recovery failure already reported itself
                // and must not spin the retry loop back up.
                if (e !is ResetRecoveryUnavailableException &&
                    store.resetReplayPending && socketLive
                ) {
                    reattachReset(store)
                }
            }
        }
    }

    // ---- authenticate --------------------------------------------------------

    /** Manual/forced login — retries the pending open afterwards. */
    fun authenticate() {
        val apiKey = lastApiKey
        openJob?.cancel()
        openJob = scope.launch {
            try {
                if (apiKey != null) {
                    _conn.update {
                        it.copy(phase = Phase.Authenticating, statusText = "API key 登录中…")
                    }
                    client.authenticate("devin-browser", apiKey)
                } else {
                    _conn.update {
                        it.copy(
                            phase = Phase.Authenticating,
                            awaitingBrowserLogin = true,
                            statusText = "等待在电脑浏览器中完成登录…",
                        )
                    }
                    client.authenticate("devin-browser")
                }
                _conn.update { it.copy(awaitingBrowserLogin = false) }
                val target = pendingOpen
                if (target != null) {
                    _conn.update {
                        it.copy(phase = Phase.StartingSession, statusText = "已登录，打开会话…")
                    }
                    openOrCreate(
                        target.sessionId,
                        target.cwd.orEmpty().ifBlank { defaultCwd },
                        target.agentType,
                    )
                } else {
                    _conn.update { it.copy(phase = Phase.Ready, statusText = "") }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _conn.update {
                    it.copy(
                        phase = Phase.Error,
                        awaitingBrowserLogin = false,
                        error = "认证失败: ${e.display()}",
                    )
                }
            }
        }
    }

    /** The session open died on auth_required: log in, then reopen. */
    private suspend fun authenticateAndReopen() {
        val target = pendingOpen ?: return
        try {
            if (lastApiKey != null) {
                _conn.update {
                    it.copy(phase = Phase.Authenticating, statusText = "API key 登录中…")
                }
                client.authenticate("devin-browser", lastApiKey)
            } else {
                _conn.update {
                    it.copy(
                        phase = Phase.Authenticating,
                        awaitingBrowserLogin = true,
                        statusText = "等待在电脑浏览器中完成登录…",
                    )
                }
                client.authenticate("devin-browser")
            }
            _conn.update { it.copy(awaitingBrowserLogin = false) }
            openOrCreate(
                target.sessionId,
                target.cwd.orEmpty().ifBlank { defaultCwd },
                target.agentType,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _conn.update {
                it.copy(
                    phase = Phase.Error,
                    awaitingBrowserLogin = false,
                    error = "认证失败: ${e.display()}",
                )
            }
        }
    }

    /**
     * The (resumeId, cwd, agentType) the last open attempt was aimed at —
     * an error snackbar's 重试 replays exactly these. Null sessionId = a
     * new session.
     */
    fun retryTarget(): OpenTarget =
        pendingOpen ?: OpenTarget(null, pendingCwd)

    private fun AcpException.isAuthError(): Boolean =
        code == ACP_ERROR_AUTH_REQUIRED || message?.let {
            it.contains("auth", ignoreCase = true) ||
                it.contains("login", ignoreCase = true) ||
                it.contains("登录") || it.contains("认证")
        } == true

    // ---- demux ---------------------------------------------------------------

    private fun route(ev: InboundEvent) {
        if (ev.event is AcpEvent.Disconnected) {
            onSocketDropped(ev.event.reason)
            return
        }
        // Connection-level ecosystem frames (M9.2): never session-scoped —
        // consume them here before the store demux below would route an
        // unscoped frame into whatever session happens to be on screen.
        when (val e = ev.event) {
            is AcpEvent.McpServersChanged -> {
                refreshMcpServers()
                return
            }
            is AcpEvent.McpAuthorizationRequired -> {
                _mcpAuthRequest.value = McpAuthRequest(e.serverName, e.authorizationUrl)
                return
            }
            is AcpEvent.McpAuthorizationFinished -> {
                _mcpAuthRequest.value = null
                refreshMcpServers()
                return
            }
            else -> Unit
        }
        // Unscoped frames (parse failures, unjournaled logs) go to whatever
        // is on screen; session-scoped frames only to their own store —
        // a scoped frame for a session we don't host is dropped, never
        // leaked into the transcript on screen.
        val store = if (ev.sessionId != null) {
            stores[ev.sessionId] ?: run {
                // session/new's journaled result can reach the ordered demux
                // before its store exists; keep only that accounting marker.
                if (ev.event is AcpEvent.JournalSeq && ev.seq > 0) {
                    seqStash.merge(ev.sessionId, ev.seq) { old, new -> maxOf(old, new) }
                }
                return
            }
        } else {
            _currentStore.value ?: return
        }
        if (ev.event is AcpEvent.AttachResponseBoundary) {
            store.noteAttachResponseBoundary(ev.event.token)
            return
        }
        // Two checks before consuming — both skipped for session_deleted:
        // a deleted session can't be re-attached, so its tombstone must be
        // consumed now or the store would ghost forever.
        if (ev.event !is AcpEvent.SessionDeleted) {
            // An `_devingo/attach` is in flight: a journaled frame landing
            // now may arrive AGAIN inside the attach backlog — park it and
            // let drainDeferred replay whatever the backlog didn't cover.
            if (store.deferIfReplaying(ev)) return
            // A dead generation's tail (aborted/failed replay, dropped
            // socket): the re-attach re-covers every journaled frame of it,
            // so it must neither consume nor advance the rewound cursor.
            if (store.dropStaleJournaled(ev.seq)) return
            // A control marker is the reason the gap exists, not ordinary
            // traffic: after a load window the first frame a subscriber sees
            // can be the journaled session_resync itself. Intercepting it as
            // a gap would suppress reset:true forever. Trigger the marker's
            // recovery at the PRE-gap cursor instead; the replay re-delivers
            // the marker in order. Other live frames keep the gap path below.
            val resync = ev.event as? AcpEvent.SessionResync
            if (resync != null && ev.seq > 0 && store.liveGap(ev.seq)) {
                if (resync.reset) reattachReset(store) else reattach(store)
                return
            }
            // A live frame skipping ahead of the cursor means the gateway
            // withheld journaled entries (another client's load window, or
            // a plain journal hole): re-attach at the PRE-gap cursor and
            // drop the frame — the replay re-delivers it (and the gap) in
            // order. The check must run before noteSeq or the cursor is
            // already advanced past the withheld window and the attach
            // replays nothing.
            if (ev.seq > 0 && store.liveGap(ev.seq)) {
                reattach(store)
                return
            }
        }
        // Judge a backlog reset marker before noteSeq: when it is the final
        // backlog frame, noteSeq may commit the replacement stage synchronously
        // and erase the in-replay state that suppresses a recursive reattach.
        val backlogResetNeedsReplacement = (ev.event as? AcpEvent.SessionResync)
            ?.takeIf { it.reset && store.needsResetReattachForBacklog(ev.seq) } != null
        if (ev.seq > 0) store.noteSeq(ev.seq)
        when (val e = ev.event) {
            // A LIVE resync marker re-attaches immediately. A reset marker can
            // also be discovered inside an incremental backlog after an offline
            // epoch reset (older bridges carry no attach-result reset signal):
            // upgrade that backlog recovery once to a replacement re-read. The
            // pre-commit guard suppresses the same marker inside the replacement
            // replay itself, or recovery would loop forever.
            is AcpEvent.SessionResync -> {
                if (store.isLive(ev.seq)) {
                    if (e.reset) reattachReset(store) else reattach(store)
                } else if (backlogResetNeedsReplacement) {
                    reattachReset(store)
                }
            }
            is AcpEvent.RevertHistoryRewound ->
                if (store.isLive(ev.seq)) requestTranscriptReload(store)
            is AcpEvent.SessionDeleted -> dropStore(store.sessionId, gone = true)
            is AcpEvent.PermissionResolved -> store.resolvePeerRequest(e.requestId)
            // Seq-only accounting was consumed by noteSeq above; there is no
            // transcript event for the store to apply.
            is AcpEvent.JournalSeq -> Unit
            is AcpEvent.AttachResponseBoundary -> Unit // handled before deferral
            else -> {
                store.onEvent(e, ev.seq)
                // Replay backlog is history — only live frames light unread.
                if (store !== _currentStore.value && store.isLive(ev.seq) &&
                    e.marksUnread()
                ) {
                    store.unread.value = true
                }
            }
        }
    }

    /** Content events that should light the unread badge off-screen. */
    private fun AcpEvent.marksUnread(): Boolean = when (this) {
        is AcpEvent.AgentChunk, is AcpEvent.UserChunk, is AcpEvent.ThoughtChunk,
        is AcpEvent.ToolCall, is AcpEvent.ToolCallUpdate, is AcpEvent.PlanUpdate,
        is AcpEvent.SubagentUpdate, is AcpEvent.SecretRequested,
        is AcpEvent.SessionTitle, is AcpEvent.Failure, is AcpEvent.RemoteTurnEnd -> true
        else -> false
    }

    /** Agent->client requests route by params.sessionId to the owning store. */
    private suspend fun routeRequest(req: IncomingRequest) {
        val sid = req.sessionId
        val store = sid?.let { stores[it] }
        if (store == null) {
            req.respondError(JSONRPC_METHOD_NOT_FOUND, "DevinGo 不支持 ${req.method}")
            return
        }
        store.handleAgentRequest(req)
    }

    // ---- misc ------------------------------------------------------------------

    private fun loadBridgeModels() {
        val httpUrl = healthUrl(dialHost)
        scope.launch {
            val models = runCatching { fetchBridgeModels(httpUrl, lastToken) }
                .getOrNull().orEmpty()
            if (models.isNotEmpty()) _bridgeModels.value = models
        }
    }

    /**
     * C5 multi-address: probe every stored candidate's /healthz in
     * parallel, each within [BRIDGE_PROBE_TIMEOUT_MS]. A reachable LAN
     * candidate wins in list order; tailnet only when no LAN answered —
     * tailnet resolution rides the same 1.5s budget so a still-warming node
     * never delays the LAN path (it prewarms at app start). The winner
     * becomes both the dial target and the active prefs.host; the write is
     * skipped when the configured host changed mid-probe.
     */
    private suspend fun probeActiveHost(): String? {
        val prefs = Prefs(app)
        val expected = prefs.host.trim()
        // A cleared host means "no bridge" — don't resurrect it by probing.
        if (expected.isEmpty()) return null
        val stored = prefs.hostCandidates
        val candidates = (stored + lastHost + expected)
            .filter { it.isNotBlank() }
            .distinct()
        if (candidates.isEmpty()) return null
        val reachable = coroutineScope {
            candidates.map { cand ->
                async {
                    resolveCandidate(prefs, cand)
                        ?.takeIf {
                            probeBridgeHealth(healthUrl(it), BRIDGE_PROBE_TIMEOUT_MS)
                        }
                        ?.let { cand to it }
                }
            }.awaitAll().filterNotNull()
        }
        val (cand, dial) = reachable
            .firstOrNull { !TailnetManager.hostNeedsTailnet(it.first) }
            ?: reachable.firstOrNull()
            ?: retryTailnetProbe(prefs, candidates)
            ?: return null
        // The configured host changed while probing (re-pair, settings
        // edit): this result belongs to the stale config — drop it rather
        // than dial a bridge the user already moved away from.
        if (prefs.host.trim() != expected) return null
        // Same bridge, new address: adopt it as the host identity — no
        // epoch drop, so live stores survive an address switch.
        lastHost = cand
        lastCandKey = stored.joinToString("|")
        dialHost = dial
        prefs.host = cand
        return dial
    }

    /** A candidate's dial address — tailnet routes via the node loopback. */
    private suspend fun resolveCandidate(prefs: Prefs, cand: String): String? =
        if (!prefs.tailnetEnabled || !TailnetManager.hostNeedsTailnet(cand)) {
            // Plain route — also covers an OS-level tailnet (Tailscale app).
            cand
        } else {
            // Shares the probe budget: a cold node fails this one probe,
            // never the whole pick.
            withTimeoutOrNull(BRIDGE_PROBE_TIMEOUT_MS) {
                runCatching { TailnetManager.resolveHost(cand) }.getOrNull()
            }
        }

    /**
     * Last-ditch pass over tailnet candidates when nothing answered. Two
     * cold windows outlive the shared 1.5s budget: a node still Starting
     * (fresh app launch races the poll) and a Running node whose first
     * forward dial pays the WireGuard handshake inside the probe. Both
     * report "bridge 不可达"/"Tailscale 未连接" one tap too early — wait the
     * node's own startup window plus a handshake-sized probe instead.
     */
    private suspend fun retryTailnetProbe(
        prefs: Prefs,
        candidates: List<String>,
    ): Pair<String, String>? {
        if (!prefs.tailnetEnabled) return null
        val tails = candidates.filter { TailnetManager.hostNeedsTailnet(it) }
        if (tails.isEmpty()) return null
        return coroutineScope {
            tails.map { cand ->
                async {
                    // resolveHost's waitForRunning (10s) absorbs a Starting
                    // node; the probe then covers the cold handshake.
                    runCatching { TailnetManager.resolveHost(cand) }
                        .getOrNull()
                        ?.takeIf {
                            probeBridgeHealth(healthUrl(it), TAILNET_RETRY_PROBE_MS)
                        }
                        ?.let { cand to it }
                }
            }.awaitAll().filterNotNull().firstOrNull()
        }
    }

    /** Failure text when no candidate answered — names a missing tailnet. */
    private fun probeErrorText(): String {
        val prefs = Prefs(app)
        val tailPending = prefs.tailnetEnabled &&
            TailnetManager.state.value !is TailnetState.Running &&
            prefs.hostCandidates.any { TailnetManager.hostNeedsTailnet(it) }
        return if (tailPending) "局域网不通，Tailscale 未连接" else "bridge 不可达"
    }

    // ---- ecosystem (M9.2): MCP servers, skills/rules/plugins, doctor -----------

    /** An agent-initiated MCP OAuth ask — the sign-in sheet reads it. */
    data class McpAuthRequest(val serverName: String, val authorizationUrl: String)

    /**
     * `devin mcp list` rows for the MCP sheet — null until the first
     * refresh lands (distinguishes "loading" from "empty").
     */
    private val _mcpServers = MutableStateFlow<List<EcoItem>?>(null)
    val mcpServers: StateFlow<List<EcoItem>?> = _mcpServers.asStateFlow()

    /** Fetch failure for [mcpServers] — the sheet surfaces it, not a spinner. */
    private val _mcpServersError = MutableStateFlow<String?>(null)
    val mcpServersError: StateFlow<String?> = _mcpServersError.asStateFlow()

    /** Raw `devin mcp list` table — rendered when JSON rows decode empty. */
    private val _mcpServersOutput = MutableStateFlow<String?>(null)
    val mcpServersOutput: StateFlow<String?> = _mcpServersOutput.asStateFlow()

    /** A pending agent-side OAuth request; cleared on finish or dismiss. */
    private val _mcpAuthRequest = MutableStateFlow<McpAuthRequest?>(null)
    val mcpAuthRequest: StateFlow<McpAuthRequest?> = _mcpAuthRequest.asStateFlow()

    /** The cwd `devin <x>` runs inside — the bound session's workspace. */
    private fun ecoCwd(): String? =
        currentStore.value?.cwd?.takeIf { it.isNotBlank() }

    /** `devin mcp list` — silent no-op without a dialed bridge. */
    fun refreshMcpServers(cwd: String? = ecoCwd()) {
        val (http, token) = bridgeEndpoint() ?: return
        scope.launch {
            runCatching { getBridgeMcpList(http, token, cwd = cwd) }
                .onSuccess {
                    _mcpServers.value = it.items
                    _mcpServersOutput.value = it.output
                    _mcpServersError.value = null
                }
                .onFailure { e ->
                    // Exit the spinner — the raw table may still render.
                    _mcpServers.value = emptyList()
                    _mcpServersError.value = e.display()
                }
        }
    }

    /**
     * The sheet's per-server switch → `devin mcp enable|disable`; refreshes
     * the list on success. Returns error text or null.
     */
    suspend fun setMcpServerEnabled(name: String, enabled: Boolean): String? {
        val (http, token) = bridgeEndpoint() ?: return "bridge 未连接"
        return try {
            postBridgeMcpToggle(http, token, name, enabled, ecoCwd())
            refreshMcpServers()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.display()
        }
    }

    /** `devin mcp login` — spawns the OAuth flow and waits for its URL. */
    suspend fun startMcpLogin(name: String): McpLoginState {
        val (http, token) = bridgeEndpoint()
            ?: throw AcpException("bridge 未连接")
        return postBridgeMcpLogin(http, token, name, ecoCwd())
    }

    /** Poll a pending login — null when nothing is pending for [name]. */
    suspend fun mcpLoginStatus(name: String): McpLoginState? {
        val (http, token) = bridgeEndpoint() ?: return null
        return getBridgeMcpLoginStatus(http, token, name)
    }

    /** Relay the pasted OAuth callback URL to the pending login. */
    suspend fun submitMcpAuthCallback(name: String, url: String): McpAuthResult {
        val (http, token) = bridgeEndpoint()
            ?: throw AcpException("bridge 未连接")
        return postBridgeMcpAuthCallback(http, token, name, url)
    }

    /** The sign-in sheet dismissed without completing — drop the banner. */
    fun dismissMcpAuthRequest() {
        _mcpAuthRequest.value = null
    }

    /** `devin <kind> list` — kind ∈ skills|rules|plugins. */
    suspend fun fetchEcoList(kind: String): EcoList {
        val (http, token) = bridgeEndpoint()
            ?: throw AcpException("bridge 未连接")
        return getBridgeEcoList(http, token, kind, cwd = ecoCwd())
    }

    /** `devin <kind> show <name>` — the entry's detail text. */
    suspend fun fetchEcoShow(kind: String, name: String): String {
        val (http, token) = bridgeEndpoint()
            ?: throw AcpException("bridge 未连接")
        return getBridgeEcoShow(http, token, kind, name, cwd = ecoCwd())
    }

    /** `devin doctor` diagnostics — up to ~90s of environment checks. */
    suspend fun fetchDoctor(): String {
        val (http, token) = bridgeEndpoint()
            ?: throw AcpException("bridge 未连接")
        return getBridgeDoctor(http, token)
    }

    /** The last-dialed bridge as (http base, token) — /pty + /preview share
     *  the same address and bearer auth as the /fs + /git endpoints. Null
     *  when the bridge hasn't been dialed yet. */
    fun bridgeEndpoint(): Pair<String, String?>? =
        if (dialHost.isBlank()) null else healthUrl(dialHost) to lastToken

    private fun wsUrl(host: String): String = when {
        host.startsWith("ws://") || host.startsWith("wss://") ->
            if (host.endsWith("/acp")) host else "$host/acp"
        else -> "ws://$host/acp"
    }

    private fun healthUrl(host: String): String {
        val h = host.removePrefix("ws://").removePrefix("wss://")
            .removeSuffix("/acp").trimEnd('/')
        val scheme = if (host.startsWith("wss://")) "https" else "http"
        return "$scheme://$h"
    }
}

/**
 * T6.7: a turn's step/action churn may flash the live card several times a
 * second. Updates that differ ONLY in volatile fields (current action, step
 * count, diff numbers — the Working card's detail text IS the action) pass
 * at most once per [minIntervalMs]; every real change (state, permission,
 * plan, queue, title) goes through immediately. Latest wins, trailing emit.
 */
@kotlinx.coroutines.ExperimentalCoroutinesApi
internal fun Flow<SessionStatus>.throttleVolatileEmissions(
    minIntervalMs: Long,
): Flow<SessionStatus> {
    var lastEmitAt = 0L
    var lastKey: SessionStatus? = null
    return transformLatest { s ->
        val key = s.throttleKey()
        val now = System.currentTimeMillis()
        val dueIn = minIntervalMs - (now - lastEmitAt)
        if (key != lastKey || dueIn <= 0) {
            lastKey = key
            lastEmitAt = now
            emit(s)
        } else {
            delay(dueIn)
            lastKey = s.throttleKey()
            lastEmitAt = System.currentTimeMillis()
            emit(s)
        }
    }
}

/** The [throttleVolatileEmissions] comparison key: volatile fields masked. */
private fun SessionStatus.throttleKey(): SessionStatus = copy(
    status = status.copy(
        detail = if (status.state == LiveStatus.State.Working) "" else status.detail,
        action = null,
        steps = 0,
        filesChanged = 0,
        added = 0,
        removed = 0,
    ),
)
