package com.devingo.app

import android.util.Base64
import com.devingo.app.acp.AcpClient
import com.devingo.app.acp.AcpEvent
import com.devingo.app.acp.AcpException
import com.devingo.app.acp.AcpMethods
import com.devingo.app.acp.AttachResult
import com.devingo.app.acp.ConfigOption
import com.devingo.app.acp.ContentBlock
import com.devingo.app.acp.ElicitationParser
import com.devingo.app.acp.FsDirListing
import com.devingo.app.acp.FsReadResult
import com.devingo.app.acp.FsSearchItem
import com.devingo.app.acp.GitBranches
import com.devingo.app.acp.GitDiffResult
import com.devingo.app.acp.GitOpResult
import com.devingo.app.acp.GitStatus
import com.devingo.app.acp.InboundEvent
import com.devingo.app.acp.IncomingRequest
import com.devingo.app.acp.JSONRPC_METHOD_NOT_FOUND
import com.devingo.app.acp.MentionResource
import com.devingo.app.acp.PermissionOption
import com.devingo.app.acp.PlanEntry
import com.devingo.app.acp.RequestPermissionParams
import com.devingo.app.acp.RevertExecuteResult
import com.devingo.app.acp.RevertPreview
import com.devingo.app.acp.RevertStep
import com.devingo.app.acp.SessionMode
import com.devingo.app.acp.SessionModel
import com.devingo.app.acp.SessionNewResult
import com.devingo.app.acp.ToolCallInfo
import com.devingo.app.acp.strField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * One session's live state — transcript, session-scoped [SessionUi],
 * permission queue, prompt queue, composer draft, turn timings and the
 * `_devingo/attach` journal cursor ([lastSeq]). [ConnectionManager] owns one
 * store per subscribed session; a store keeps receiving updates while it is
 * not on screen so switching back is instant and nothing is lost.
 *
 * All mutation flows through the single demux collector plus user actions
 * forwarded by [ChatViewModel]; [scope] children are cancelled on [drop].
 */
class SessionStore(
    val sessionId: String,
    /** Working directory prompts and file links are resolved against. */
    var cwd: String,
    private val client: AcpClient,
    private val json: Json,
    private val notifier: SessionNotifier,
    internal val scope: CoroutineScope,
    /** Heavy prompt block encoding dispatcher; tests pin it to their scheduler. */
    internal val promptEncodingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onSessionReady: ((sessionId: String, cwd: String) -> Unit)? = null,
    /**
     * Fired once when a `_cognition.ai/revert/…` call answers
     * method_not_found — the revert surface doesn't exist on this agent.
     * Connection-level capability; the owner hides the menu entry.
     */
    private val onRevertUnsupported: (() -> Unit)? = null,
    /**
     * Same probe-negative hook as [onRevertUnsupported] but for
     * `_cognition.ai/subagent/…` — hides the action chips (A7.4).
     */
    private val onSubagentUnsupported: (() -> Unit)? = null,
    /**
     * Bridge `/fs/write` bound to this session — (relativePath, content).
     * Null when the bridge URL isn't known; 保存到工作区 reports a failure.
     */
    private val workspaceFileWriter: (suspend (String, String) -> Unit)? = null,
    /**
     * Bridge `/git/diff` bound to this session — (mode) → patch:
     * `uncommitted` for the worktree diff, `branch` for the default-branch
     * merge-base diff. Null when the bridge URL isn't known (N6.1).
     */
    private val gitDiffFetcher: (suspend (String) -> GitDiffResult)? = null,
    /**
     * Bridge `/fs/list` bound to this session — the workspace's file paths
     * for the composer's @file picker. Null without a bridge URL (N6.2).
     */
    private val workspaceFileLister: (suspend () -> List<String>)? = null,
    /**
     * Bridge `/fs/search` bound to this session — fuzzy file+dir matches
     * for the @-picker's typed query (A7.3). Null without a bridge URL.
     */
    private val workspaceSearcher: (suspend (String) -> List<FsSearchItem>)? = null,
    /**
     * Bridge `/fs/list` dir mode bound to this session — one tree level
     * for the 文件 sheet's lazy listing (W8.1). Null without a bridge URL.
     */
    private val workspaceDirLister: (suspend (String) -> FsDirListing)? = null,
    /**
     * Bridge `/fs/read` bound to this session — file content for the
     * source viewer (W8.1). Null without a bridge URL.
     */
    private val workspaceFileReader: (suspend (String) -> FsReadResult)? = null,
    /**
     * Bridge `/git/status` bound to this session — branch, ahead/behind
     * and per-file counts for the Git sheet (W8.2). Null without a bridge.
     */
    private val gitStatusFetcher: (suspend () -> GitStatus)? = null,
    /** Bridge `/git/branches` for the branch list (W8.2). */
    private val gitBranchesLister: (suspend () -> GitBranches)? = null,
    /** Bridge `/git/checkout` — (branch, createBranch), exactly one set. */
    private val gitCheckoutRunner: (suspend (String?, String?) -> GitOpResult)? = null,
    /** Bridge `/git/commit` — (files, message, createBranch?). */
    private val gitCommitter: (suspend (List<String>, String, String?) -> GitOpResult)? = null,
    /** Bridge `/git/push` and `/git/pull` (W8.2). */
    private val gitPusher: (suspend () -> GitOpResult)? = null,
    private val gitPuller: (suspend () -> GitOpResult)? = null,
    /**
     * `cognition.ai/userShellCommand` negotiated — `!` prompts send as
     * user-shell content blocks (A7.6); false keeps the `!` literal.
     */
    private val userShellCommandsEnabled: (() -> Boolean)? = null,
) {

    private companion object {
        /** Keep at most this many transcript items; oldest beyond the head are dropped. */
        const val MAX_MESSAGES = 1500
        /** Overshoot tolerated before one batch trim — avoids an O(n) crop per append. */
        const val CAP_BATCH = 200
        /** Items at the head (session banner, first user prompt) that trimming keeps. */
        const val KEEP_HEAD = 10
        /** Streaming chunks flush to the list at most every this many ms… */
        const val FLUSH_INTERVAL_MS = 60L
        /** …relaxed to this once the target item passes [STREAM_RELAX_CHARS]. */
        const val FLUSH_INTERVAL_SLOW_MS = 120L
        /** ~4KB — the message size that switches to the relaxed flush cadence. */
        const val STREAM_RELAX_CHARS = 4_096
        /** …or immediately once the buffer holds this many chars. */
        const val FLUSH_CHARS = 200
        /** Attach-backlog staging ends on cursor coverage, else this watchdog. */
        const val STAGED_WATCHDOG_MS = 20_000L
        /** If session/cancel doesn't end the prompt job within this, kill it. */
        const val CANCEL_WATCHDOG_MS = 10_000L
        /**
         * Attachment picker reserve within [AcpClient.MAX_FRAME_BYTES]: text,
         * mention resource-link duplication and the JSON-RPC envelope. The
         * send path itself estimates against the exact frame cap.
         */
        const val ATTACHMENT_RESERVE_BYTES = 256 * 1024L
        /** Conservative per-mention resource-link metadata overhead. */
        const val MENTION_FRAME_OVERHEAD_BYTES = 4_096L
        /** Sentinel completing a permission whose answer came from a peer client. */
        const val RESOLVED_BY_PEER = "__peer__"
        /**
         * Draft cap — the text also rides SavedStateHandle (a Bundle) and
         * DataStore, so a paste-bomb must be bounded before it fans out.
         */
        const val MAX_DRAFT_CHARS = 64_000
        /** Per-tool detail cap; exec output keeps its tail within this. */
        const val TOOL_DETAIL_CAP = 4_000
        /** Finished shell rows kept in the 后台命令 sheet (A7.6). */
        const val MAX_SHELLS = 30
        /** Output tail kept on a completed shell row / echo detail. */
        const val SHELL_OUTPUT_CAP = 2_000
        /** Subagent statuses that must never regress to a live one (A7.4). */
        private val SUBAGENT_TERMINAL = setOf("completed", "failed", "stopped")
        /** Default workspace path the plan card's 保存到工作区 writes. */
        const val PLAN_FILE_NAME = "plan.md"
        /**
         * `@{kind}:` send-time scanner — the same kind vocabulary as the
         * UI chip regex in ContextChips (A7.3). The ref itself is resolved
         * per-match: registered picker refs can contain spaces; a typed
         * mention stays one whitespace-free word.
         */
        val SEND_MENTION_TOKEN = Regex(
            "@(file|folder|directory|rule|skill|plan|session|conversation|git|" +
                "codemap|url|image|doc|symbol|task|terminal|web|issue|" +
                "pull-request|review-comment):",
        )

        /** Bare `@token` candidates inside a text segment (N6.2). */
        val BARE_MENTION_TOKEN = Regex("@\\S+")
        /** ACP `tool_call.kind` values — the vocabulary toolKind is normalized to. */
        val ACP_TOOL_KINDS = setOf(
            "read", "edit", "delete", "move", "search",
            "execute", "think", "fetch", "switch_mode", "other",
        )
    }

    /**
     * Highest `_seq` observed on a journaled frame for this session. Updates
     * are serialized by [seqLock]; the atomic remains because UI/open paths
     * read the cursor off the store scope.
     */
    private val seqCursor = java.util.concurrent.atomic.AtomicLong(0)
    val lastSeq: Long get() = seqCursor.get()

    /** Subscribed at the gateway (attach done, or new/load auto-subscribed).
     *  Mirrored into [SessionUi.attached] so a dead subscription on a live
     *  socket is visible to the UI (ConnBanner), not just to open paths. */
    @Volatile var attached: Boolean = false
        private set(value) {
            field = value
            _ui.update { it.copy(attached = value) }
        }

    /** Serializes attach replays — a resync reattach and a manual re-open must not interleave. */
    internal val attachMutex = Mutex()

    /**
     * Called after the backlog watchdog discards an incomplete staged replay.
     * ConnectionManager installs the retry hook; tests may observe it directly.
     */
    internal var onReplayAborted: (() -> Unit)? = null

    /** `_seq`s at or below this are attach-replay history, not live traffic. */
    @Volatile private var liveSeqFloor: Long = 0

    /** True while a `session/load` replay is streaming into the transcript. */
    @Volatile var replaying: Boolean = false
        private set

    private val _ui = MutableStateFlow(SessionUi(sessionId = sessionId))
    val ui = _ui.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatItem>>(emptyList())
    val messages = _messages.asStateFlow()

    /**
     * Row model (rows/lookups) rebuilt off the main thread — see
     * [rebuildModel]. Emits only on structural change; the still-growing
     * tail item's text rides [streamingTail].
     */
    private val _transcript = MutableStateFlow(TranscriptModel.EMPTY)
    val transcript = _transcript.asStateFlow()

    /** The tail item while its text grows — the UI overrides the model's
     *  (possibly stale) copy of that one item with it. */
    private val _streamingTail = MutableStateFlow<ChatItem?>(null)
    val streamingTail = _streamingTail.asStateFlow()

    private val _pendingPermission = MutableStateFlow<PendingPermission?>(null)
    val pendingPermission = _pendingPermission.asStateFlow()

    /** Depth of the internal queue — feeds the notification's "N 个审批" count. */
    private val _pendingPermissionCount = MutableStateFlow(0)
    val pendingPermissionCount = _pendingPermissionCount.asStateFlow()

    /** The elicitation card on screen (queue head, like [pendingPermission]). */
    private val _pendingElicitation = MutableStateFlow<PendingElicitation?>(null)
    val pendingElicitation = _pendingElicitation.asStateFlow()

    private val _pendingElicitationCount = MutableStateFlow(0)
    val pendingElicitationCount = _pendingElicitationCount.asStateFlow()

    /** The secret card on screen (A7.6; queue head like [pendingPermission]). */
    private val _pendingSecret = MutableStateFlow<PendingSecret?>(null)
    val pendingSecret = _pendingSecret.asStateFlow()

    /** Same aggregate-notification contract as [pendingElicitationCount]. */
    private val _pendingSecretCount = MutableStateFlow(0)
    val pendingSecretCount = _pendingSecretCount.asStateFlow()

    /**
     * Shell-manager terminals seen via terminalLifecycle (A7.6) — the
     * 后台命令 sheet's rows. Capped: a finished entry beyond the cap drops
     * the oldest finished one.
     */
    private val _backgroundShells = MutableStateFlow<List<BackgroundShell>>(emptyList())
    val backgroundShells = _backgroundShells.asStateFlow()

    /** Live `_cognition.ai/compaction` item — updated in place through
     *  started→completed/failed; the next usage_update fills its "after". */
    private var compactionItemId: Long? = null
    private var compactionBefore: Long? = null
    private var compactionAfterPending = false

    /**
     * `!` commands sent but not yet matched by a commandStarted — cmd →
     * FIFO of echo itemIds (two identical `!`s must bind in send order).
     * commandStarted binds tid onto the oldest pending item.
     */
    private val pendingShellCommands = LinkedHashMap<String, ArrayDeque<Long>>()
    /**
     * Sheet rows seeded by a background-flagged tool call (keyed by
     * shellId/toolCallId) — a commandStarted with the same command re-keys
     * the row onto the real terminalId instead of duplicating it.
     */
    private val toolShellIds = mutableSetOf<String>()

    private val _queuedPrompts = MutableStateFlow<List<QueuedPrompt>>(emptyList())
    val queuedPrompts = _queuedPrompts.asStateFlow()

    /**
     * U5.4: the queued prompt pulled back into the composer for editing —
     * keyed on the item's id so queue removals elsewhere can't shift the
     * target. [queuedEditStash] holds the draft it displaced; cancel/save
     * restore it (a drain that sends the edited item instead keeps the
     * typed text as the new draft — the user's edits are never dropped).
     */
    private val _editingQueuedId = MutableStateFlow<Long?>(null)
    val editingQueuedId = _editingQueuedId.asStateFlow()
    private var queuedEditStash: Triple<String, List<ImageAttachment>, CitationAttachment?>? = null
    private val nextQueuedId = java.util.concurrent.atomic.AtomicLong(0)

    /** Steps offered by the revert sheet; null until [loadRevertSteps] runs. */
    private val _revertSteps = MutableStateFlow<List<RevertStep>?>(null)
    val revertSteps = _revertSteps.asStateFlow()

    /** Turn start/end keyed on the user message's item id. */
    private val _turnTimes = MutableStateFlow<Map<Long, TurnTiming>>(emptyMap())
    val turnTimes = _turnTimes.asStateFlow()

    /**
     * Start of the whole in-flight turn, preserved across mid-turn steers
     * (unlike the latest user segment's own start). 0 while idle.
     */
    private var activeTurnStartMs = 0L

    // ---- subagents (A7.4) ------------------------------------------------
    // task/subagent tool calls never become transcript items — they live
    // here and feed the work-log card, the capsule count and the sheets.

    /** Live view of the session's spawned subagents, spawn order kept. */
    private val _subagents = MutableStateFlow<List<Subagent>>(emptyList())
    val subagents = _subagents.asStateFlow()

    /**
     * Wire-reported `cognition.ai/numLiveSubagents`; -1 until first report.
     * The capsule prefers it over the locally-derived live count.
     */
    private val _numLiveSubagents = MutableStateFlow(-1)
    val numLiveSubagents = _numLiveSubagents.asStateFlow()

    /** Composer drafts survive switching away and back. */
    private val _draft = MutableStateFlow("")
    val draft = _draft.asStateFlow()
    private val _draftAttachments = MutableStateFlow<List<ImageAttachment>>(emptyList())
    val draftAttachments = _draftAttachments.asStateFlow()

    /**
     * The quote pinned to the composer — merged into the prompt text as a
     * `>` block (plus its comment) on send/steer, so it survives queueing
     * without the queued prompt needing a separate field.
     */
    private val _draftCitation = MutableStateFlow<CitationAttachment?>(null)
    val draftCitation = _draftCitation.asStateFlow()

    /** Output arrived while another session was on screen (drawer badge). */
    val unread = MutableStateFlow(false)

    // Streaming accumulation: chunks land in [streamBuf] and flush to the
    // message list on a timer (or at FLUSH_CHARS), instead of copying the
    // whole transcript per chunk. [streamLive] records whether the buffered
    // text is live traffic (vs attach/load replay) — turn timing must not
    // start on history, and replay frames can outlive the replaying flag
    // (the attach response arrives before the backlog).
    private var streamingId: Long? = null
    private var streamKind: Kind? = null
    private var streamLive = false
    private val streamBuf = StringBuilder()
    private var flushJob: Job? = null

    // Replay staging (U7): while an attach/load replay runs, transcript
    // mutations land in [staged] — a copy for attach (backlog appends onto
    // history) or a fresh list for session/load — and swap into [_messages]
    // atomically when the replay finishes. `currentMessages` is what
    // transcript logic should read/write. beginReplay runs on the attach
    // coroutine while events mutate on the socket thread — @Volatile so the
    // routing read sees the staged copy the moment it's installed.
    @Volatile private var staged: MutableList<ChatItem>? = null
    private val currentMessages: List<ChatItem> get() = staged ?: _messages.value
    /** Seq the attach backlog must reach before the staged copy commits. */
    @Volatile private var stagedUntilSeq: Long = 0
    @Volatile private var stagedJob: Job? = null
    /** User-item ids of the pre-load transcript — the finishLoad timing remap. */
    private var preLoadUserIds: List<Long> = emptyList()
    /** True when a reset-attach staged replacement must remap timings as it commits. */
    private var remapTimingsOnCommit = false
    /**
     * True while the staged copy is a whole-history replacement (session/load
     * or reset-aware attach), false for an incremental attach copy. Remains
     * true after `endReplay` until the backlog commits, so control frames in
     * that backlog can tell which replay shape they belong to.
     */
    @Volatile var stagedIsReplacement: Boolean = false
        private set

    // Row-model builder state — only ever touched on the Default dispatcher.
    private var modelMsgs: List<ChatItem> = emptyList()
    private var modelRunning = false
    private var modelQueued: List<QueuedPrompt> = emptyList()
    private var modelSubagentTurnIds: Set<Long> = emptySet()

    private var nextItemId = 0L
    private var planItemId: Long? = null
    private var promptJob: Job? = null
    private var steerJob: Job? = null
    private var cancelWatch: Job? = null
    private var watchedJobs: Set<Job> = emptySet()
    /** A remote client's turn observed streaming (no local promptJob). */
    private var remoteTurn = false
    /**
     * No turn in flight since the last end marker. A straggler journaled
     * after the prompt result (trailing thought, terminal tool update)
     * would otherwise re-latch [remoteTurn] with nothing left to clear it
     * — running wedged on forever. A fresh turn re-opens the gate: a live
     * UserChunk (peer prompt echo), a NEW ToolCall, an attach/load result,
     * or our own job's start.
     */
    private var turnEnded = false
    /**
     * Reopen generation — every new-turn marker bumps it. A prompt/steer
     * job captures it at start and its finally closes the gate only when
     * the generation is unchanged, so a peer turn that opened mid-job
     * keeps its lifecycle instead of being folded into our job's end.
     */
    private var turnEpoch = 0

    /**
     * `_devingo/turn_running` broadcasts are the hub's authoritative
     * in-flight-prompt state — once seen, frame inference retires for
     * remoteTurn: a post-end straggler can no longer relight it. Old bridges
     * never send the signal, so inference stays live until the first one.
     */
    @Volatile private var turnSignalSeen = false
    /** The hub-side prompt count's last broadcast/attach value — backs remoteTurn. */
    @Volatile private var hubTurnRunning = false
    /**
     * The hub's `turnStartedAt`/`startedAt` for the in-flight turn (C1):
     * unix-ms wall-clock of the running 0→1 edge, from the newest
     * turn_running marker or attach/load result. 0 on old bridges and
     * whenever the hub reports no in-flight turn — local turn timing is
     * the fallback then (T6.2).
     */
    @Volatile private var hubTurnStartedAtMs = 0L
    /**
     * A turn_running marker landed since the current attach/load began —
     * then it, not the attach-time snapshot, holds the live value. Scoped to
     * the attach window: markers are live-only, so one missed while the
     * socket was down must not pin a stale state past the reconnect.
     */
    private var turnSignalSinceAttach = false
    /**
     * Cancel watchdog fired and locally ended the turn. Until the hub's next
     * turn_running(true) — or a fresh local prompt — job finally blocks must
     * not resurrect the stale hub state.
     */
    private var forcedEnd = false

    private fun canDrain(): Boolean = attached && client.socketOpen

    private fun openTurnGate() {
        turnEnded = false
        turnEpoch++
    }
    /** True once any turn activity (chunk/tool/plan) arrived for the in-flight prompt. */
    @Volatile private var promptAcked = false

    // Pending agent→client requests queue internally; the UI only ever
    // sees the head of each queue. [requestLock] guards both maps + queues —
    // the peer-resolution path must not interleave with pop/remove.
    private val requestLock = Any()
    private val permissionQueue = ArrayDeque<PendingPermission>()
    /** Wire request id -> open request; attach re-deliveries dedupe on it. */
    private val openRequests = mutableMapOf<Long, PermEntry>()
    private val elicitationQueue = ArrayDeque<PendingElicitation>()
    private val openElicitations = mutableMapOf<Long, ElicEntry>()
    private val secretQueue = ArrayDeque<PendingSecret>()
    private val openSecrets = mutableMapOf<Long, SecretEntry>()
    /**
     * Resolutions can win the race against the concurrently-launched agent
     * request handler. Remember them briefly so the late request registers
     * as already-resolved instead of resurfacing as a ghost card. Bridge
     * request ids are monotonic within a process lifetime, so a bounded
     * tombstone set cannot suppress a different future request.
     */
    private val resolvedRequestTombstones = mutableSetOf<Long>()
    private val resolvedRequestTombstoneOrder = ArrayDeque<Long>()
    /**
     * Unique negative keys for requests whose wire id isn't an integer —
     * a shared -1 would collapse every keyless request onto one entry and
     * the second would be mistaken for a re-delivery of the first.
     */
    private val syntheticRequestKey = java.util.concurrent.atomic.AtomicLong(-1)

    private class PermEntry(
        var req: IncomingRequest,
        val pending: PendingPermission,
        /** Another client already answered — respond nothing ourselves. */
        var resolvedByPeer: Boolean = false,
    )

    private class ElicEntry(
        var req: IncomingRequest,
        val pending: PendingElicitation,
        /** Peer answer or `elicitation/complete` — respond nothing. */
        var resolvedByPeer: Boolean = false,
    )

    /**
     * A secret ask's answer channel (A7.6): [req] is set on the
     * agent->client request path (respond `{action:…}`); null on the
     * notification/`request_secret` path, where a save goes out as a
     * client->agent `cognition.ai/secret/create` call instead.
     */
    private class SecretEntry(
        var req: IncomingRequest?,
        val pending: PendingSecret,
        /** Peer answer or store teardown — respond nothing. */
        var resolvedByPeer: Boolean = false,
    )

    init {
        // U2: the transcript row model lives off the main thread. A rebuild
        // runs per messages/running change; [rebuildModel] skips emission
        // entirely when only the tail item's text grew.
        scope.launch(Dispatchers.Default) {
            combine(
                _messages,
                _ui.map { it.running }.distinctUntilChanged(),
                _queuedPrompts,
                // A7.4: a subagent-only turn needs a WorkRow once settled —
                // only the owning-turn set is structural for the model.
                _subagents.map { l -> l.mapTo(HashSet()) { it.turnId } }
                    .distinctUntilChanged(),
            ) { msgs, running, queued, subTurns ->
                ModelInput(msgs, running, queued, subTurns)
            }.collect { (msgs, running, queued, subTurns) ->
                rebuildModel(msgs, running, queued, subTurns)
            }
        }
    }

    /**
     * Maintain [_transcript]/[_streamingTail]. The high-frequency update
     * during streaming is a flush that only appended text to the last item —
     * detected as: same size, identical prefix items, last item differing
     * only in `text`. That path emits the item on [_streamingTail] and
     * leaves the model (and every other row) untouched; all other shapes
     * rebuild the full model.
     */
    private data class ModelInput(
        val msgs: List<ChatItem>,
        val running: Boolean,
        val queued: List<QueuedPrompt>,
        val subagentTurnIds: Set<Long>,
    )

    private fun rebuildModel(
        msgs: List<ChatItem>,
        running: Boolean,
        queued: List<QueuedPrompt>,
        subagentTurnIds: Set<Long> = emptySet(),
    ) {
        val old = modelMsgs
        if (queued == modelQueued && running == modelRunning &&
            subagentTurnIds == modelSubagentTurnIds &&
            msgs.size == old.size && msgs.isNotEmpty()
        ) {
            val nl = msgs.last()
            val ol = old.last()
            if (nl.id == ol.id && nl !== ol && nl.copy(text = ol.text) == ol) {
                var structural = false
                for (i in 0 until msgs.size - 1) {
                    if (msgs[i] !== old[i]) {
                        structural = true
                        break
                    }
                }
                if (!structural) {
                    modelMsgs = msgs
                    _streamingTail.value = nl
                    return
                }
            }
        }
        modelMsgs = msgs
        modelRunning = running
        modelQueued = queued
        modelSubagentTurnIds = subagentTurnIds
        _transcript.value = buildTranscriptModel(msgs, running, queued, subagentTurnIds)
        _streamingTail.value = msgs.lastOrNull()
    }

    // ---- journal cursor / attach bookkeeping -----------------------------------

    /**
     * Journaled seqs consumed OFF the ordered demux — agent->client
     * requests held open for an answer, `_devingo/event` frames surfacing
     * nothing — parked here by [seedSeq] until the cursor can cover them
     * contiguously. They are delivered frames, never withheld traffic, so
     * advancing over them is always truthful.
     */
    private val consumedSeqs = java.util.concurrent.ConcurrentSkipListSet<Long>()

    /**
     * Serializes seqCursor read-modify-write against [consumedSeqs]. Seq
     * accounting now arrives through the ordered demux, but watchdog/failure
     * rewinds can still race that read-remove-advance sequence; the coarse
     * rewinds themselves must hold the same lock when they also clear parked
     * seqs, or stale entries could carry coverage into a retried replay.
     */
    private val seqLock = Any()

    /**
     * Monotonic count of noted journaled frames — the staged-replay
     * watchdog's progress signal. Frames flowing at all mean the pipe is
     * alive; the cursor alone can't say so (it jumps to the attach
     * high-water at attach time and barely moves while the backlog lands).
     */
    private var seqNoteCount = 0L

    /** Record a journaled `_seq`; the skip-ahead check lives in [liveGap]. */
    fun noteSeq(seq: Long) {
        if (seq <= 0) return
        synchronized(seqLock) {
            seqNoteCount++
            seqCursor.updateAndGet { maxOf(it, seq) }
            // Entries below the cursor are covered — drop them (they only
            // pile up after a rewind). Strictly-below bound: the entry AT
            // cursor+1 must drain through advanceCursor, not be swept.
            consumedSeqs.headSet(seqCursor.get() + 1).clear()
            advanceCursor()
        }
        commitIfCaughtUp(seq)
    }

    /** Advance over parked seqs the cursor now reaches; adjacency only. */
    private fun advanceCursor() {
        while (consumedSeqs.remove(seqCursor.get() + 1)) {
            seqCursor.incrementAndGet()
        }
    }

    /**
     * The staged copy commits once a frame at/past the backlog end lands.
     * The commit hops onto [scope] because [commitStaged]'s read-clear-write
     * on `staged` is not atomic — off-scope it can interleave with
     * [mutateMessages] and resurrect a ghost staged copy. The posted commit
     * re-checks [stagedUntilSeq] so one queued across a new replay can't
     * commit the fresh staged copy early.
     */
    private fun commitIfCaughtUp(seq: Long) {
        val until = stagedUntilSeq
        if (until > 0 && seq >= until) {
            scope.launch { if (stagedUntilSeq == until) commitStaged() }
        }
    }

    /** Swap the staged transcript in atomically; no-op outside staging. */
    private fun commitStaged() {
        val s = staged ?: return
        val resetReplay = remapTimingsOnCommit
        if (resetReplay) remapLoadTimings()
        remapTimingsOnCommit = false
        staged = null
        stagedUntilSeq = 0
        stagedIsReplacement = false
        stagedJob?.cancel()
        stagedJob = null
        _messages.value = s
        // Only the replacement copy's atomic commit proves the reset re-read
        // reached the transcript. An attach result alone is too early: a
        // socket drop mid-backlog discards this staged copy and must retry.
        if (resetReplay) clearResetReplayPending()
    }

    /**
     * Backlog coverage should end within a handful of seconds. Committing a
     * partial replacement would falsely prove the reset re-read complete, so
     * a stalled stream is an aborted attach: discard the partial stage,
     * rewind the cursor and let ConnectionManager re-attach rather than
     * losing the tail. The watchdog re-arms while frames keep flowing — a
     * fixed timeout would falsely abort a slow but healthy large backlog.
     */
    private fun armStagedWatchdog() {
        stagedJob?.cancel()
        val startCount = synchronized(seqLock) { seqNoteCount }
        stagedJob = scope.launch {
            var lastProgress = startCount
            while (true) {
                delay(STAGED_WATCHDOG_MS)
                val progress = synchronized(seqLock) { seqNoteCount }
                if (progress != lastProgress) {
                    lastProgress = progress
                    continue
                }
                abortStagedReplay()
                break
            }
        }
    }

    /** Discard an incomplete staged attach replay and report it for retry. */
    private fun abortStagedReplay() {
        if (staged == null) return
        staged = null
        stagedUntilSeq = 0
        attachBacklogEndSeq = 0
        remapTimingsOnCommit = false
        stagedIsReplacement = false
        stagedJob?.cancel()
        stagedJob = null
        replaying = false
        attachDefer = false
        attached = false
        deferredLive.clear()
        deferredAtAttachResponse = -1
        // The tail still draining off this dead generation is stale: the
        // re-attach re-covers every journaled frame of it, so consuming or
        // cursor-advancing any of them now would corrupt both.
        staleGenerationDrop = true
        synchronized(seqLock) {
            seqCursor.set(replayRewindSeq)
            consumedSeqs.clear()
        }
        onReplayAborted?.invoke()
    }

    /**
     * A `_seq` stashed before this store existed (the journaled session/new
     * result). It must not vault the cursor: a seq past lastSeq+1 means live
     * frames were withheld (a
     * peer client's load window), and skipping ahead would drop the hole
     * forever. The cursor stays at the last consumed frame; the next live
     * frame's gap check re-attaches and the backlog covers the window. The
     * response itself still completes its request — only the cursor
     * bookkeeping ignores out-of-order seqs.
     *
     * Non-adjacent seqs park in [consumedSeqs] instead of being dropped:
     * a request seq recorded while earlier frames sit deferred (attach
     * window) drains once their routing notes them, so the request never
     * reads as a hole either way.
     */
    fun seedSeq(seq: Long) {
        if (seq <= 0) return
        synchronized(seqLock) {
            if (seq <= seqCursor.get()) return
            consumedSeqs.add(seq)
            advanceCursor()
        }
    }

    /** The store is subscribed and its replay boundary is known. */
    fun markAttached(result: AttachResult) {
        if (result.reset) {
            // The attach began as an ordinary incremental re-read, but the
            // bridge is serving a post-reset replacement backlog. Convert the
            // stage before any backlog frame is allowed to commit: the old
            // transcript copy is discarded and the fresh epoch must replace it.
            // attachDefer is still true here, so journaled frames that beat the
            // attach continuation are parked in deferredLive rather than already
            // applied; drainDeferred re-routes them after endReplay.
            markResetReplayPending()
            if (!stagedIsReplacement) {
                replayBaseSeq = 0
                prepareFreshReplayStage()
                remapTimingsOnCommit = true
            }
        }
        liveSeqFloor = maxOf(liveSeqFloor, result.lastSeq)
        // noteSeq BEFORE stagedUntilSeq is set — a result at the cursor
        // must not trip the coverage check early.
        noteSeq(result.lastSeq)
        result.session?.let { applySessionConfig(it) }
        // The hub's running counts OUR in-flight prompt too — while our
        // job is live it already speaks for the turn; latching remoteTurn
        // as well would wedge running on past the job's end. A turn_running
        // marker that arrived inside the attach window is newer than this
        // snapshot, so don't regress hubTurnRunning from it.
        if (!turnSignalSinceAttach) {
            hubTurnRunning = result.running
            hubTurnStartedAtMs = result.turnStartedAt ?: 0L
        }
        remoteTurn = hubTurnRunning &&
            promptJob?.isActive != true && steerJob?.isActive != true
        if (remoteTurn) openTurnGate() else turnEnded = true
        refreshRunning()
        // AFTER the turn state lands: the _ui emission carrying attached=true
        // is the live-activity watcher's "attach settled" observation — a
        // resuming turn must already read running=true by then (T6.2).
        attached = true
        if (!_ui.value.running && canDrain()) drainQueue()
        // The hub answers attach BEFORE streaming the backlog: keep the
        // staged copy until the cursor's frames have all landed; the watchdog
        // treats a missing tail as an aborted attach. No backlog → commit now.
        stagedUntilSeq = result.lastSeq
        attachBacklogEndSeq = result.lastSeq
        if (replayBaseSeq >= result.lastSeq) commitStaged() else armStagedWatchdog()
    }

    /** Auto-subscribed by the hub: no attach call needed (session/new). */
    fun markSubscribed() {
        attached = true
        openTurnGate() // brand-new session — no end has happened yet
    }

    /** First seq this attach replay is expected to cover (0 for a reset re-read). */
    private var replayBaseSeq = 0L

    /** Cursor captured before the attach attempt — failures/disconnects rewind here. */
    private var replayRewindSeq = 0L

    /**
     * True only while an `_devingo/attach` call is in flight — NOT during
     * `session/load` replays (in-flight frames there ARE the replay).
     * The hub's attach backlog contains every journaled entry past our
     * cursor, so a live frame delivered in this window can arrive AGAIN
     * inside the backlog — such frames park in [deferredLive] until the
     * attach resolves instead of being consumed twice.
     */
    @Volatile private var attachDefer = false
    private val deferredLive = ArrayDeque<InboundEvent>()
    /** High-water seq of the attach backlog being covered; 0 outside attach. */
    private var attachBacklogEndSeq = 0L
    /**
     * Number of deferred frames that had arrived BEFORE the attach response's
     * ordered wire boundary. In a replacement re-read those are the superseded
     * backlog/live twins; post-boundary frames are the replacement stream.
     */
    private var deferredAtAttachResponse = -1
    private var nextAttachBoundaryToken = 0L
    private var attachBoundaryToken = 0L
    private var attachBoundarySignal: CompletableDeferred<Unit>? = null

    /**
     * A committed reset marker was seen but its afterSeq=0 re-read has not
     * completed yet. Disconnects and transient attach failures keep this set;
     * only a successful replacement replay may clear it. ConnectionManager
     * owns the retry scheduling, the store owns the durable truth.
     */
    @Volatile var resetReplayPending = false
        private set

    /**
     * Generation fence, raised when a replay attempt dies (watchdog abort,
     * failed attach, socket drop) with the cursor rewound: journaled frames
     * still draining off the dead stream must neither consume nor advance
     * the cursor — the re-attach re-covers every one of them. Lowered at
     * the end of the next [beginReplay], whose own deferral takes over.
     */
    @Volatile private var staleGenerationDrop = false

    /** True when [seq] belongs to a dead generation's tail and must be dropped. */
    fun dropStaleJournaled(seq: Long): Boolean = seq > 0 && staleGenerationDrop

    fun markResetReplayPending() {
        resetReplayPending = true
    }

    private fun clearResetReplayPending() {
        resetReplayPending = false
    }

    /**
     * An attach replay is streaming in: suppress live-turn inference and
     * user-message timing bookkeeping for its duration. `attached` clears so
     * a seq jump *inside* the replay can't trigger a re-attach loop.
     */
    /**
     * Start an attach replay. [replayFromSeq] is the cursor sent to the hub;
     * a committed epoch reset passes 0 and [replaceTranscript] so the full
     * fresh epoch replaces the old transcript instead of appending to it.
     */
    fun beginReplay(
        replayFromSeq: Long = lastSeq,
        replaceTranscript: Boolean = false,
    ): Long {
        val boundaryToken = ++nextAttachBoundaryToken
        attachBoundaryToken = boundaryToken
        attachBoundarySignal = CompletableDeferred()
        deferredAtAttachResponse = -1
        replaying = true
        attachDefer = true
        attached = false
        replayBaseSeq = replayFromSeq
        replayRewindSeq = lastSeq
        turnSignalSinceAttach = false
        // Replay appends into a staged copy of the visible transcript; the
        // UI swaps to it atomically when the backlog finishes instead of
        // scrolling item by item. A reset re-read stages a replacement copy.
        stagedJob?.cancel()
        stagedUntilSeq = 0
        if (replaceTranscript) {
            prepareFreshReplayStage()
            remapTimingsOnCommit = true
        } else {
            remapTimingsOnCommit = false
            staged = currentMessages.toMutableList()
            stagedIsReplacement = false
        }
        // Deferral (attachDefer) is already live above, so a frame racing
        // this tail either parks or still hits the stale fence — clearing
        // it last keeps the two protections gapless.
        staleGenerationDrop = false
        return boundaryToken
    }

    /** Mark the exact wire position of this attach response in the ordered demux. */
    fun noteAttachResponseBoundary(token: Long) {
        if (token != attachBoundaryToken) return
        if (deferredAtAttachResponse < 0) {
            deferredAtAttachResponse = deferredLive.size
        }
        attachBoundarySignal?.complete(Unit)
    }

    /** Wait until the ordered demux has reached this attach response's wire position. */
    suspend fun awaitAttachResponseBoundary(token: Long) {
        if (token == attachBoundaryToken) attachBoundarySignal?.await()
    }

    fun endReplay() {
        replaying = false
        attachDefer = false
        // markAttached/finishLoad flipped attached on success — the staged
        // copy then stays live until the backlog commits it. A still-false
        // flag means the attach aborted mid-stream: discard the partial
        // copy and rewind the cursor so a retry re-covers it.
        if (!attached) {
            staged = null
            stagedUntilSeq = 0
            attachBacklogEndSeq = 0
            remapTimingsOnCommit = false
            stagedIsReplacement = false
            stagedJob?.cancel()
            // The rewind re-covers everything still draining off this attempt.
            staleGenerationDrop = true
            synchronized(seqLock) {
                seqCursor.set(replayRewindSeq)
                consumedSeqs.clear()
            }
            deferredAtAttachResponse = -1
        }
    }

    /**
     * Hold [ev] while an `_devingo/attach` is in flight — see [attachDefer].
     * Returns true when the event was deferred: the caller must not consume
     * it (nor advance the cursor); [drainDeferred] replays what the backlog
     * didn't cover.
     */
    fun deferIfReplaying(ev: InboundEvent): Boolean {
        if (!attachDefer || ev.seq <= 0) return false
        deferredLive.addLast(ev)
        return true
    }

    /**
     * The frames deferred during the attach window, minus the ones the
     * backlog covers. The bridge enqueues the attach response and the whole
     * backlog atomically under one lock, so a journaled frame that reached
     * the socket BEFORE that response (and fits the backlog high-water) is
     * inside the backlog for EVERY attach shape — a twin whose re-routing
     * would consume it ahead of earlier backlog frames and could commit the
     * staged copy early. Post-boundary frames ARE the backlog/live stream
     * itself; wire order is preserved, so re-routing them in arrival order
     * keeps coverage contiguous. Cleared outright when the attach failed:
     * a later attach re-covers them from the journal instead.
     */
    fun drainDeferred(): List<InboundEvent> {
        if (deferredLive.isEmpty()) return emptyList()
        val boundaryCount = deferredAtAttachResponse.coerceAtMost(deferredLive.size)
        val out = if (attached) {
            deferredLive.withIndex().filter { (index, ev) ->
                val preBoundaryTwin = index < boundaryCount && ev.seq <= attachBacklogEndSeq
                !preBoundaryTwin && ev.seq > replayBaseSeq
            }.map { it.value }
        } else {
            emptyList()
        }
        deferredLive.clear()
        deferredAtAttachResponse = -1
        return out
    }

    /**
     * `session/load` replays the WHOLE history into a fresh staged list —
     * the visible (possibly cache-restored) transcript stays put until
     * [finishLoad] swaps it atomically. Pre-load user ids are captured for
     * the turn-timing remap.
     */
    /**
     * Reset streaming/subagent/transcript staging state for a whole-history
     * replay. Shared by session/load and reset-aware attach re-reads.
     */
    private fun prepareFreshReplayStage() {
        flushJob?.cancel()
        flushJob = null
        streamBuf.setLength(0)
        streamKind = null
        streamingId = null
        planItemId = null
        // The whole-history replay re-delivers every subagent tool call —
        // start the list fresh so it rebuilds against the new transcript.
        _subagents.value = emptyList()
        _numLiveSubagents.value = -1
        preLoadUserIds = currentMessages.filter { it.kind == Kind.User }.map { it.id }
        staged = mutableListOf()
        stagedIsReplacement = true
    }

    fun beginLoad() {
        replaying = true
        attachDefer = false
        // needLoad means the hub can't serve our cursor — a truncated
        // ring, or a journal that restarted wholesale behind our back
        // (idle eviction + lazy re-create, or a bridge restart: seqs go
        // back to 1). Reset the seq machinery either way: replayed frames
        // re-advance the cursor onto the live epoch, and a stale
        // cursor/floor can no longer misread every new-epoch live frame
        // below the old high-water as history.
        synchronized(seqLock) {
            seqCursor.set(0)
            consumedSeqs.clear()
        }
        replayBaseSeq = 0
        // The attach window's deferred frames die here: devin's whole-history
        // replay re-covers their content, a successful load resets the epoch
        // underneath their seqs, and a failed load leaves the rolled-back
        // journal attachable from the rewind cursor — either way draining
        // them into the fresh replay would alias/duplicate. Pending
        // permission/elicitation cards survive on the bridge's own
        // re-delivery when the load commits, not on these journaled copies.
        // Interactive-resolution facts are the exception: the transcript
        // replay cannot reconstruct them, and the bridge does not re-deliver
        // a resolution for a request it already settled. Carry just those
        // control facts through; their tombstones make a late request copy
        // close immediately instead of surfacing as a ghost card.
        val controlFacts = deferredLive.filter {
            it.event is AcpEvent.PermissionResolved || it.event is AcpEvent.ElicitationComplete
        }
        deferredLive.clear()
        deferredLive.addAll(controlFacts)
        deferredAtAttachResponse = -1
        // Keep the outer beginReplay's rewind cursor: a failed load can
        // leave the bridge's rolled-back old epoch perfectly valid, and
        // endReplay must restore that cursor instead of forcing afterSeq=0
        // (which would append the same history to the surviving transcript).
        liveSeqFloor = 0
        remapTimingsOnCommit = false
        prepareFreshReplayStage()
        turnSignalSinceAttach = false
    }

    /** `session/load` finished: timings remapped, staged copy committed.
     *  [running] is the attach result's hub-side turn state — the needLoad
     *  path is the only attach that doesn't pass through [markAttached],
     *  so without it a running turn would wait for the next live frame.
     *  [turnStartedAtMs] is the attach result's C1 turn start (null on old
     *  bridges). */
    fun finishLoad(
        result: SessionNewResult,
        running: Boolean,
        turnStartedAtMs: Long? = null,
    ) {
        remapLoadTimings()
        commitStaged()
        // A successful session/load replay is itself a whole-transcript
        // replacement. When it was invoked as reset recovery, that complete
        // replacement — not a journal epoch reset — is what clears the need.
        clearResetReplayPending()
        replaying = false
        // Same own-job exclusion as markAttached — the count is hub-side
        // and includes our in-flight prompts. A marker that landed mid-load
        // already holds the live value — reseeding from the attach-time
        // snapshot would regress it.
        if (!turnSignalSinceAttach) {
            hubTurnRunning = running
            hubTurnStartedAtMs = turnStartedAtMs ?: 0L
        }
        remoteTurn = hubTurnRunning &&
            promptJob?.isActive != true && steerJob?.isActive != true
        if (remoteTurn) openTurnGate() else turnEnded = true
        refreshRunning()
        // After the turn state, same ordering contract as markAttached (T6.2).
        attached = true
        if (!_ui.value.running && canDrain()) drainQueue()
        // Replay frames still landing past the response are history — pin the
        // live floor at the cursor so they can't masquerade as a live turn.
        liveSeqFloor = maxOf(liveSeqFloor, lastSeq)
        applySessionConfig(result)
    }

    /**
     * Carry pre-load turn timings onto the fresh replay's new item ids (U9).
     * User messages replay in the same order, so a positional pair is safe
     * when the histories agree in count; timings recorded live during the
     * load window (a mid-load send) always keep their own ids.
     */
    private fun remapLoadTimings() {
        val newUsers = staged.orEmpty().filter { it.kind == Kind.User }
        val old = _turnTimes.value
        val remapped = HashMap<Long, TurnTiming>(newUsers.size)
        newUsers.forEach { n -> old[n.id]?.let { remapped[n.id] = it } }
        if (preLoadUserIds.size == newUsers.size) {
            newUsers.forEachIndexed { i, n ->
                if (n.id !in remapped) {
                    old[preLoadUserIds[i]]?.let { remapped[n.id] = it }
                }
            }
        }
        _turnTimes.value = remapped
        preLoadUserIds = emptyList()
    }

    /** Tear down: queued prompts, pending perms and jobs all die with the store. */
    fun drop() {
        promptJob?.cancel()
        steerJob?.cancel()
        clearPermissions()
        clearElicitations()
        clearSecrets()
        deferredLive.clear()
        // An attach continuation may be waiting for this store's ordered
        // response boundary on ConnectionManager's scope rather than the
        // store scope. Cancel the signal explicitly or a deleted session can
        // park that continuation (and the serial reattach loop) forever.
        attachBoundarySignal?.cancel()
        attachBoundarySignal = null
        scope.coroutineContext[Job]?.cancel()
    }

    // ---- events ---------------------------------------------------------------

    /** True for live traffic — never attach/load replay backlog. A seq-0
     *  frame is by definition unjournaled, so it can't BE backlog: it is
     *  live even when it lands inside a replay window. */
    fun isLive(seq: Long): Boolean = seq == 0L || (!replaying && seq > liveSeqFloor)

    /**
     * A reset marker discovered in NON-live backlog still represents a missed
     * epoch replacement when that backlog itself is incremental. Replacement
     * replays (session/load or reset attach) suppress it — reacting there
     * would schedule the same recovery recursively — and an already-pending
     * reset needs no duplicate trigger.
     */
    fun needsResetReattachForBacklog(seq: Long): Boolean =
        seq > 0 && !isLive(seq) && !resetReplayPending && !stagedIsReplacement

    /**
     * A journaled frame [seq] skipped ahead of the cursor while live — the
     * withheld window only returns via `_devingo/attach`. The caller must
     * NOT consume this frame inline: the replay re-delivers it (and the
     * skipped window) in order. Replay backlog never reports a gap.
     */
    fun liveGap(seq: Long): Boolean = attached && isLive(seq) && seq > lastSeq + 1

    /**
     * The hub's authoritative turn state: true = an in-flight prompt exists
     * (ours or a peer's); false = none. A true edge opens the gate so the
     * turn's frames stream as live; a false edge is a hard end — from then
     * on only another true (or our own job start) may relight running.
     * [startedAt] is the marker's C1 turn-start timestamp (null on old
     * bridges) — adopted so reconnect timing continues from the real start.
     */
    private fun onTurnRunningSignal(running: Boolean, startedAt: Long?) {
        turnSignalSeen = true
        turnSignalSinceAttach = true
        hubTurnRunning = running
        if (running) {
            forcedEnd = false
            if (startedAt != null && startedAt > 0) hubTurnStartedAtMs = startedAt
            openTurnGate()
            if (promptJob?.isActive != true && steerJob?.isActive != true) {
                remoteTurn = true
            }
        } else {
            hubTurnStartedAtMs = 0L
            // The signal IS the authoritative end — it reaches us before the
            // prompt's response frame, so RemoteTurnEnd would read remoteTurn
            // already cleared. A peer turn we watched gets its heads-up here.
            if (remoteTurn) {
                notifier.notifyTurnDone(
                    _ui.value.sessionTitle?.takeIf { it.isNotBlank() }
                        ?: "DevinGo",
                    sessionId,
                )
            }
            remoteTurn = false
            turnEnded = true
        }
        refreshRunning()
    }

    private fun remoteTurnActivity() {
        // Once the hub's authoritative turn signal exists, frame inference
        // must never set remoteTurn — stragglers stay dark by definition.
        if (turnSignalSeen) return
        if (turnEnded) return
        // Our own jobs speak for the turn — remote frames streaming during
        // a prompt/steer mustn't latch remoteTurn, or it outlives the job.
        if (!remoteTurn && promptJob?.isActive != true &&
            steerJob?.isActive != true
        ) {
            remoteTurn = true
            refreshRunning()
        }
    }

    fun onEvent(ev: AcpEvent, seq: Long = 0) {
        when (ev) {
            is AcpEvent.AgentChunk -> {
                promptAcked = true
                val live = isLive(seq)
                if (live) remoteTurnActivity()
                appendStreaming(Kind.Agent, ev.text, live)
            }
            is AcpEvent.ThoughtChunk -> {
                promptAcked = true
                val live = isLive(seq)
                if (live) remoteTurnActivity()
                appendStreaming(Kind.Thought, ev.text, live)
            }
            is AcpEvent.UserChunk -> {
                promptAcked = true
                // A prompt echo is the first frame of a new turn — reopen
                // the activity gate a post-end straggler had closed.
                if (isLive(seq)) openTurnGate()
                flushStreaming()
                // session/load replays the user's own messages; skip the chunk
                // if it merely echoes the prompt we just appended locally.
                val lastUser = currentMessages.lastOrNull { it.kind == Kind.User }
                if (lastUser == null || lastUser.text != ev.text) {
                    appendStreaming(Kind.User, ev.text, isLive(seq))
                }
            }
            is AcpEvent.TurnRunning -> {
                if (!isLive(seq)) return
                onTurnRunningSignal(ev.running, ev.startedAt)
            }
            is AcpEvent.RemoteTurnEnd -> {
                if (!isLive(seq)) return
                // Under the hub signal the count owns remoteTurn: a non-final
                // peer end (overlapping prompts) must not darken a turn that
                // is still running, and the final end's clear+notify already
                // ran at the turn_running(false) edge.
                if (!turnSignalSeen) {
                    if (remoteTurn) {
                        // A peer turn we watched run just finished — same
                        // heads-up a local prompt's end posts.
                        notifier.notifyTurnDone(
                            _ui.value.sessionTitle?.takeIf { it.isNotBlank() }
                                ?: "DevinGo",
                            sessionId,
                        )
                    }
                    remoteTurn = false
                    turnEnded = true
                    refreshRunning()
                }
                reportStopReason(ev.stopReason)
            }
            is AcpEvent.AgentDead -> {
                // Replayed deaths must not clobber the attach result's
                // running state — the process respawns on next demand, so
                // a historical agent_dead is not a turn boundary.
                if (isLive(seq)) {
                    remoteTurn = false
                    turnEnded = true
                    refreshRunning()
                    failInflightTools()
                    append(
                        Kind.Error, "Devin 进程已退出: ${ev.reason}",
                        transport = true,
                    )
                }
            }
            else -> {
                // Chunks are buffered — anything else must not overtake them,
                // so the pending text is committed before handling the event.
                flushStreaming()
                onNonChunkEvent(ev, seq)
            }
        }
    }

    private fun onNonChunkEvent(ev: AcpEvent, seq: Long) {
        when (ev) {
            is AcpEvent.ToolCall -> {
                promptAcked = true
                if (isLive(seq)) {
                    // A call created from nothing is new-turn work — an
                    // update's straggler can't forge one.
                    openTurnGate()
                    remoteTurnActivity()
                }
                if (_subagents.value.any { it.toolCallId == ev.call.toolCallId }) {
                    // Known subagent call re-delivered without its meta —
                    // fold into the subagent list, never the transcript.
                    upsertSubagent(ev.call)
                } else {
                    val detail = toolDetailOf(ev.call)
                    append(
                        Kind.Tool,
                        toolTitleOf(ev.call) ?: ev.call.kind ?: "tool call",
                        status = ev.call.status ?: "pending",
                        toolCallId = ev.call.toolCallId,
                        toolKind = toolKindOf(ev.call),
                        detail = detail?.text,
                        detailTruncated = detail?.headTruncated == true,
                        exitCode = exitCodeOf(ev.call),
                    )
                    // A background-flagged call first seen via `tool_call`
                    // must still reach the 后台命令 sheet — not only via
                    // a later tool_call_update (A7.6 review).
                    trackBackgroundShell(ev.call)
                }
            }
            is AcpEvent.ToolCallUpdate -> {
                promptAcked = true
                if (isLive(seq)) remoteTurnActivity()
                updateTool(ev.call)
            }
            is AcpEvent.SubagentUpdate -> {
                promptAcked = true
                if (isLive(seq)) {
                    // Same rule as a new ToolCall — a subagent seen for the
                    // first time is new-turn work; its status updates
                    // straggle like any tool's.
                    if (_subagents.value.none {
                            it.toolCallId == ev.call.toolCallId
                        }
                    ) {
                        openTurnGate()
                    }
                    remoteTurnActivity()
                }
                // A call first classified as a plain tool left a transcript
                // row behind — pull it now that it's known to be a subagent.
                removeToolRow(ev.call.toolCallId)
                upsertSubagent(ev.call)
            }
            is AcpEvent.SubagentCount -> _numLiveSubagents.value = ev.count
            is AcpEvent.SubagentCtxFrame -> {
                // A descendant agent's frame multiplexed onto our stream —
                // append to the matching subagent's live output. Unknown
                // ctx ids drop here rather than land as parent rows (t3
                // routes them out of the parent's view entirely).
                _subagents.update { list ->
                    val idx = list.indexOfFirst {
                        it.id == ev.agentId || it.toolCallId == ev.agentId ||
                            it.childSessionId == ev.agentId
                    }
                    if (idx < 0) {
                        list
                    } else {
                        val a = list[idx]
                        val merged = (if (ev.newLine && a.detail != null) {
                            a.detail + "\n" + ev.text
                        } else {
                            (a.detail ?: "") + ev.text
                        }).takeLast(TOOL_DETAIL_CAP)
                        list.toMutableList().apply { set(idx, a.copy(detail = merged)) }
                    }
                }
            }
            is AcpEvent.ToolContentChunk -> {
                if (_subagents.value.any { it.toolCallId == ev.call.toolCallId }) {
                    upsertSubagent(ev.call)
                } else {
                    val txt = toolDetailOf(ev.call)?.text
                    if (txt != null) {
                        mutateMessages { list ->
                            val idx = list.indexOfLast {
                                it.toolCallId == ev.call.toolCallId
                            }
                            if (idx < 0) {
                                list
                            } else {
                                list.toMutableList().apply {
                                    set(idx, this[idx].copy(
                                        detail = ((this[idx].detail ?: "") + txt)
                                            .takeLast(TOOL_DETAIL_CAP),
                                    ))
                                }
                            }
                        }
                    }
                }
            }
            is AcpEvent.PlanUpdate -> {
                promptAcked = true
                if (isLive(seq)) remoteTurnActivity()
                upsertPlan(ev.entries)
            }
            // Replayed config updates must not stomp the fresh attach
            // snapshot: a change that arrived while we were detached is
            // already folded into result.session, and a replayed older
            // value here would revert it (the snapshot is authoritative
            // for anything journaled — live events still apply).
            is AcpEvent.ModeChanged -> {
                if (isLive(seq)) _ui.update { it.copy(currentModeId = ev.modeId) }
            }
            is AcpEvent.ConfigOptionsUpdated -> if (isLive(seq)) applyConfigOptions(ev.options)
            is AcpEvent.SessionTitle -> _ui.update { it.copy(sessionTitle = ev.title) }
            is AcpEvent.UsageUpdate -> {
                _ui.update {
                    it.copy(
                        contextUsed = ev.used,
                        contextSize = ev.size,
                        usageInput = ev.inputTokens ?: 0,
                        usageOutput = ev.outputTokens ?: 0,
                        usageCacheRead = ev.cacheReadTokens ?: 0,
                    )
                }
                // The first usage after a completed compaction IS its
                // "after" count — patch the divider's label with it (A7.6).
                if (compactionAfterPending) {
                    compactionAfterPending = false
                    updateCompactionItem("completed", compactionBefore, ev.used)
                }
            }
            is AcpEvent.CompactionUpdate -> onCompaction(ev)
            is AcpEvent.TerminalCommandStarted -> onShellStarted(ev, isLive(seq))
            is AcpEvent.TerminalCommandCompleted -> onShellCompleted(ev)
            is AcpEvent.SecretRequested -> {
                // A notification/update-sourced ask (A7.6): replayed frames
                // never re-ask — a live one shows the card.
                if (isLive(seq)) presentSecret(ev.params, req = null)
            }
            is AcpEvent.RevertStepsUpdated -> {
                // Step list changed underneath us — refresh if the sheet is open.
                if (_revertSteps.value != null) loadRevertSteps()
            }
            is AcpEvent.CommandsAvailable -> _ui.update { it.copy(commands = ev.commands) }
            is AcpEvent.AgentLog -> {
                // MCP server churn is routine diagnostics the phone user can't
                // act on; only surface logs that aren't MCP noise.
                if (!ev.channel.startsWith("MCP")) {
                    append(Kind.System, "[${ev.channel}] ${ev.message}")
                }
            }
            is AcpEvent.ElicitationComplete -> {
                // A journaled complete must not resolve a live pending card.
                if (isLive(seq)) dismissElicitation(ev.elicitationId)
            }
            is AcpEvent.Failure -> append(Kind.Error, ev.message)
            else -> Unit // forward-compat with updates added alongside acp/ changes
        }
    }

    /**
     * The socket dropped (the hub still hosts the session — the turn may well
     * continue server-side). [reason] is the wire close detail (e.g.
     * "连接已断开 (1011): devin acp exited") shown in the transcript.
     * Permissions are re-delivered after re-attach, so the stranded cards
     * clear here; in-flight tools flip to failed — the attach replay heals
     * any that actually completed while we were away. `attached` clears so
     * the open path knows this store needs re-attach, not a blind rebind.
     */
    fun onDisconnected(reason: String) {
        attached = false
        attachDefer = false
        deferredLive.clear()
        clearPermissions()
        clearElicitations()
        clearSecrets()
        remoteTurn = false
        hubTurnRunning = false
        // The hub's turn start is unknown across the outage — the re-attach
        // reseeds it; keeping a stale value would mis-time a turn that
        // actually ended while we were away.
        hubTurnStartedAtMs = 0L
        // A shimmering divider must not hang through the outage — mark it
        // failed; a replayed completion on re-attach heals the same item.
        compactionAfterPending = false
        if (currentMessages.lastOrNull {
                it.id == compactionItemId && it.kind == Kind.Compaction
            }?.status == "in_progress"
        ) {
            updateCompactionItem("failed", compactionBefore, null)
        }
        // A mid-replay drop — or a drop while a committed attach's backlog
        // is still staged — leaves the cursor past frames that only ever
        // reached the staged copy: rewind so the reconnect attach re-covers
        // them, and discard the staged copy (the same rewind re-covers it).
        if (replaying || staged != null) {
            synchronized(seqLock) {
                seqCursor.set(replayRewindSeq)
                consumedSeqs.clear()
            }
            replaying = false
        }
        staged = null
        stagedUntilSeq = 0
        attachBacklogEndSeq = 0
        remapTimingsOnCommit = false
        stagedIsReplacement = false
        deferredAtAttachResponse = -1
        // Frames read off the dead socket but not yet routed are the same
        // entries the reconnect attach replays — consuming them now would
        // duplicate them into the transcript.
        staleGenerationDrop = true
        stagedJob?.cancel()
        failInflightTools()
        refreshRunning()
        append(Kind.System, "$reason，重连后自动补齐", transport = true)
    }

    private fun failInflightTools() {
        mutateMessages { list ->
            list.map {
                if ((it.kind == Kind.Tool || it.kind == Kind.ShellCommand) &&
                    (it.status == "in_progress" || it.status == "pending" ||
                        it.status == "running")
                ) {
                    it.copy(status = "failed")
                } else {
                    it
                }
            }
        }
        // Same contract for sheet rows — an attach replay heals any shell
        // that actually finished while we were away.
        _backgroundShells.update { list ->
            list.map { if (it.running) it.copy(status = "failed") else it }
        }
    }

    // ---- subagents (A7.4) ------------------------------------------------------

    /**
     * Upsert a `subagent`/`task` tool call into [_subagents]. Spawn order is
     * kept; terminal updates freeze [Subagent.result] and [Subagent.endedAt].
     */
    private fun upsertSubagent(call: ToolCallInfo) {
        val meta = call._meta
        // Documented Devin shape (t3 devinAcp.ts): spawn/completion ride as
        // _meta OBJECTS on the call — `subagent_started`/`subagent_completed`
        // — whose agentId IS the child session id. The flat keys below are
        // fallbacks for builds that predate that shape.
        val started = meta?.get("cognition.ai/subagent_started") as? JsonObject
        val completed = meta?.get("cognition.ai/subagent_completed") as? JsonObject
        val wire = completed ?: started
        val agentId = wire?.get("agentId").strOrNull()
        // A late frame may finally name the wire id — upgrade to it so
        // control calls (cancel/background) address the agent, not the
        // toolCallId.
        val wireId = agentId
            ?: subagentMetaStr(call, "cognition.ai/sharedSubagentId")
        val status = when {
            completed != null ->
                if ((completed["success"] as? JsonPrimitive)?.booleanOrNull == false) {
                    "failed"
                } else {
                    "completed"
                }
            started != null ->
                if ((started["isBackground"] as? JsonPrimitive)?.booleanOrNull == true) {
                    "background"
                } else {
                    "working"
                }
            else -> normalizeSubagentStatus(
                subagentMetaStr(call, "cognition.ai/agentStatus") ?: call.status,
            )
        }
        val prompt = started?.get("task").strOrNull()
            ?.takeIf { it.isNotBlank() } ?: subagentPromptOf(call)
        // "Tool"/"Ran …" placeholders mustn't overwrite a real title.
        val title = (started?.get("title").strOrNull() ?: call.title)
            ?.takeIf { it.isNotBlank() && it != "Tool" }
            ?.subagentDisplayTitle()
        val wireResult = completed?.get("summary").strOrNull()
            ?.takeIf { it.isNotBlank() }
        // Progress rides _meta when the wire sends it, else the call's
        // content blocks carry the output text.
        val detail = wireResult ?: subagentMetaStr(call, "cognition.ai/progress")
            ?: toolDetailOf(call)?.text
        _subagents.update { list ->
            // Frames disagree on which id they carry — match the stable
            // toolCallId too or the entry would fork in two.
            val idx = list.indexOfFirst {
                it.toolCallId == call.toolCallId ||
                    (wireId != null && it.id == wireId) ||
                    it.id == call.toolCallId ||
                    (agentId != null && it.childSessionId == agentId)
            }
            val old = list.getOrNull(idx)
            // Terminal states never regress — a straggler in_progress frame
            // after completion is wire noise, not a resurrected agent.
            val effStatus = when {
                old?.status in SUBAGENT_TERMINAL &&
                    status !in SUBAGENT_TERMINAL -> old!!.status
                else -> status ?: old?.status ?: "pending"
            }
            val terminal = effStatus in SUBAGENT_TERMINAL
            val now = System.currentTimeMillis()
            val next = Subagent(
                id = wireId ?: old?.id ?: call.toolCallId,
                toolCallId = call.toolCallId,
                title = title ?: old?.title
                    ?: prompt?.lineSequence()?.firstOrNull()?.take(80)
                    ?: "子代理",
                status = effStatus,
                prompt = prompt ?: old?.prompt,
                detail = detail ?: old?.detail,
                result = wireResult
                    ?: if (terminal) detail ?: old?.detail ?: old?.result
                    else old?.result,
                startedAt = old?.startedAt ?: now,
                endedAt = if (terminal) old?.endedAt?.takeIf { it > 0 } ?: now
                else 0L,
                childSessionId = agentId ?: subagentChildSessionId(call)
                    ?: old?.childSessionId,
                childSessionUrl = subagentMetaStr(
                    call, "cognition.ai/childSessionUrl",
                ) ?: old?.childSessionUrl,
                turnId = old?.turnId
                    ?: currentMessages.lastOrNull { it.kind == Kind.User }?.id
                    ?: 0L,
            )
            if (idx < 0) list + next
            else list.toMutableList().apply { set(idx, next) }
        }
    }

    /**
     * `_meta[key]` as a string — a bare primitive, or an object whose
     * `status`/`state`/`id`/`url`/`sessionId` member carries the value.
     */
    private fun subagentMetaStr(call: ToolCallInfo, key: String): String? =
        when (val v = call._meta?.get(key)) {
            is JsonPrimitive -> v.content.takeIf { it.isNotBlank() && it != "null" }
            is JsonObject -> v.strField("status", "state", "id", "url", "sessionId")
            else -> null
        }

    /** `cognition.ai/childSessionId`, else the childSessionUrl's tail. */
    private fun subagentChildSessionId(call: ToolCallInfo): String? =
        subagentMetaStr(call, "cognition.ai/childSessionId")
            ?: subagentMetaStr(call, "cognition.ai/childSessionUrl")
                ?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() }

    /** The task prompt out of `rawInput` (Task-style calls carry `prompt`). */
    private fun subagentPromptOf(call: ToolCallInfo): String? =
        (call.rawInput as? JsonObject)
            ?.strField("prompt", "instruction", "task", "description", "input")
            ?.takeIf { it.isNotBlank() }

    /** t3's `formatSubagentDisplayTitle`: drop the "Subagent:" prefix. */
    private fun String.subagentDisplayTitle(): String =
        replace(Regex("^Subagent:\\s*", RegexOption.IGNORE_CASE), "")

    /**
     * Wire status onto pending/working/background/completed/failed/stopped —
     * covers both ACP tool_call statuses (pending/in_progress/completed/
     * failed) and Devin's richer `agentStatus` vocabulary.
     */
    private fun normalizeSubagentStatus(raw: String?): String? =
        when (raw?.lowercase()) {
            null -> null
            "in_progress", "running", "working", "active",
            "waiting", "idle", "foreground" -> "working"
            "background", "backgrounded" -> "background"
            "completed", "complete", "done", "finished",
            "success", "succeeded" -> "completed"
            "failed", "error", "errored" -> "failed"
            "cancelled", "canceled", "stopped", "interrupted", "killed" -> "stopped"
            else -> "pending"
        }

    /** `_cognition.ai/subagent/cancel` — stop a live subagent. */
    fun subagentCancel(id: String) =
        subagentAction(id) { client.subagentCancel(sessionId, it) }

    /** `_cognition.ai/subagent/background` — move off the foreground. */
    fun subagentBackground(id: String) =
        subagentAction(id) { client.subagentBackground(sessionId, it) }

    /** `_cognition.ai/subagent/foreground` — bring back to the foreground. */
    fun subagentForeground(id: String) =
        subagentAction(id) { client.subagentForeground(sessionId, it) }

    private fun subagentAction(
        subagentId: String,
        call: suspend (String) -> Unit,
    ) {
        scope.launch {
            try {
                call(subagentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // -32601 answers the capability probe — the surface isn't
                // there on this build; hide the action chips like revert's.
                if ((e as? AcpException)?.code == JSONRPC_METHOD_NOT_FOUND) {
                    onSubagentUnsupported?.invoke()
                }
                append(Kind.Error, "子代理操作失败: ${e.display()}")
            }
        }
    }

    // ---- session config --------------------------------------------------------

    /**
     * Devin reports modes/models as `configOptions` (categories "mode" and
     * "model") on both `session/new` and `session/load`; the ACP `modes`/
     * `models` fields are the fallback shape.
     */
    fun applySessionConfig(result: SessionNewResult) {
        val modes = result.resolvedModes()
        val models = result.resolvedModels()
        _ui.update {
            it.copy(
                modes = modes?.availableModes ?: it.modes,
                currentModeId = modes?.currentModeId ?: it.currentModeId,
                models = models?.availableModels ?: it.models,
                currentModelId = models?.currentModelId ?: it.currentModelId,
                extraConfigOptions = result.configOptions.filter { o -> o.isExtra() },
            )
        }
    }

    /** Options surfaced in the model sheet beyond mode/model (effort, …). */
    private fun ConfigOption.isExtra(): Boolean =
        id != "mode" && id != "model" &&
            category != "mode" && category != "model"

    /** `config_option_update` re-sends the options array after a change. */
    private fun applyConfigOptions(options: List<ConfigOption>) {
        options.forEach { opt ->
            val choices = opt.options
            when (opt.id) {
                "mode" -> _ui.update {
                    it.copy(
                        modes = choices.map { c -> SessionMode(c.value, c.name, c.description) },
                        currentModeId = opt.currentValue ?: it.currentModeId,
                    )
                }
                "model" -> _ui.update {
                    it.copy(
                        models = choices.map { c -> SessionModel(c.value, c.name, c.description) },
                        currentModelId = opt.currentValue ?: it.currentModelId,
                    )
                }
            }
        }
        options.filter { it.isExtra() }.forEach { opt ->
            _ui.update { st ->
                val idx = st.extraConfigOptions.indexOfFirst { it.id == opt.id }
                st.copy(
                    extraConfigOptions = if (idx >= 0) {
                        st.extraConfigOptions.toMutableList().apply { set(idx, opt) }
                    } else {
                        st.extraConfigOptions + opt
                    },
                )
            }
        }
    }

    // ---- drafts ----------------------------------------------------------------

    fun setDraft(text: String) {
        _draft.value = text.take(MAX_DRAFT_CHARS)
    }

    /**
     * Pin/replace/clear the composer's quote (null clears). A blank quote is
     * kept — clearing the field mid-edit in the citation sheet must not yank
     * the sheet out from under the user's cursor; [mergedWithCitation]
     * already treats an empty quote as no citation.
     */
    fun setDraftCitation(citation: CitationAttachment?) {
        _draftCitation.value = citation
    }

    /**
     * Add a review comment to the composer. The first pins the citation
     * slot; later ones fold their quote block into the draft text rather
     * than silently overwriting the pinned citation.
     */
    fun addReviewCitation(citation: CitationAttachment) {
        if (_draftCitation.value == null) {
            _draftCitation.value = citation
            return
        }
        val block = mergedWithCitation("", citation).trimEnd()
        val cur = _draft.value
        _draft.value = (if (cur.isBlank() || cur.endsWith("\n")) cur else "$cur\n\n")
            .plus(block).take(MAX_DRAFT_CHARS)
    }

    /**
     * The workspace's `git diff` result — [mode] `uncommitted` for the
     * Git 未提交变更 scope, `branch` for the 分支对比 scope (merge-base
     * against the default branch).
     */
    suspend fun fetchGitDiff(mode: String): GitDiffResult {
        val fetcher = gitDiffFetcher
            ?: throw IllegalStateException("git diff unavailable without a bridge")
        return fetcher(mode)
    }

    /** The workspace's file paths for the composer's @file picker (N6.2). */
    suspend fun fetchWorkspaceFiles(): List<String> {
        val lister = workspaceFileLister
            ?: throw IllegalStateException("file list unavailable without a bridge")
        return lister()
    }

    /**
     * The bridge's fuzzy workspace search — the @-picker's typed-query
     * feed of files AND directories (A7.3). No bridge → empty.
     */
    suspend fun searchWorkspace(query: String): List<FsSearchItem> =
        workspaceSearcher?.invoke(query) ?: emptyList()

    /** One directory level of the workspace tree — the 文件 sheet (W8.1). */
    suspend fun listWorkspaceDir(path: String): FsDirListing {
        val lister = workspaceDirLister
            ?: throw IllegalStateException("dir listing unavailable without a bridge")
        return lister(path)
    }

    /** File content for the source viewer — text or the binary marker (W8.1). */
    suspend fun readWorkspaceFile(path: String): FsReadResult {
        val reader = workspaceFileReader
            ?: throw IllegalStateException("file read unavailable without a bridge")
        return reader(path)
    }

    // ---- git quick ops (W8.2) --------------------------------------------------

    /** `/git/status`: branch, ahead/behind and per-file counts — the Git sheet. */
    suspend fun fetchGitStatus(): GitStatus {
        val fetcher = gitStatusFetcher
            ?: throw IllegalStateException("git status unavailable without a bridge")
        return fetcher()
    }

    /** `/git/branches`: local branches + current + default. */
    suspend fun fetchGitBranches(): GitBranches {
        val lister = gitBranchesLister
            ?: throw IllegalStateException("git branches unavailable without a bridge")
        return lister()
    }

    /** `/git/checkout`: switch ([branch]) or create-and-switch ([createBranch]). */
    suspend fun gitCheckout(branch: String?, createBranch: String?): GitOpResult {
        val runner = gitCheckoutRunner
            ?: throw IllegalStateException("git checkout unavailable without a bridge")
        return runner(branch, createBranch)
    }

    /** `/git/commit`: `add --` the selected files then `commit -m`. */
    suspend fun gitCommit(
        files: List<String>,
        message: String,
        createBranch: String?,
    ): GitOpResult {
        val committer = gitCommitter
            ?: throw IllegalStateException("git commit unavailable without a bridge")
        return committer(files, message, createBranch)
    }

    /** `/git/push`: push the current branch (`-u origin HEAD` without upstream). */
    suspend fun gitPush(): GitOpResult {
        val pusher = gitPusher
            ?: throw IllegalStateException("git push unavailable without a bridge")
        return pusher()
    }

    /** `/git/pull`: fast-forward pull of the upstream. */
    suspend fun gitPull(): GitOpResult {
        val puller = gitPuller
            ?: throw IllegalStateException("git pull unavailable without a bridge")
        return puller()
    }

    /**
     * The agent's mentionable resources — devin's
     * `_cognition.ai/{rules,skills,plans}/list` behind one call so the
     * picker can fan out per kind. An agent without the surface answers
     * method_not_found; the caller treats that as an empty category (A7.3).
     */
    suspend fun mentionResources(kind: String): List<MentionResource> = when (kind) {
        "rule" -> client.listRules(sessionId)
        "skill" -> client.listSkills(sessionId)
        "plan" -> client.listPlans(sessionId)
        else -> emptyList()
    }

    private fun base64Bytes(byteCount: Int): Long = ((byteCount.toLong() + 2) / 3) * 4

    /** Exact-enough UTF-8 length after JSON string escaping, without encoding. */
    private fun jsonTextBytes(text: String): Long {
        var count = 2L // surrounding quotes
        var i = 0
        while (i < text.length) {
            val c = text[i]
            count += when (c) {
                '"', '\\', '\b', '\t', '\n', '\u000C', '\r' -> 2L
                else -> when {
                    c.code < 0x20 -> 6L
                    c.code < 0x80 -> 1L
                    c.code < 0x800 -> 2L
                    c.isHighSurrogate() && i + 1 < text.length &&
                        text[i + 1].isLowSurrogate() -> {
                        i++
                        4L
                    }
                    else -> 3L
                }
            }
            i++
        }
        return count
    }

    /**
     * Conservative final-frame estimate: exact Base64 inflation + JSON-escaped
     * draft text + bounded resource-link duplication, compared with the same
     * 3.75 MiB cap AcpClient enforces on the serialized frame.
     */
    private fun estimatePromptFrameBytes(
        text: String,
        attachments: List<ImageAttachment>,
    ): Long {
        val images = attachments.sumOf {
            base64Bytes(it.bytes.size) + 256L + it.mimeType.length
        }
        val mentions = BARE_MENTION_TOKEN.findAll(text).count().toLong()
        return images + jsonTextBytes(text) + mentions * MENTION_FRAME_OVERHEAD_BYTES + 4_096
    }

    private fun oversizeMessage(bytes: Long): String =
        "附件太大（${String.format(java.util.Locale.US, "%.1f", bytes / 1_000_000.0)} MB），请减少图片或缩短文字"

    fun setDraftAttachments(attachments: List<ImageAttachment>) {
        // Single enforcement point — keeps what fits under the wire cap so
        // the queue-edit path can't park an over-limit payload either. The
        // cap applies AFTER Base64 inflation, not to the compressed bytes.
        var sum = 0L
        val encodedCap = AcpClient.MAX_FRAME_BYTES - ATTACHMENT_RESERVE_BYTES
        val kept = attachments.filter { a ->
            val encoded = base64Bytes(a.bytes.size)
            (sum + encoded <= encodedCap).also { if (it) sum += encoded }
        }
        if (kept.size < attachments.size) {
            append(Kind.Error, "图片合计超过发送上限，超出的未添加")
        }
        _draftAttachments.value = kept
    }

    // ---- prompts ---------------------------------------------------------------

    /**
     * Send while idle. When a turn is running the message joins the queue
     * (Devin-style "Queue" semantics); use [steer] for an immediate
     * mid-turn interrupt, which `midTurnPrompts` support enables.
     *
     * Returns false when nothing was sent — the caller must keep the input
     * and attachments so the user doesn't lose them.
     */
    fun send(
        text: String,
        attachments: List<ImageAttachment> = emptyList(),
        mergeCitation: Boolean = true,
    ): Boolean {
        val citation = if (mergeCitation) _draftCitation.value else null
        val trimmed = text.trimEnd()
        if (trimmed.isBlank() && attachments.isEmpty() && citation == null) return false
        // `!` lines are user shell commands (A7.6): no citation merge, no
        // queue behind a running turn — the shell runs them right away.
        // Without the negotiated cap the `!` stays literal prompt text.
        if (attachments.isEmpty() && trimmed.startsWith("!") &&
            userShellCommandsEnabled?.invoke() == true
        ) {
            val cmd = trimmed.substring(1).trim()
            if (cmd.isNotEmpty()) {
                // The pinned citation was never sent — keep it for the
                // next prompt rather than silently dropping it (A7.6).
                sendShellCommand(cmd)
                return true
            }
        }
        val merged = mergedWithCitation(trimmed, citation)
        // A citation whose quote was blanked merges to nothing — don't
        // ship an empty prompt; the draft keeps its state so the user
        // can fix the quote or drop the chip.
        if (merged.isBlank() && attachments.isEmpty()) return false
        val estimated = estimatePromptFrameBytes(merged, attachments)
        if (estimated > AcpClient.MAX_FRAME_BYTES) {
            // Rejected before the echo/citation is consumed: the composer
            // keeps text + images so the user can trim and retry.
            append(Kind.Error, oversizeMessage(estimated))
            return false
        }
        if (mergeCitation) _draftCitation.value = null
        if (_ui.value.running || promptJob?.isActive == true) {
            // Queued prompts carry the attachments themselves — the bytes go
            // out when the queue drains, nothing is dropped.
            _queuedPrompts.update {
                it + QueuedPrompt(nextQueuedId.getAndIncrement(), merged, attachments)
            }
            return true
        }
        launchPrompt(merged, attachments)
        return true
    }

    /**
     * Render a draft citation as a leading markdown quote block — the same
     * text-only form t3code's citation sends, readable to the agent without
     * any new content-block type. Comment sits under the quote, then the
     * user's own text.
     */
    private fun mergedWithCitation(text: String, citation: CitationAttachment?): String {
        val quote = citation?.quotedText?.trim().orEmpty()
        if (quote.isEmpty()) return text
        return buildString(quote.length + text.length) {
            quote.lines().forEach { line -> append("> ").appendLine(line.trimEnd()) }
            if (citation != null && citation.comment.isNotBlank()) {
                append(">\n> ").appendLine(citation.comment.trim())
            }
            if (text.isNotEmpty()) appendLine() // blank line ends the quote block
            append(text)
        }
    }

    /**
     * Refs the @-picker inserted — `@{kind}:` + a ref that may contain
     * spaces can't be re-derived from the draft text at send time.
     * Insertion-ordered and bounded: a stale hint must never grow the set
     * unbounded across a long session.
     */
    private val mentionRefHints = LinkedHashSet<String>()

    /** The picker inserted `@{kind}:{ref}` — remember the verbatim ref. */
    fun registerMentionRef(ref: String) {
        if (!mentionRefHints.add(ref) || mentionRefHints.size <= 200) return
        // Over the cap: evict the oldest — a hint from hundreds of picks
        // ago is likelier stale than recent ones.
        mentionRefHints.remove(mentionRefHints.first())
    }

    /** Persisted alongside the draft — spaced refs must survive a restart. */
    fun mentionRefHintsSnapshot(): List<String> = mentionRefHints.toList()

    /** Restore path for [mentionRefHintsSnapshot] (draft round-trip). */
    fun setMentionRefHints(refs: List<String>) {
        refs.forEach(::registerMentionRef)
    }

    /** Interrupt the running turn with a new instruction right now. */
    fun steer(text: String) {
        val trimmed = text.trimEnd()
        // `!` mid-turn: a shell command isn't a turn instruction — it runs
        // in the shell without interrupting the agent.
        if (userShellCommandsEnabled?.invoke() == true && trimmed.startsWith("!")) {
            val cmd = trimmed.substring(1).trim()
            if (cmd.isNotEmpty()) {
                sendShellCommand(cmd)
                return
            }
        }
        // The menu item can outlive the turn it was opened for: without a
        // running turn this is an ordinary send, never a steered interrupt.
        if (!_ui.value.running) {
            send(text, _draftAttachments.value)
            return
        }
        val merged = mergedWithCitation(trimmed, _draftCitation.value).trimEnd()
        // Blank text + a blanked quote = nothing to steer; keep the draft.
        if (merged.isBlank()) return
        val estimated = estimatePromptFrameBytes(merged, emptyList())
        if (estimated > AcpClient.MAX_FRAME_BYTES) {
            append(Kind.Error, oversizeMessage(estimated))
            return
        }
        _draftCitation.value = null
        steerMerged(merged)
    }

    /** Send an already-merged steer — a queued item's text carries its own quote block. */
    private fun steerMerged(merged: String) {
        endCurrentTurnSegment()
        forcedEnd = false
        append(Kind.User, merged, steered = true)
        promptAcked = true // the turn is live; a steer failure isn't a lost echo
        // Same LAZY start as launchPrompt — the job must be steerJob before
        // its body's rising-edge refresh runs.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            remoteTurn = false // our own call now speaks for the turn
            openTurnGate() // a turn IS in flight again
            val epoch = turnEpoch
            refreshRunning()
            try {
                // Same block assembly as send — @-mentions steer as
                // resource_links, not literal tokens.
                val blocks = withContext(promptEncodingDispatcher) {
                    buildBlocks(merged, emptyList())
                }
                client.promptBlocks(sessionId, blocks)
                    .let { reportStopReason(it.stopReason) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                append(Kind.Error, "打断失败: ${e.display()}")
            } finally {
                // Our own prompt response never returns journaled — this
                // job's end IS the turn's end. Drop any remoteTurn latch a
                // post-job chunk set so running can't wedge on, and close
                // the gate so a LATER straggler can't latch it back. The
                // epoch guard keeps a peer turn that opened mid-job — its
                // frames aren't ours to fold.
                if (turnEpoch == epoch) {
                    if (steerJob == coroutineContext[Job]) remoteTurn = false
                    turnEnded = true
                }
                // Under the hub's turn signal a peer prompt may outlive our
                // job — carry its state forward instead of going dark.
                if (turnSignalSeen && !forcedEnd) {
                    remoteTurn = hubTurnRunning && promptJob?.isActive != true
                }
                // Same self-exclusion as launchPrompt's finally.
                if (steerJob === coroutineContext[Job]) steerJob = null
                refreshRunning()
            }
        }
        steerJob = job
        job.start()
    }

    /**
     * The queue sheet's 立即转向: pull the item out of the queue and get it
     * in front of the agent NOW. A text-only item steers into the running
     * turn via midTurnPrompts (the turn keeps its context); an image
     * prompt can't ride mid-turn blocks, so its send-now is cancel-then-
     * send — the interrupted turn ends, the prompt starts fresh.
     */
    fun steerQueued(id: Long) {
        // A tap landing after the turn ended must not call cancel/steer on
        // it — leave the item queued; it drains normally.
        if (!_ui.value.running) return
        val q = _queuedPrompts.value.firstOrNull { it.id == id } ?: return
        if (q.text.isBlank() && q.attachments.isEmpty()) return
        _queuedPrompts.update { q2 -> q2.filterNot { it.id == id } }
        // The item went out — an open edit on it resolves to "keep the
        // typed text" rather than resurrecting the stashed draft.
        if (_editingQueuedId.value == q.id) endQueuedEdit(keepDraft = true)
        if (q.attachments.isEmpty()) {
            steerMerged(q.text)
            return
        }
        runCatching { client.cancel(sessionId) }
        // cancelTurn's watchdog contract, keyed on the ABOUT-TO-BE-STALE
        // job: launchPrompt reassigns promptJob, so an identity check like
        // cancelTurn's could never reap a hung old request.
        val stale = promptJob
        scope.launch {
            delay(CANCEL_WATCHDOG_MS)
            if (stale?.isActive == true) {
                stale.cancel()
                append(Kind.System, "本轮已强制结束")
            }
        }
        launchPrompt(q.text, q.attachments, steered = true)
    }

    fun cancelQueued(id: Long) {
        var removed: QueuedPrompt? = null
        _queuedPrompts.update { q ->
            removed = q.firstOrNull { it.id == id }
            q.filterNot { it.id == id }
        }
        if (removed != null && removed.id == _editingQueuedId.value) {
            endQueuedEdit(keepDraft = false)
        }
    }

    /**
     * Pull queued[id]'s text + images into the composer as an edit: the
     * item stays queued (a "编辑中" badge marks it) and saving rewrites it in
     * place. The prior draft is stashed and restored on save/cancel.
     */
    fun beginQueuedEdit(id: Long) {
        val q = _queuedPrompts.value.firstOrNull { it.id == id } ?: return
        // Re-tapping the item already being edited must keep the typed
        // text — re-seeding would silently discard it.
        if (_editingQueuedId.value == id) return
        // Switching items commits the in-flight edit to its own item first;
        // the restored draft then becomes this edit's stash.
        if (_editingQueuedId.value != null) saveQueuedEdit()
        if (_editingQueuedId.value == null) {
            queuedEditStash = Triple(
                _draft.value, _draftAttachments.value, _draftCitation.value,
            )
        }
        _editingQueuedId.value = q.id
        _draft.value = q.text
        _draftAttachments.value = q.attachments
        _draftCitation.value = null // the item's quote is already in its text
    }

    fun cancelQueuedEdit() = endQueuedEdit(keepDraft = false)

    /**
     * Write the composer's text + images back into the edited queue item.
     * A blank-text/no-image save removes the item outright — it could only
     * drain as an empty prompt — and an item that already left the queue
     * (drained/cancelled) just ends the edit, keeping the typed text.
     */
    fun saveQueuedEdit() {
        val id = _editingQueuedId.value ?: return
        // A citation added during the edit merges into the item's text —
        // its chip belongs to the edit session, not the stashed draft.
        val text = mergedWithCitation(_draft.value.trimEnd(), _draftCitation.value)
        val attachments = _draftAttachments.value
        val estimated = estimatePromptFrameBytes(text, attachments)
        if (estimated > AcpClient.MAX_FRAME_BYTES) {
            // Stay in edit mode with the user's text/images intact.
            append(Kind.Error, oversizeMessage(estimated))
            return
        }
        var stillQueued = true
        _queuedPrompts.update { q ->
            val i = q.indexOfFirst { it.id == id }
            stillQueued = i >= 0
            when {
                // Blank text + no images: a save means the item is emptied —
                // it could only drain as an empty prompt, so drop it.
                text.isBlank() && attachments.isEmpty() ->
                    q.filterNot { it.id == id }
                i < 0 -> q
                else -> q.toMutableList().apply {
                    set(i, q[i].copy(text = text, attachments = attachments))
                }
            }
        }
        // The citation merged into the saved item is spent; when the item
        // already went out on its own, keepDraft leaves it attached to the
        // live draft alongside the typed text.
        if (stillQueued) _draftCitation.value = null
        // A target that already went out on its own keeps the typed text
        // as the new draft rather than restoring the pre-edit stash.
        endQueuedEdit(keepDraft = !stillQueued)
    }

    /**
     * Exit queue-edit mode. [keepDraft] = the item already went out on its
     * own (drained/steered): the typed text stays as the live draft instead
     * of restoring the stash. Otherwise the pre-edit draft is restored.
     */
    private fun endQueuedEdit(keepDraft: Boolean) {
        _editingQueuedId.value = null
        val stash = queuedEditStash
        queuedEditStash = null
        if (!keepDraft && stash != null) {
            _draft.value = stash.first
            _draftAttachments.value = stash.second
            _draftCitation.value = stash.third
        }
    }

    /**
     * Re-send a message whose echo was marked 未发送: drop the dead item and
     * put the original text + image bytes through the normal send path again
     * (it queues when a turn is running). A no-op when the send can't go out
     * (e.g. session gone) — the failed bubble stays put then.
     */
    fun resend(item: ChatItem) {
        if (item.kind != Kind.User || !item.failed) return
        // Double-tap guard: the captured item still reads failed=true a
        // frame after the removal below, so gate on the echo still being
        // in the transcript instead.
        if (currentMessages.none { it.id == item.id }) return
        if (item.attachmentCount > 0 && item.attachments.isEmpty()) {
            // Cache-restored echoes keep the image COUNT but not the bytes —
            // sending the text alone would silently drop the pictures.
            append(Kind.Error, "图片未被缓存，无法随消息重发")
            return
        }
        // The resent text is verbatim — a draft citation pinned now belongs
        // to the next message, not this failed echo.
        if (!send(item.text, item.attachments, mergeCitation = false)) return
        mutateMessages { list -> list.filterNot { it.id == item.id } }
    }

    /**
     * Write the plan card's markdown into the session workspace as
     * [PLAN_FILE_NAME] via the bridge's `/fs/write`. Feedback lands in the
     * transcript as a System/Error line — the card itself stays stateless.
     */
    fun savePlanToWorkspace(markdown: String) {
        val writer = workspaceFileWriter
        scope.launch {
            try {
                if (writer == null) throw AcpException("bridge 不支持文件写入")
                writer(PLAN_FILE_NAME, markdown.trimEnd() + "\n")
                append(Kind.System, "计划已保存到 $PLAN_FILE_NAME")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                append(Kind.Error, "计划保存失败: ${e.display()}")
            }
        }
    }

    private fun drainQueue() {
        val next = _queuedPrompts.value.firstOrNull() ?: return
        _queuedPrompts.update { it.drop(1) }
        // It sent with its original text — keep any in-flight edits as draft.
        if (_editingQueuedId.value == next.id) endQueuedEdit(keepDraft = true)
        launchPrompt(next.text, next.attachments)
    }

    private fun launchPrompt(
        text: String,
        attachments: List<ImageAttachment>,
        steered: Boolean = false,
    ) {
        forcedEnd = false
        // The echo keeps the raw text — UserBubble renders the "[N 张图片]"
        // suffix — so UserChunk dedup matches and resend() replays verbatim.
        val userItem = append(
            Kind.User, text, attachments = attachments, steered = steered,
        )
        promptAcked = false
        // LAZY + start(): the store scope runs on Main.immediate, so a plain
        // launch would execute the body (and its rising-edge refresh) before
        // promptJob is assigned — running would only light up a WS round
        // trip later, on the hub's turn_running echo.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            remoteTurn = false // our own job now speaks for the turn
            openTurnGate() // a turn IS in flight again
            val epoch = turnEpoch
            refreshRunning()
            try {
                // Multi-megabyte Base64 belongs off Main; queue drains and
                // steers ride this same coroutine path.
                val blocks = withContext(promptEncodingDispatcher) {
                    buildBlocks(text, attachments)
                }
                val result = client.promptBlocks(sessionId, blocks)
                onSessionReady?.invoke(sessionId, cwd)
                reportStopReason(result.stopReason)
                if (currentMessages.isNotEmpty()) {
                    notifier.notifyTurnDone(
                        _ui.value.sessionTitle?.takeIf { it.isNotBlank() } ?: "DevinGo",
                        sessionId,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.display()
                if (isQuotaText(msg)) {
                    // A quota-class JSON-RPC error gets the recovery card
                    // too (stopReason isn't the only carrier — M9.2).
                    appendUsageLimit(msg)
                } else if (!promptAcked) {
                    // No turn activity ever arrived — the agent likely never
                    // received the prompt, so flag the local echo accordingly.
                    markFailed(userItem.id)
                    append(Kind.Error, "$msg（消息可能未送达）")
                } else {
                    append(Kind.Error, msg)
                }
            } finally {
                // The job's end IS the turn's end — close the gate so a
                // post-job straggler can't latch remoteTurn back on, unless
                // a newer turn already opened it (peer prompt mid-job).
                if (turnEpoch == epoch) turnEnded = true
                // Under the hub's turn signal a peer prompt may outlive our
                // job — carry its state forward instead of going dark.
                if (turnSignalSeen && !forcedEnd) {
                    remoteTurn = hubTurnRunning && steerJob?.isActive != true
                }
                // A job is still isActive inside its own finally — left in
                // place, refreshRunning below would count this finished turn
                // as live and the falling edge (UI idle, queue drain) would
                // never fire.
                if (promptJob === coroutineContext[Job]) promptJob = null
                // refreshRunning's falling edge releases the next queued
                // prompt — no explicit drain here or it would send two.
                refreshRunning()
                // The echo's image bytes exist only to resend a 未发送
                // message — once it isn't flagged failed they're dead
                // weight (the badge reads attachmentCount instead).
                if (attachments.isNotEmpty()) {
                    mutateMessages { list ->
                        list.map {
                            if (it.id == userItem.id && !it.failed) {
                                it.copy(attachments = emptyList())
                            } else {
                                it
                            }
                        }
                    }
                }
            }
        }
        promptJob = job
        job.start()
    }

    /**
     * Compose the prompt's content blocks: image attachments first, then
     * the text — `@{kind}:{ref}` mention tokens lift into `resource_link`
     * blocks carrying devin's `cognition.ai` mention `_meta` (the agent
     * resolves mention-path against the session's advertised mentionTypes;
     * A7.3), while bare `@path` tokens keep their N6.2 file link.
     */
    private fun buildBlocks(text: String, attachments: List<ImageAttachment>): List<ContentBlock> {
        val blocks = mutableListOf<ContentBlock>()
        attachments.forEach { a ->
            blocks += ContentBlock(
                type = "image",
                data = Base64.encodeToString(a.bytes, Base64.NO_WRAP),
                mimeType = a.mimeType,
            )
        }
        val buf = StringBuilder()
        fun flushText() {
            if (buf.isNotBlank()) {
                blocks += ContentBlock(type = "text", text = buf.toString().trimEnd())
                buf.clear()
            }
        }
        // Bare-@path pass over one text segment (N6.2): a post-whitespace
        // `@token` that looks path-ish becomes a file resource_link. Text
        // between tokens copies verbatim — newlines and indentation in the
        // prompt survive.
        fun bareMentions(seg: String) {
            var cur = 0
            for (match in BARE_MENTION_TOKEN.findAll(seg)) {
                if (match.range.first > 0 && !seg[match.range.first - 1].isWhitespace()) continue
                val ref = match.value.substring(1).trimMentionTail()
                val looksLikePath = ref.isNotEmpty() && !ref.contains(':') &&
                    (ref.contains('/') || ref.contains('\\') || ref.contains('.'))
                if (!looksLikePath) continue
                buf.append(seg, cur, match.range.first)
                flushText()
                // A `#L` anchor is client-side chrome — the agent resolves
                // the path literally, so strip it out of the URI (W8.1).
                blocks += ContentBlock(
                    type = "resource_link",
                    uri = fileUri(ref.substringBefore('#')),
                    name = ref,
                )
                cur = match.range.last + 1
            }
            buf.append(seg, cur, seg.length)
        }
        var cursor = 0
        for (match in SEND_MENTION_TOKEN.findAll(text)) {
            // A hint-matched ref can swallow this token's start (a spaced
            // path containing "@kind:") — it was consumed, not a mention.
            if (match.range.first < cursor) continue
            // A mid-word `@` (emails, handles) is not a mention token.
            if (match.range.first > 0 && !text[match.range.first - 1].isWhitespace()) continue
            val kind = match.groupValues[1]
            val refStart = match.range.last + 1
            // A picker-inserted ref can hold spaces — a registered ref wins;
            // a typed mention stays one whitespace-free word. The hint must
            // end on a whitespace/EOL boundary or a stale hint would eat a
            // longer typed token's tail (foo bar ← foo barista).
            val ref = mentionRefHints.asSequence()
                .filter {
                    text.startsWith(it, refStart) &&
                        text.getOrNull(refStart + it.length)?.isWhitespace() != false
                }
                .maxByOrNull { it.length }
                ?: text.substring(refStart)
                    .takeWhile { !it.isWhitespace() }
                    .trimMentionTail()
            if (ref.isEmpty()) continue
            bareMentions(text.substring(cursor, match.range.first))
            blocks += mentionBlock(kind, ref, "@$kind:$ref")
            cursor = refStart + ref.length
        }
        bareMentions(text.substring(cursor))
        flushText()
        if (blocks.isEmpty()) blocks += ContentBlock(type = "text", text = text)
        return blocks
    }

    /**
     * `@{kind}:{ref}` → the resource_link devin reads: file-ish kinds
     * resolve to file:// URIs, `url`/`web` carry their own URL, and the
     * rest ride a `cognition://<type>/<ref>` URI — the real payload is the
     * `_meta` mention record (resource-link-type / mention-path /
     * mention-text, plus the kind's id field; key names verified in the
     * agent binary, A7.3).
     */
    private fun mentionBlock(kind: String, ref: String, source: String): ContentBlock {
        val linkType = when (kind) {
            "folder" -> "directory"
            "session" -> "conversation"
            "image" -> "file"
            else -> kind
        }
        // `@file:path#L10-L25` quotes carry the anchor for the composer;
        // the wire needs the plain path — devin resolves it literally.
        val wireRef = if (linkType == "file" || linkType == "directory") {
            ref.substringBefore('#')
        } else {
            ref
        }
        val uri = when (linkType) {
            "file", "directory" -> fileUri(wireRef)
            "url", "web" -> ref
            else -> "cognition://$linkType/$ref"
        }
        val meta = buildJsonObject {
            put("cognition.ai/resource-link-type", linkType)
            put("cognition.ai/mention-path", wireRef)
            put("cognition.ai/mention-text", source)
            when (linkType) {
                "conversation" -> put("cognition.ai/session-id", ref)
                "codemap" -> put("cognition.ai/codemap-id", ref)
            }
        }
        return ContentBlock(
            type = "resource_link",
            uri = uri,
            name = if (linkType == "file" || linkType == "directory") {
                ref.substringAfterLast('/').substringAfterLast('\\').ifEmpty { ref }
            } else {
                ref
            },
            _meta = meta,
        )
    }

    private fun fileUri(rel: String): String {
        val base = cwd.replace('\\', '/').trimEnd('/')
        val path = rel.replace('\\', '/').trimStart('/')
        return "file:///$base/$path"
    }

    /** Trailing sentence punctuation isn't part of a mention ref. */
    private fun String.trimMentionTail(): String =
        trimEnd(*",;:!?)]}'\"".toCharArray())

    /** Non-`end_turn` stop reasons get a visible system line. */
    private fun reportStopReason(stopReason: String?) {
        when (stopReason) {
            null, "end_turn" -> {}
            "cancelled" -> append(Kind.System, "本轮已取消")
            "max_tokens" -> append(Kind.System, "达到输出上限")
            "refusal" -> append(Kind.System, "被拒绝")
            "quota_exhausted" -> appendUsageLimit(stopReason)
            else -> append(Kind.System, stopReason)
        }
    }

    /**
     * Quota-class text on a prompt error (M9.2): matches the agent's
     * "Quota exhausted"/"usage limit"/"rate limit" family plus the
     * `quota_exhausted` enum spelling — the recovery card's trigger when
     * the failure arrives as an exception rather than a stopReason.
     */
    private fun isQuotaText(msg: String): Boolean =
        msg.contains("quota", ignoreCase = true) ||
            msg.contains("usage limit", ignoreCase = true) ||
            msg.contains("rate limit", ignoreCase = true) ||
            msg.contains("额度") || msg.contains("配额")

    /**
     * The M9.2 quota/rate-limit recovery card: headline + the wire's raw
     * reason in [detail].
     */
    private fun appendUsageLimit(raw: String) {
        append(Kind.UsageLimit, "额度已用尽", detail = raw)
    }

    /**
     * The UsageLimit card's 重试: [fallbackModel] (设置里的回退模型，逗号
     * 列表取第一个) is applied through session/set_config_option first,
     * then the user message that tripped the quota resends verbatim. The
     * card flips to 已重试 so the button can't fire twice.
     */
    fun retryUsageLimit(card: ChatItem, fallbackModel: String?) {
        if (card.kind != Kind.UsageLimit || card.status == "retried") return
        val idx = currentMessages.indexOfLast { it.id == card.id }
        if (idx < 0) return
        val user = currentMessages.take(idx)
            .lastOrNull { it.kind == Kind.User } ?: return
        if (user.attachmentCount > 0 && user.attachments.isEmpty()) {
            // Same guard as resend: cache-restored echoes keep the image
            // COUNT but not the bytes — text-only resend would drop them.
            append(Kind.Error, "图片未被缓存，无法随消息重发")
            return
        }
        val model = fallbackModel?.split(',')
            ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (model != null) setModel(model)
        if (!send(user.text, user.attachments, mergeCitation = false)) return
        mutateMessages { list ->
            list.map {
                if (it.id == card.id) it.copy(status = "retried") else it
            }
        }
    }

    fun cancelTurn() {
        runCatching { client.cancel(sessionId) }
        _ui.update { it.copy(cancelling = true) }
        // Watchdog: if the agent never answers session/cancel, the prompt
        // request would hang and `running` would stay true forever. Steer
        // jobs need the same protection — they don't ride promptJob.
        // Idempotent — composer, capsule and elicitation stops all land
        // here; a second tap while one watchdog is armed must not arm a twin.
        val jobs = listOfNotNull(promptJob, steerJob).distinct()
        if (jobs.isEmpty()) {
            _ui.update { it.copy(cancelling = false) }
            return
        }
        if (cancelWatch?.isActive == true && watchedJobs == jobs.toSet()) return
        watchedJobs = jobs.toSet()
        cancelWatch = scope.launch {
            delay(CANCEL_WATCHDOG_MS)
            // A steer does not cancel the original prompt request — both can
            // still be awaiting devin. Force-ending the round must reap every
            // job captured for it, or the surviving one keeps running=true.
            val stuck = jobs.filter { job ->
                job.isActive && (promptJob === job || steerJob === job)
            }
            if (stuck.isNotEmpty()) {
                forcedEnd = true
                remoteTurn = false
                hubTurnRunning = false
                hubTurnStartedAtMs = 0L
                _ui.update { it.copy(cancelling = false) }
                stuck.forEach { it.cancel() }
                append(Kind.System, "已强制结束本轮，等待 Devin 确认")
            }
        }
    }

    fun setMode(modeId: String) {
        val before = _ui.value.currentModeId
        _ui.update { it.copy(currentModeId = modeId) }
        applyConfigChange(
            failure = "切换模式失败",
            revert = {
                _ui.update { if (it.currentModeId == modeId) it.copy(currentModeId = before) else it }
            },
        ) { client.setMode(sessionId, modeId) }
    }

    /** Generic config setter for extraConfigOptions (effort and friends). */
    fun setConfigOption(configId: String, value: String) {
        val before = _ui.value.extraConfigOptions.firstOrNull { it.id == configId }?.currentValue
        fun withValue(v: String?) = _ui.update { st ->
            st.copy(
                extraConfigOptions = st.extraConfigOptions.map {
                    if (it.id == configId) it.copy(currentValue = v) else it
                },
            )
        }
        withValue(value)
        applyConfigChange(
            failure = "切换设置失败",
            revert = {
                val now = _ui.value.extraConfigOptions.firstOrNull { it.id == configId }
                if (now?.currentValue == value) withValue(before)
            },
        ) { client.setConfigOption(sessionId, configId, value) }
    }

    fun setModel(modelId: String) {
        val before = _ui.value.currentModelId
        _ui.update { it.copy(currentModelId = modelId) }
        applyConfigChange(
            failure = "切换模型失败",
            revert = {
                _ui.update { if (it.currentModelId == modelId) it.copy(currentModelId = before) else it }
            },
        ) { client.setModel(sessionId, modelId) }
    }

    /**
     * Send one config change and settle the picker on the agent's answer:
     * the response's option set is authoritative (a model switch resets the
     * effort level and swaps its choices), and a rejected change rolls the
     * optimistic value back so the top bar never names a setting that
     * isn't in effect.
     */
    private fun applyConfigChange(
        failure: String,
        revert: () -> Unit,
        call: suspend () -> List<ConfigOption>,
    ) {
        scope.launch {
            try {
                val options = call()
                applyConfigOptions(options)
                // The answer is the agent's complete set: an option the new
                // model doesn't offer (no effort levels) must leave the sheet.
                if (options.isNotEmpty()) {
                    _ui.update { st ->
                        st.copy(
                            extraConfigOptions = st.extraConfigOptions.filter { o ->
                                options.any { it.id == o.id }
                            },
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                revert()
                append(Kind.Error, "$failure: ${e.display()}")
            }
        }
    }

    // ---- rename / share (M9.1) ---------------------------------------------------

    /** Optimistic title after a successful rename — the wire event echoes too. */
    fun setTitleLocal(title: String) {
        _ui.update { it.copy(sessionTitle = title) }
    }

    /**
     * `_cognition.ai/session/share` — a guest-view URL when the agent
     * build has a share handler; null when it doesn't ("no share handler
     * configured" is a normal error, the caller just shares without one).
     */
    suspend fun sessionShareUrl(): String? = try {
        client.shareSession(sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * The transcript rendered as a clean Markdown document for the share
     * sheet: user/agent text verbatim, thinking as a blockquote, tool
     * calls as a summarized bullet list with fenced detail, plans as a
     * task checklist. Reads [messages] — the model's collapse of
     * thoughts/tools into WorkRows is presentation-only.
     */
    fun exportMarkdown(): String = buildString {
        val title = _ui.value.sessionTitle?.takeIf { it.isNotBlank() } ?: sessionId
        appendLine("# $title")
        appendLine()
        appendLine("- 会话: `$sessionId`")
        if (cwd.isNotBlank()) appendLine("- 目录: `$cwd`")
        appendLine()
        // The streaming tail holds the freshest text of the last item —
        // swap it in so a share mid-turn isn't truncated.
        val tail = _streamingTail.value
        val items = _messages.value.map {
            if (tail != null && it.id == tail.id) tail else it
        }
        items.forEach { m ->
            when (m.kind) {
                Kind.User -> {
                    appendLine("## 用户")
                    appendLine()
                    appendLine(m.text)
                    if (m.attachmentCount > 0) {
                        appendLine()
                        appendLine("*附件: ${m.attachmentCount} 张图片*")
                    }
                }
                Kind.Agent -> {
                    appendLine("## Devin")
                    appendLine()
                    appendLine(m.text)
                }
                Kind.Thought -> {
                    appendLine("> **思考**")
                    m.text.lineSequence().forEach { appendLine("> $it") }
                }
                Kind.Tool -> {
                    val state = when (m.status) {
                        "completed" -> ""
                        null -> ""
                        else -> " — ${m.status}"
                    }
                    appendLine("- **${m.text}**$state")
                    m.detail?.takeIf { it.isNotBlank() }?.let { d ->
                        appendLine()
                        appendFenced(d)
                        if (m.detailTruncated) appendLine("\n*（输出已截断）*")
                    }
                    m.diffs.forEach { diff ->
                        appendLine()
                        appendLine("  变更 `${diff.path}`:")
                        appendFenced(diff.newText)
                    }
                    m.exitCode?.let { code -> appendLine("  `exit $code`") }
                }
                Kind.ShellCommand -> {
                    appendLine("- `${m.text}`" +
                        (m.exitCode?.let { " → exit $it" } ?: ""))
                    m.detail?.takeIf { it.isNotBlank() }?.let { d ->
                        appendLine()
                        appendFenced(d)
                    }
                }
                Kind.Plan -> {
                    m.planEntries.forEach { e ->
                        val done = e.status.orEmpty().let {
                            it.contains("complete", true) || it.contains("done", true)
                        }
                        appendLine("- [${if (done) "x" else " "}] ${e.content}")
                    }
                }
                Kind.System -> appendLine("> ${m.text}")
                Kind.Error -> appendLine("> ⚠ ${m.text}")
                Kind.Answered -> appendLine("> ${m.text}")
                Kind.Compaction -> {
                    appendLine("---")
                    appendLine("*${m.text}*")
                    appendLine("---")
                }
                Kind.UsageLimit -> {
                    appendLine("> ⚠ ${m.text}" +
                        (m.detail?.takeIf { it.isNotBlank() }
                            ?.let { " — $it" } ?: ""))
                }
            }
            appendLine()
        }
    }

    /** Fenced code block whose fence outranks any ``` runs in [text]. */
    private fun StringBuilder.appendFenced(text: String) {
        var fence = "```"
        while (text.contains(fence)) fence += "`"
        appendLine(fence)
        appendLine(text.trimEnd())
        appendLine(fence)
    }

    // ---- revert / fork ---------------------------------------------------------

    /** Populate the revert sheet's step list for this session. */
    fun loadRevertSteps() {
        // No eager null: while the sheet is open (list non-null) a
        // stepsUpdated refresh swaps in place — nulling would unmount it.
        scope.launch {
            try {
                _revertSteps.value = client.revertSteps(sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // -32601 is the capability probe's negative answer — the
                // agent build simply has no revert surface (P4).
                if ((e as? AcpException)?.code == JSONRPC_METHOD_NOT_FOUND) {
                    onRevertUnsupported?.invoke()
                }
                _revertSteps.value = emptyList()
                append(Kind.Error, "回退步骤获取失败: ${e.display()}")
            }
        }
    }

    fun dismissRevertSteps() {
        _revertSteps.value = null
    }

    /** Fork a new session off [stepId]; the caller opens the returned id. */
    suspend fun forkFromStep(stepId: String): String? = try {
        client.revertForkFromStep(sessionId, stepId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        append(Kind.Error, "分叉失败: ${e.display()}")
        null
    } finally {
        _revertSteps.value = null
    }

    /**
     * `_cognition.ai/revert/preview` for the sheet's selected step (A7.5).
     * [userMessageId] switches to the revertByUserMessageId target — the
     * caller passes it only when the agent negotiated that capability.
     * Throws: the sheet renders failure inline (non-fatal).
     */
    suspend fun revertPreview(stepId: String, userMessageId: String? = null): RevertPreview =
        client.revertPreview(sessionId, stepId, userMessageId)

    /**
     * In-place revert (A7.5): `revert/execute` rewinds this session's
     * history + workspace files. Null = failed (error row already
     * appended); the caller reloads the transcript on success.
     */
    suspend fun revertExecute(stepId: String, userMessageId: String? = null): RevertExecuteResult? =
        try {
            client.revertExecute(sessionId, stepId, userMessageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            append(Kind.Error, "回退失败: ${e.display()}")
            null
        } finally {
            _revertSteps.value = null
        }

    // ---- agent -> client requests -----------------------------------------------

    suspend fun handleAgentRequest(req: IncomingRequest) {
        // Journaled request frames surface no transcript event, so AcpClient
        // emits an ordered JournalSeq marker for them at dispatch — cursor
        // and backlog coverage flow through that ordered demux alone. This
        // handler runs concurrently with it and must not jump coverage
        // ahead, or a request at the backlog high-water could commit the
        // staged replay before the frames ahead of it are consumed.
        when (req.method) {
            AcpMethods.SESSION_REQUEST_PERMISSION -> handlePermission(req)
            AcpMethods.ELICITATION_CREATE,
            AcpMethods.SESSION_ELICITATION -> handleElicitation(req)
            // The agent closed a pending elicitation itself — drop the card,
            // don't answer the still-open create request.
            AcpMethods.ELICITATION_COMPLETE,
            AcpMethods.SESSION_ELICITATION_COMPLETE -> {
                dismissElicitation(elicitationIdFrom(req.params))
                req.respond(buildJsonObject {})
            }
            // The secret ask as a request (A7.6) — the notification/
            // `request_secret` spellings surface via SecretRequested.
            AcpMethods.SECRET_CREATE, "cognition.ai/secret/create" ->
                handleSecret(req)
            else -> req.respondError(JSONRPC_METHOD_NOT_FOUND, "DevinGo 不支持 ${req.method}")
        }
    }

    /** Must be called under [requestLock]. */
    private fun isResolvedRequestTombstoneLocked(requestId: Long?): Boolean =
        requestId != null && requestId >= 0 && requestId in resolvedRequestTombstones

    private fun isResolvedRequestTombstone(requestId: Long?): Boolean =
        synchronized(requestLock) { isResolvedRequestTombstoneLocked(requestId) }

    private suspend fun handlePermission(req: IncomingRequest) {
        val params = req.params?.let {
            runCatching { json.decodeFromJsonElement<RequestPermissionParams>(it) }.getOrNull()
        }
        if (params == null) {
            req.respondError(-32602, "invalid params")
            return
        }
        // Attach re-delivers still-open requests without _seq; the same wire
        // id means the same pending card — keep the newest (livest) responder.
        synchronized(requestLock) {
            openRequests.entries.firstOrNull { it.value.req.rpcId == req.rpcId }
                ?.let { it.value.req = req; return }
        }
        val requestId = req.requestKey ?: syntheticRequestKey.getAndDecrement()
        val choice = CompletableDeferred<String?>()
        val pending = PendingPermission(params.toolCall, params.options, choice, requestId)
        val entry = PermEntry(req, pending)
        // One lock covers map + queue — a teardown between them would
        // orphan the card.
        synchronized(requestLock) {
            // Re-check at registration time: the ordered resolution may have
            // landed after this concurrent handler started but before it got
            // here. Leaving the card now would make it unanswerable forever.
            if (isResolvedRequestTombstoneLocked(requestId)) return
            openRequests[requestId] = entry
            permissionQueue.addLast(pending)
            _pendingPermission.value = permissionQueue.firstOrNull()
            _pendingPermissionCount.value = permissionQueue.size
        }
        notifier.notifyPermissionPending(
            params.toolCall.title ?: params.toolCall.kind ?: "工具调用",
            sessionId,
        )
        // The gateway owns the pending-approval TTL — a request stays open
        // until the user answers or _devingo/permission_resolved lands.
        val optionId = choice.await()
        popPermission(pending)
        synchronized(requestLock) { openRequests.remove(requestId, entry) }
        if (entry.resolvedByPeer) return // a peer answered; the hub resolved it
        entry.req.respond(
            buildJsonObject {
                putJsonObject("outcome") {
                    if (optionId == null) {
                        put("outcome", "cancelled")
                    } else {
                        put("outcome", "selected")
                        put("optionId", optionId)
                    }
                }
            },
        )
    }

    /**
     * `_devingo/permission_resolved`: a peer answered request [requestId] —
     * the broadcast covers every agent→client request kind, so it resolves
     * both permissions and elicitations.
     */
    fun resolvePeerRequest(requestId: Long) {
        synchronized(requestLock) {
            if (resolvedRequestTombstones.add(requestId)) {
                resolvedRequestTombstoneOrder.addLast(requestId)
                while (resolvedRequestTombstoneOrder.size > 256) {
                    resolvedRequestTombstones.remove(resolvedRequestTombstoneOrder.removeFirst())
                }
            }
            openRequests[requestId]?.let {
                it.resolvedByPeer = true
                it.pending.choice.complete(RESOLVED_BY_PEER)
                return
            }
            openElicitations[requestId]?.let {
                it.resolvedByPeer = true
                it.pending.choice.complete(null)
            }
            openSecrets[requestId]?.let {
                it.resolvedByPeer = true
                it.pending.choice.complete(null)
            }
        }
    }

    // ---- elicitation (A7.2) -------------------------------------------------

    /**
     * `elicitation/create` (or the `session/elicitation` draft name): parse
     * the question form into the card's queue — the same pending-request
     * machinery permissions use (re-delivery dedupe, peer resolution,
     * teardown without a response). An unaskable form declines rather than
     * leaving the agent's request open.
     */
    private suspend fun handleElicitation(req: IncomingRequest) {
        val form = req.params?.let { ElicitationParser.parse(it) }
        if (form == null || form.questions.isEmpty()) {
            req.respond(buildJsonObject { put("action", "decline") })
            return
        }
        // Same wire id = the same pending card after an attach re-delivery.
        synchronized(requestLock) {
            openElicitations.entries.firstOrNull { it.value.req.rpcId == req.rpcId }
                ?.let { it.value.req = req; return }
        }
        val requestId = req.requestKey ?: syntheticRequestKey.getAndDecrement()
        val choice = CompletableDeferred<ElicitationReply?>()
        val pending = PendingElicitation(
            message = form.message,
            questions = form.questions,
            choice = choice,
            requestId = requestId,
        )
        val entry = ElicEntry(req, pending)
        // One lock covers map + queue — a teardown between them would
        // orphan the card.
        synchronized(requestLock) {
            if (isResolvedRequestTombstoneLocked(requestId)) return
            openElicitations[requestId] = entry
            elicitationQueue.addLast(pending)
            _pendingElicitation.value = elicitationQueue.firstOrNull()
            _pendingElicitationCount.value = elicitationQueue.size
        }
        notifier.notifyPermissionPending(
            "Devin 有问题需要你回答",
            sessionId,
            id = Notifier.ID_ELICITATION,
            headline = "DevinGo 需要回答",
        )
        val reply = choice.await()
        popElicitation(pending)
        synchronized(requestLock) { openElicitations.remove(requestId, entry) }
        // Peer answer / elicitation/complete / store teardown: never respond.
        if (entry.resolvedByPeer) return
        if (reply == null) {
            entry.req.respond(buildJsonObject { put("action", "cancel") })
        } else {
            if (reply.lines.isNotEmpty()) {
                // choice.await() resumed on the client dispatcher — hop
                // onto the store scope before touching the transcript.
                withContext(scope.coroutineContext.minusKey(Job)) {
                    append(
                        Kind.Answered,
                        text = if (reply.lines.size == 1) {
                            "已回答 · ${reply.lines.first()}"
                        } else {
                            "已回答 ${reply.lines.size} 个问题"
                        },
                        detail = reply.lines.joinToString("\n")
                            .takeIf { reply.lines.size > 1 },
                    )
                }
            }
            entry.req.respond(
                buildJsonObject {
                    put("action", "accept")
                    put("content", reply.content)
                },
            )
        }
    }

    /** `elicitationId` / `requestId` / `id` — devin's complete params. */
    private fun elicitationIdFrom(params: JsonElement?): Long? =
        (params as? JsonObject)?.let { o ->
            listOf("elicitationId", "requestId", "id").firstNotNullOfOrNull { k ->
                (o[k] as? JsonPrimitive)
                    ?.let { it.longOrNull ?: it.content.toLongOrNull() }
            }
        }

    private fun popElicitation(p: PendingElicitation) = synchronized(requestLock) {
        elicitationQueue.remove(p)
        _pendingElicitation.value = elicitationQueue.firstOrNull()
        _pendingElicitationCount.value = elicitationQueue.size
    }

    /**
     * Same contract as [clearPermissions]: a teardown never answers — the
     * hub's pending-request TTL re-delivers the elicitation after re-attach.
     */
    private fun clearElicitations() = synchronized(requestLock) {
        openElicitations.values.forEach { it.resolvedByPeer = true }
        elicitationQueue.forEach { it.choice.complete(null) }
        elicitationQueue.clear()
        openElicitations.clear()
        _pendingElicitation.value = null
        _pendingElicitationCount.value = 0
    }

    /**
     * The card's submit/dismiss; null = declined without answers. The
     * rendered card's identity is passed in — the exit-animation ghost
     * must not resolve a newly pushed head.
     */
    fun resolveElicitation(p: PendingElicitation, reply: ElicitationReply?) {
        if (_pendingElicitation.value === p) p.choice.complete(reply)
    }

    /**
     * `elicitation/complete` — the agent withdrew the elicitation (answered
     * elsewhere or dropped). Treated like a peer resolution: the create
     * request gets no response from us. An [elicitationId] that doesn't
     * match an open request is stale — dismiss nothing.
     */
    fun dismissElicitation(elicitationId: Long? = null) {
        synchronized(requestLock) {
            val target = if (elicitationId != null) {
                openElicitations[elicitationId]?.pending ?: return
            } else {
                _pendingElicitation.value ?: return
            }
            openElicitations[target.requestId]?.let {
                it.resolvedByPeer = true
                it.pending.choice.complete(null)
            }
        }
    }

    private fun popPermission(p: PendingPermission) = synchronized(requestLock) {
        permissionQueue.remove(p)
        _pendingPermission.value = permissionQueue.firstOrNull()
        _pendingPermissionCount.value = permissionQueue.size
    }

    /**
     * Abandon every queued request WITHOUT responding — the hub holds the
     * permission for its own TTL and re-delivers it after re-attach, so a
     * teardown here must not resolve it as "cancelled" agent-side.
     */
    private fun clearPermissions() = synchronized(requestLock) {
        openRequests.values.forEach { it.resolvedByPeer = true }
        permissionQueue.forEach { it.choice.complete(null) }
        permissionQueue.clear()
        openRequests.clear()
        _pendingPermission.value = null
        _pendingPermissionCount.value = 0
    }

    /** Called by the permission dialog; null = user dismissed -> "cancelled". */
    fun resolvePermission(optionId: String?) {
        _pendingPermission.value?.choice?.complete(optionId)
    }

    /**
     * The notification-action path: answer the SPECIFIC request named by
     * [requestId] (+ [toolCallId] cross-check — a recycled wire id can't
     * resolve a different tool call), wherever it sits in the queue.
     * 允许 only ever picks `allow_once` — a persistent grant must not be
     * handed out from the shade. `choice.complete` is the atomic
     * check-and-set: it returns false when the request is already answered
     * (in-app, a double tap, or `_devingo/permission_resolved`), so the
     * caller learns the action was stale and never decides twice.
     */
    fun resolvePermissionRequest(
        requestId: Long,
        toolCallId: String?,
        allow: Boolean,
    ): Boolean = synchronized(requestLock) {
        val p = openRequests[requestId]?.pending ?: return@synchronized false
        if (toolCallId != null && p.toolCall.toolCallId != toolCallId) {
            return@synchronized false
        }
        val option = if (allow) {
            p.options.firstOrNull { it.kind == "allow_once" }
        } else {
            p.options.firstOrNull { it.kind == "reject_once" }
                ?: p.options.firstOrNull { it.kind == "reject_always" }
        }
        p.choice.complete(option?.optionId)
    }

    // ---- secrets (A7.6) ---------------------------------------------------------

    /**
     * `_cognition.ai/secret/create` as an agent->client request: the card
     * queue works exactly like elicitation (re-delivery dedupe, peer
     * resolution, teardown without a response). An unparseable ask declines
     * rather than leaving the request open.
     */
    private suspend fun handleSecret(req: IncomingRequest) {
        // Same wire id = the same pending card after an attach re-delivery.
        synchronized(requestLock) {
            openSecrets.entries.firstOrNull { it.value.req?.rpcId == req.rpcId }
                ?.let { it.value.req = req; return }
        }
        val entry = req.params?.let { presentSecret(it, req) } ?: run {
            if (isResolvedRequestTombstone(req.requestKey)) return
            req.respondError(-32602, "invalid params")
            return
        }
        val reply = entry.pending.choice.await()
        popSecret(entry.pending)
        synchronized(requestLock) { openSecrets.remove(entry.pending.requestId, entry) }
        if (entry.resolvedByPeer) return
        // Mirror the notification path's transcript record — same action
        // must read the same whichever surface answered it (A7.6 review).
        if (reply == null) {
            entry.req?.respond(secretResult("decline", entry.pending, null))
            withContext(scope.coroutineContext.minusKey(Job)) {
                append(Kind.Answered, "已拒绝提供密钥 ${entry.pending.label}")
            }
        } else {
            entry.req?.respond(secretResult("save", entry.pending, reply.value))
            withContext(scope.coroutineContext.minusKey(Job)) {
                append(Kind.Answered, "已发送密钥 ${entry.pending.label}")
            }
        }
    }

    /**
     * Enqueue the secret card — shared by the request path ([req] set) and
     * the notification/`request_secret` path (null: a save goes out as a
     * client->agent `secret/create` call, matching SecretCreateParams).
     * Returns the [SecretEntry], null when the ask has nothing to ask with.
     */
    private fun presentSecret(params: JsonObject, req: IncomingRequest?): SecretEntry? {
        val requestId = req?.requestKey ?: syntheticRequestKey.getAndDecrement()
        val choice = CompletableDeferred<SecretReply?>()
        val pending = parseSecret(params, choice, requestId) ?: return null
        val entry = SecretEntry(req, pending)
        // One lock covers map + queue — a teardown between them would
        // orphan the card.
        synchronized(requestLock) {
            if (req != null && isResolvedRequestTombstoneLocked(requestId)) return null
            openSecrets[requestId] = entry
            secretQueue.addLast(pending)
            _pendingSecret.value = secretQueue.firstOrNull()
            _pendingSecretCount.value = secretQueue.size
        }
        notifier.notifyPermissionPending(
            "Devin 请求密钥 ${pending.label}",
            sessionId,
            id = Notifier.ID_SECRET,
            headline = "DevinGo 需要密钥",
        )
        if (req == null) {
            scope.launch {
                val reply = choice.await()
                popSecret(pending)
                synchronized(requestLock) { openSecrets.remove(requestId, entry) }
                if (entry.resolvedByPeer) return@launch
                if (reply == null) {
                    withContext(scope.coroutineContext.minusKey(Job)) {
                        append(Kind.Answered, "已拒绝提供密钥 ${pending.label}")
                    }
                    return@launch
                }
                try {
                    client.createSecret(
                        sessionId,
                        reply.value,
                        secretName = pending.envVarName ?: pending.secretName,
                        secretType = pending.secretType,
                        saveScope = pending.saveScope,
                        shellId = pending.shellId,
                        sensitive = pending.sensitive,
                    )
                    withContext(scope.coroutineContext.minusKey(Job)) {
                        append(Kind.Answered, "已发送密钥 ${pending.label}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    append(Kind.Error, "密钥发送失败: ${e.display()}")
                }
            }
        }
        return entry
    }

    /**
     * The card's save/dismiss; null = declined. The rendered card's identity
     * is passed in — an exit-animation ghost must not resolve a new head.
     */
    fun resolveSecret(p: PendingSecret, reply: SecretReply?) {
        if (_pendingSecret.value === p) p.choice.complete(reply)
    }

    /**
     * SecretPromptMeta rides the ask's `_meta` (flat keys tolerated too) —
     * `cognition.ai/secretName|envVarName|secretType|saveScope|sensitive|
     * secretInstructions`. A card with neither a name nor a reason is
     * unaskable.
     */
    private fun parseSecret(
        params: JsonObject,
        choice: CompletableDeferred<SecretReply?>,
        requestId: Long,
    ): PendingSecret? {
        val meta = params["_meta"] as? JsonObject
        fun pick(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            ((meta?.get(k) ?: params[k]) as? JsonPrimitive)?.contentOrNull
        }
        val label = pick(
            "cognition.ai/secretName", "cognition.ai/envVarName",
            "secretName", "envVarName", "label", "title", "name", "key",
        )
        val reason = pick(
            "cognition.ai/secretInstructions", "secretInstructions",
            "reason", "message", "instructions", "description", "prompt",
        )
        if (label == null && reason == null) return null
        return PendingSecret(
            label = label ?: "密钥",
            secretName = pick("cognition.ai/secretName", "secretName"),
            envVarName = pick("cognition.ai/envVarName", "envVarName"),
            shellId = pick(
                "cognition.ai/shellId", "shellId",
                "cognition.ai/terminalId", "terminalId",
            ),
            reason = reason,
            secretType = pick("cognition.ai/secretType", "secretType", "secret_type"),
            saveScope = pick("cognition.ai/saveScope", "saveScope", "save_scope"),
            sensitive = pick("cognition.ai/sensitive", "sensitive")
                ?.toBooleanStrictOrNull() ?: true,
            choice = choice,
            requestId = requestId,
        )
    }

    /**
     * The request-path result: `action` save/decline plus the typed value,
     * echoed under both flat and SecretPromptMeta `_meta` spellings — the
     * two agent builds read different keys.
     */
    private fun secretResult(
        action: String,
        pending: PendingSecret,
        value: String?,
    ): JsonObject = buildJsonObject {
        put("action", action)
        value?.let {
            put("secretValue", it)
            put("secret_value", it)
        }
        putJsonObject("_meta") {
            put("cognition.ai/action", action)
            // The "密钥" fallback label is a display placeholder — never
            // echo it as the stored credential's name (A7.6 review).
            (pending.envVarName ?: pending.secretName)?.let {
                put("cognition.ai/envVarName", it)
                put("cognition.ai/secretName", it)
            }
            pending.secretType?.let { put("cognition.ai/secretType", it) }
            pending.saveScope?.let { put("cognition.ai/saveScope", it) }
            pending.shellId?.let { put("cognition.ai/shellId", it) }
        }
    }

    private fun popSecret(p: PendingSecret) = synchronized(requestLock) {
        secretQueue.remove(p)
        _pendingSecret.value = secretQueue.firstOrNull()
        _pendingSecretCount.value = secretQueue.size
    }

    /**
     * Same contract as [clearPermissions]: a teardown never answers — the
     * ask's TTL expires agent-side and the frame re-arrives after attach.
     */
    private fun clearSecrets() = synchronized(requestLock) {
        openSecrets.values.forEach { it.resolvedByPeer = true }
        secretQueue.forEach { it.choice.complete(null) }
        secretQueue.clear()
        openSecrets.clear()
        _pendingSecret.value = null
        _pendingSecretCount.value = 0
    }

    // ---- user shell commands + background shells (A7.6) -------------------------

    /**
     * `!cmd` → a single text block flagged `_meta.userShellCommand` (devin
     * rejects prompts carrying more than one). The transcript echo is a
     * [Kind.ShellCommand] `$ cmd` line; a matching `commandStarted` binds
     * its terminalId so the completion can stamp the exit badge.
     */
    private fun sendShellCommand(command: String) {
        val item = append(Kind.ShellCommand, "$ $command", status = "pending")
        synchronized(pendingShellCommands) {
            pendingShellCommands.getOrPut(command) { ArrayDeque() }.addLast(item.id)
            // Lifecycle-less agents never resolve these — bound the map.
            while (pendingShellCommands.values.sumOf { it.size } > 50) {
                val first = pendingShellCommands.entries.first()
                first.value.removeFirst()
                if (first.value.isEmpty()) pendingShellCommands.remove(first.key)
            }
        }
        scope.launch {
            try {
                client.promptBlocks(
                    sessionId,
                    listOf(
                        ContentBlock(
                            type = "text",
                            text = command,
                            _meta = buildJsonObject {
                                put("cognition.ai/userShellCommand", true)
                            },
                        ),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(pendingShellCommands) {
                    pendingShellCommands[command]?.let { q ->
                        q.remove(item.id)
                        if (q.isEmpty()) pendingShellCommands.remove(command)
                    }
                }
                mutateMessages { list ->
                    list.map {
                        if (it.id == item.id) {
                            it.copy(status = "failed", detail = e.display())
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    /**
     * `_cognition.ai/terminal/commandStarted`: upsert the shell row and bind
     * a matching `!` echo's terminalId. An agent background shell whose
     * tool call already registered a row re-keys onto the wire terminalId.
     * [live] gates the echo bind — a replayed start frame must not steal a
     * pending `!` entry whose own start hasn't arrived yet.
     */
    private fun onShellStarted(ev: AcpEvent.TerminalCommandStarted, live: Boolean) {
        val echoId = if (live) {
            synchronized(pendingShellCommands) {
                pendingShellCommands[ev.command]?.removeFirstOrNull()?.also {
                    if (pendingShellCommands[ev.command]?.isEmpty() == true) {
                        pendingShellCommands.remove(ev.command)
                    }
                }
            }
        } else {
            null
        }
        if (echoId != null) {
            mutateMessages { list ->
                list.map {
                    if (it.id == echoId) {
                        it.copy(toolCallId = ev.terminalId, status = "running")
                    } else {
                        it
                    }
                }
            }
        }
        // A tool-sourced row for the same running command IS this shell —
        // re-key it to the lifecycle id instead of listing the shell twice.
        val rekey = _backgroundShells.value.firstOrNull {
            it.terminalId != ev.terminalId && it.running &&
                it.command == ev.command && it.terminalId in toolShellIds
        }
        if (rekey != null) {
            toolShellIds.remove(rekey.terminalId)
            _backgroundShells.update { list ->
                list.map {
                    if (it.terminalId == rekey.terminalId) {
                        it.copy(
                            terminalId = ev.terminalId,
                            startedAt = System.currentTimeMillis(),
                        )
                    } else {
                        it
                    }
                }
            }
        }
        upsertShell(
            BackgroundShell(
                terminalId = ev.terminalId,
                command = ev.command,
                status = "running",
                startedAt = System.currentTimeMillis(),
                userShell = echoId != null,
                itemId = echoId ?: -1L,
            ),
        )
    }

    /** `_cognition.ai/terminal/commandCompleted` — stamp code + output tail. */
    private fun onShellCompleted(ev: AcpEvent.TerminalCommandCompleted) {
        val old = _backgroundShells.value.firstOrNull { it.terminalId == ev.terminalId }
        upsertShell(
            BackgroundShell(
                terminalId = ev.terminalId,
                command = old?.command ?: "",
                status = if (old?.status == "killed") "killed"
                else if (ev.exitCode != null && ev.exitCode != 0) "failed"
                else "completed",
                exitCode = ev.exitCode,
                output = ev.output?.takeLast(SHELL_OUTPUT_CAP),
                startedAt = old?.startedAt ?: 0L,
                userShell = old?.userShell ?: false,
                itemId = old?.itemId ?: -1L,
            ),
        )
        val echoId = old?.itemId?.takeIf { it >= 0 }
        val status = _backgroundShells.value
            .firstOrNull { it.terminalId == ev.terminalId }?.status
        mutateMessages { list ->
            list.map {
                // The itemId bind can be lost to a cache restore — the
                // echo's toolCallId (terminalId) survives, match on it.
                val match = if (echoId != null) {
                    it.id == echoId
                } else {
                    it.kind == Kind.ShellCommand && it.toolCallId == ev.terminalId
                }
                if (match) {
                    it.copy(
                        status = status,
                        exitCode = ev.exitCode,
                        detail = ev.output?.takeLast(SHELL_OUTPUT_CAP)
                            ?: it.detail,
                        detailTruncated = (ev.output?.length ?: 0) >
                            SHELL_OUTPUT_CAP,
                    )
                } else {
                    it
                }
            }
        }
    }

    /**
     * Sheet's 终止 → `_cognition.ai/terminal/killBackgroundShell`. Marks the
     * row killed once the call lands; the completion event then freezes it
     * (a nonzero exit there doesn't flip "killed" back to "failed").
     */
    fun killBackgroundShell(terminalId: String) {
        scope.launch {
            try {
                client.killBackgroundShell(sessionId, terminalId)
                _backgroundShells.update { list ->
                    list.map {
                        if (it.terminalId == terminalId && it.running) {
                            it.copy(status = "killed")
                        } else {
                            it
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                append(Kind.Error, "终止后台命令失败: ${e.display()}")
            }
        }
    }

    /**
     * A tool call flagged background (`_meta` `cognition.ai/background*` or
     * `rawInput` `background_shell`/`is_background`) IS a shell-manager
     * terminal — mirror it into the sheet keyed by its shell/toolCall id.
     * A later commandStarted for the same command re-keys onto terminalId.
     */
    private fun trackBackgroundShell(call: ToolCallInfo) {
        val meta = call._meta
        val raw = call.rawInput as? JsonObject
        fun truthy(o: JsonObject?, vararg keys: String): Boolean =
            keys.any { k ->
                (o?.get(k) as? JsonPrimitive)?.let {
                    it.booleanOrNull == true || it.contentOrNull == "true"
                } == true
            }
        val flagged = truthy(
            meta, "cognition.ai/background", "cognition.ai/backgroundRequested",
        ) || truthy(raw, "is_background", "background", "background_shell")
        if (!flagged) return
        val shellId = meta?.strField("cognition.ai/backgroundShellId")
            ?: raw?.strField("shell_id", "shellId", "terminal_id", "terminalId")
            ?: call.toolCallId
        toolShellIds += shellId
        upsertShell(
            BackgroundShell(
                terminalId = shellId,
                command = meta?.strField("cognition.ai/backgroundCommand")
                    ?: raw?.strField("command")
                    ?: toolTitleOf(call) ?: call.toolCallId,
                status = when (call.status) {
                    "completed" -> "completed"
                    "failed" -> "failed"
                    else -> "running"
                },
                exitCode = exitCodeOf(call),
                startedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun upsertShell(shell: BackgroundShell) {
        _backgroundShells.update { list ->
            val idx = list.indexOfFirst { it.terminalId == shell.terminalId }
            val merged = if (idx >= 0) {
                val old = list[idx]
                shell.copy(
                    command = shell.command.ifEmpty { old.command },
                    startedAt = if (old.startedAt > 0) old.startedAt else shell.startedAt,
                    userShell = old.userShell || shell.userShell,
                    itemId = if (shell.itemId >= 0) shell.itemId else old.itemId,
                )
            } else {
                shell
            }
            val next = if (idx < 0) {
                list + merged
            } else {
                list.toMutableList().apply { set(idx, merged) }
            }
            // Finished rows beyond the cap drop oldest-first — killed rows
            // are terminal too, only running rows and tool keys stay.
            val finished = next.withIndex()
                .filter { !it.value.running }
                .map { it.index }
            val extra = finished.size - MAX_SHELLS
            if (extra <= 0) {
                next
            } else {
                val drop = finished.take(extra).toSet()
                val dropped = next.filterIndexed { i, _ -> i in drop }
                toolShellIds.removeAll(dropped.map { it.terminalId })
                next.filterIndexed { i, _ -> i !in drop }
            }
        }
    }

    // ---- compaction divider (A7.6) ----------------------------------------------

    /**
     * `_cognition.ai/compaction` → one transcript divider updated in place:
     * `started` appends the shimmering row, `completed/failed/cancelled`
     * freezes it. When the frame carries no after-count the next
     * `usage_update` fills it (see onNonChunkEvent).
     */
    private fun onCompaction(ev: AcpEvent.CompactionUpdate) {
        if (ev.tokensBefore != null) compactionBefore = ev.tokensBefore
        when (compactionStatusOf(ev.status)) {
            "in_progress" -> {
                compactionAfterPending = false
                compactionItemId = append(
                    Kind.Compaction,
                    compactionText(ev.status),
                    status = "in_progress",
                    detail = compactionDetail(ev.tokensBefore, null),
                ).id
            }
            else -> {
                val status = compactionStatusOf(ev.status)
                updateCompactionItem(status, compactionBefore, ev.tokensAfter)
                // No wire count — the next usage_update IS the after count.
                compactionAfterPending =
                    status == "completed" && ev.tokensAfter == null
            }
        }
    }

    private fun updateCompactionItem(status: String, before: Long?, after: Long?) {
        val detail = compactionDetail(before, after)
        mutateMessages { list ->
            var idx = compactionItemId?.let { target ->
                list.indexOfLast { it.id == target && it.kind == Kind.Compaction }
            } ?: -1
            if (idx < 0) {
                // A restored divider lost compactionItemId — heal IT rather
                // than appending a second divider for the same compaction.
                idx = list.indexOfLast {
                    it.kind == Kind.Compaction &&
                        (it.status == "in_progress" || it.status == "failed")
                }
            }
            if (idx >= 0) {
                val old = list[idx]
                list.toMutableList().apply {
                    set(
                        idx,
                        old.copy(
                            text = compactionText(status),
                            status = status,
                            detail = detail ?: old.detail,
                        ),
                    )
                }
            } else {
                capMessages(
                    list + ChatItem(
                        nextItemId++, Kind.Compaction, compactionText(status),
                        status = status, detail = detail,
                    ),
                )
            }
        }
    }

    private fun compactionStatusOf(status: String?): String {
        val s = status?.lowercase().orEmpty()
        return when {
            s.contains("fail") || s.contains("error") -> "failed"
            s.contains("cancel") -> "cancelled"
            s.contains("complete") || s.contains("done") ||
                s.contains("finish") || s.contains("success") -> "completed"
            else -> "in_progress"
        }
    }

    /** "128k → 40k" label, or null when the wire reported neither count. */
    private fun compactionDetail(before: Long?, after: Long?): String? {
        if (before == null && after == null) return null
        fun fmt(n: Long?) = n?.let {
            if (it >= 1000) "${it / 1000}k" else it.toString()
        } ?: "?"
        return "${fmt(before)} → ${fmt(after)}"
    }

    // ---- transcript assembly ---------------------------------------------------

    /**
     * Route a transcript mutation to the staged copy while a replay is in
     * flight, else to [_messages]. Reads use [currentMessages].
     */
    private inline fun mutateMessages(transform: (List<ChatItem>) -> List<ChatItem>) {
        val s = staged
        if (s != null) {
            val out = transform(s)
            // Kotlin's list operators already produce ArrayLists; keeping that
            // allocation avoids copying it a second time for every replayed
            // frame. Fall back for genuinely immutable results.
            @Suppress("UNCHECKED_CAST")
            staged = out as? MutableList<ChatItem> ?: out.toMutableList()
        } else {
            _messages.update(transform)
        }
    }

    /**
     * Hot-path mutation: replay frames edit the staged ArrayList in place;
     * the published live transcript still gets a fresh immutable snapshot.
     */
    private inline fun mutateMessagesInPlace(transform: (MutableList<ChatItem>) -> Unit) {
        val s = staged
        if (s != null) {
            transform(s)
        } else {
            _messages.update { list ->
                list.toMutableList().also(transform)
            }
        }
    }

    private fun refreshRunning() {
        val running = remoteTurn || promptJob?.isActive == true ||
            steerJob?.isActive == true
        val was = _ui.value.running
        if (running == was) {
            // The hub's turnStartedAt can still land without an edge —
            // an attach/marker arriving while the turn was already believed
            // live. Keep the mirror current so the live-activity chronometer
            // sees the real start, not the local approximation.
            val mirror = if (running) hubTurnStartedAtMs else 0L
            if (_ui.value.turnStartedAtMs != mirror) {
                _ui.update { it.copy(turnStartedAtMs = mirror) }
            }
            return
        }
        if (running) {
            // A steer adds another user segment without an idle edge — this
            // start therefore remains the whole turn's start, not the newest
            // segment's. Recompute only on a genuine idle→running edge.
            // The hub's turnStartedAt (C1) wins when present: it survives
            // reconnects and predates this app's observation of the turn.
            val lastUserId = currentMessages.lastOrNull { it.kind == Kind.User }?.id
            activeTurnStartMs = hubTurnStartedAtMs.takeIf { it > 0 }
                ?: lastUserId?.let { _turnTimes.value[it]?.start }
                ?: System.currentTimeMillis()
        } else {
            // Falling edge: stamp the end time on the latest user's turn.
            val now = System.currentTimeMillis()
            val lastUserId = currentMessages.lastOrNull { it.kind == Kind.User }?.id
            if (lastUserId != null) {
                _turnTimes.update { map ->
                    map[lastUserId]?.takeIf { it.end == null }
                        ?.let { map + (lastUserId to it.copy(end = now)) } ?: map
                }
            }
            activeTurnStartMs = 0L
        }
        _ui.update {
            // The cancel button re-arms on the real falling edge, before the
            // next queued prompt makes running true again in the same frame.
            if (running) {
                it.copy(
                    running = true,
                    activeTurnStartMs = activeTurnStartMs,
                    turnStartedAtMs = hubTurnStartedAtMs,
                )
            } else {
                it.copy(
                    running = false,
                    cancelling = false,
                    activeTurnStartMs = 0,
                    turnStartedAtMs = 0,
                )
            }
        }
        // The turn that just ended may have been a REMOTE one — there's no
        // local promptJob whose finally would release the queue. Drain on
        // every falling edge or those prompts stall out of order — but never
        // onto a dead socket, where each send would be marked undelivered.
        if (!running && canDrain()) drainQueue()
    }

    private fun compactionText(status: String?): String {
        val s = status?.lowercase().orEmpty()
        return when {
            s.contains("fail") || s.contains("error") -> "上下文压缩失败"
            s.contains("complete") || s.contains("done") ||
                s.contains("finish") || s.contains("success") -> "上下文压缩完成"
            s.contains("cancel") -> "上下文压缩已取消"
            else -> "上下文压缩中…"
        }
    }

    private fun appendStreaming(kind: Kind, text: String, live: Boolean = true) {
        if (streamKind != null && (streamKind != kind || streamLive != live)) {
            flushStreaming()
        }
        streamKind = kind
        streamLive = live
        streamBuf.append(text)
        if (streamBuf.length >= FLUSH_CHARS) {
            flushStreaming()
        } else {
            scheduleStreamFlush()
        }
    }

    private fun scheduleStreamFlush() {
        if (flushJob?.isActive == true) return
        // A long message re-parses more markdown per flush — relax the
        // cadence once the target item passes ~4KB (U3; parsing itself
        // stays incremental inside the renderer).
        val committed = currentMessages.lastOrNull()
            ?.takeIf { it.id == streamingId }?.text?.length ?: 0
        val interval = if (committed + streamBuf.length >= STREAM_RELAX_CHARS) {
            FLUSH_INTERVAL_SLOW_MS
        } else {
            FLUSH_INTERVAL_MS
        }
        flushJob = scope.launch {
            delay(interval)
            flushStreaming()
        }
    }

    /** Commit buffered chunks into their transcript item. */
    private fun flushStreaming() {
        flushJob?.cancel()
        flushJob = null
        val kind = streamKind
        if (kind == null) {
            streamBuf.setLength(0)
            return
        }
        if (streamBuf.isEmpty()) return
        val chunk = streamBuf.toString()
        streamBuf.setLength(0)
        mutateMessagesInPlace { list ->
            val last = list.lastOrNull()
            if (last != null && last.id == streamingId && last.kind == kind) {
                list[list.lastIndex] = last.copy(text = last.text + chunk)
            } else {
                // Non-live chunks are attach/load replay — the item must
                // never run the fresh-entry animation (U5.2).
                val item = ChatItem(nextItemId++, kind, chunk, isReplay = !streamLive)
                streamingId = item.id
                if (kind == Kind.User && streamLive) noteTurnStart(item.id)
                list.add(item)
                capMessagesInPlace(list)
            }
        }
    }

    /** Cap the transcript at [MAX_MESSAGES], keeping the first [KEEP_HEAD] items. */
    private fun capMessages(list: List<ChatItem>): List<ChatItem> {
        if (list.size <= MAX_MESSAGES + CAP_BATCH) return list
        val head = list.take(KEEP_HEAD)
        val capped = head + list.drop(KEEP_HEAD).drop(list.size - MAX_MESSAGES)
        // Turn timings keyed on evicted items would leak for the store's
        // lifetime — drop them with the items.
        val kept = capped.mapTo(HashSet()) { it.id }
        _turnTimes.update { t -> t.filterKeys { it in kept } }
        return capped
    }

    /** Batch-cap an already mutable transcript without another full copy. */
    private fun capMessagesInPlace(list: MutableList<ChatItem>) {
        if (list.size <= MAX_MESSAGES + CAP_BATCH) return
        val capped = capMessages(list)
        list.clear()
        list.addAll(capped)
    }

    private fun noteTurnStart(itemId: Long) {
        _turnTimes.update { it + (itemId to TurnTiming(System.currentTimeMillis(), null)) }
    }

    /** A steer ends the previous user segment even though the whole turn continues. */
    private fun endCurrentTurnSegment() {
        val now = System.currentTimeMillis()
        val lastUserId = currentMessages.lastOrNull { it.kind == Kind.User }?.id ?: return
        _turnTimes.update { map ->
            map[lastUserId]?.takeIf { it.end == null }
                ?.let { map + (lastUserId to it.copy(end = now)) } ?: map
        }
    }

    fun append(
        kind: Kind,
        text: String,
        status: String? = null,
        toolCallId: String? = null,
        toolKind: String? = null,
        detail: String? = null,
        detailTruncated: Boolean = false,
        exitCode: Int? = null,
        attachments: List<ImageAttachment> = emptyList(),
        steered: Boolean = false,
        transport: Boolean = false,
    ): ChatItem {
        flushStreaming()
        val item = ChatItem(
            nextItemId++, kind, text, status, toolCallId,
            toolKind = toolKind,
            detail = detail, detailTruncated = detailTruncated,
            exitCode = exitCode, attachments = attachments,
            attachmentCount = attachments.size, steered = steered,
            transport = transport,
        )
        streamingId = null
        // A Kind.User here is always a live local echo (replayed user text
        // arrives through the streaming path, gated by streamLive).
        if (kind == Kind.User) noteTurnStart(item.id)
        mutateMessagesInPlace { list ->
            list.add(item)
            capMessagesInPlace(list)
        }
        return item
    }

    private fun markFailed(itemId: Long) {
        mutateMessages { list ->
            list.map { if (it.id == itemId) it.copy(failed = true) else it }
        }
    }

    /** A call reclassified as a subagent mid-flight leaves its row behind. */
    private fun removeToolRow(toolCallId: String) {
        mutateMessages { list ->
            if (list.none { it.toolCallId == toolCallId }) {
                list
            } else {
                list.filterNot { it.toolCallId == toolCallId }
            }
        }
    }

    private fun updateTool(call: ToolCallInfo) {
        // A background-flagged exec call is also a shell-manager terminal —
        // mirror it into the 后台命令 sheet (A7.6).
        trackBackgroundShell(call)
        // A subagent call can lose its kind/_meta on later updates — keep
        // routing it to the subagent list instead of surfacing a stray row.
        if (_subagents.value.any { it.toolCallId == call.toolCallId }) {
            upsertSubagent(call)
            return
        }
        mutateMessages { list ->
            val idx = list.indexOfLast { it.toolCallId == call.toolCallId }
            if (idx < 0) {
                val detail = toolDetailOf(call)
                capMessages(
                    list + ChatItem(
                        nextItemId++, Kind.Tool,
                        toolTitleOf(call) ?: call.kind ?: "tool call",
                        call.status, call.toolCallId,
                        toolKind = toolKindOf(call),
                        detail = detail?.text,
                        detailTruncated = detail?.headTruncated == true,
                        exitCode = exitCodeOf(call),
                        diffs = toolDiffsOf(call),
                    ),
                )
            } else {
                val old = list[idx]
                val diffs = toolDiffsOf(call)
                val detail = toolDetailOf(call)
                list.toMutableList().apply {
                    set(idx, old.copy(
                        text = toolTitleOf(call) ?: old.text,
                        status = call.status ?: old.status,
                        toolKind = toolKindOf(call) ?: old.toolKind,
                        detail = detail?.text ?: old.detail,
                        detailTruncated = detail?.headTruncated ?: old.detailTruncated,
                        exitCode = exitCodeOf(call) ?: old.exitCode,
                        diffs = if (diffs.isEmpty()) old.diffs else diffs,
                    ))
                }
            }
        }
    }

    /** `diff` content blocks carry the full old/new file text for DiffCards. */
    private fun toolDiffsOf(call: ToolCallInfo): List<ToolDiff> =
        (call.content as? JsonArray)
            ?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                if (o["type"].strOrNull() != "diff") return@mapNotNull null
                val path = o["path"].strOrNull() ?: return@mapNotNull null
                ToolDiff(
                    path = path,
                    oldText = o["oldText"].strOrNull(),
                    newText = o["newText"].strOrNull() ?: "",
                )
            }
            .orEmpty()

    /** Detail text + whether its head was dropped (command output tail-keep). */
    private data class ToolDetail(val text: String, val headTruncated: Boolean)

    /**
     * Extract a human-readable preview from a tool call's content/locations.
     * Exec output keeps the TAIL (the newest lines matter — the transcript
     * flags the dropped head à la t3code's "Earlier output not shown");
     * everything else keeps the head.
     */
    private fun toolDetailOf(call: ToolCallInfo): ToolDetail? {
        val parts = mutableListOf<String>()
        (call.locations as? JsonArray)?.forEach { loc ->
            (loc as? JsonObject)
                ?.get("path").strOrNull()
                ?.let { parts.add("📄 $it") }
        }
        (call.content as? JsonArray)?.forEach { item ->
            val o = item as? JsonObject ?: return@forEach
            when (o["type"].strOrNull()) {
                "content" -> (o["content"] as? JsonObject)
                    ?.get("text").strOrNull()?.let { parts.add(it) }
                "diff" -> o["path"].strOrNull()?.let { parts.add("diff: $it") }
                "terminal" -> (o["output"] ?: o["terminal"]).strOrNull()
                    ?.let { parts.add(it) }
            }
        }
        val joined = parts.joinToString("\n").takeIf { it.isNotBlank() }
            ?: return null
        return if (toolKindOf(call) == "execute") {
            ToolDetail(joined.takeLast(TOOL_DETAIL_CAP), joined.length > TOOL_DETAIL_CAP)
        } else {
            ToolDetail(joined.take(TOOL_DETAIL_CAP), headTruncated = false)
        }
    }

    /** `_meta.terminal_exit.exit_code` — present once an exec call finishes. */
    private fun exitCodeOf(call: ToolCallInfo): Int? =
        ((call._meta?.get("terminal_exit") as? JsonObject)
            ?.get("exit_code") as? JsonPrimitive)
            ?.intOrNull

    /**
     * ACP `kind` normalized onto our vocabulary. Devin's agent omits `kind`
     * and instead sends `_meta.cognition.ai/inferenceToolName` ("exec",
     * "kill_shell", …) — map the observed shell tools onto "execute" and
     * pass through any name already in the ACP set.
     */
    private fun toolKindOf(call: ToolCallInfo): String? {
        call.kind?.takeIf { it.isNotBlank() }?.let { return it }
        val name = (call._meta?.get("cognition.ai/inferenceToolName")
            as? JsonPrimitive)?.strOrNull()
        return when {
            name == null -> null
            // Devin's shell tools — all emit terminal output (ANSI, exit).
            name == "exec" || name == "get_output" || name == "kill_shell" ->
                "execute"
            name in ACP_TOOL_KINDS -> name
            else -> null
        }
    }

    /**
     * Row label: exec prefers the literal command from `rawInput.command`
     * (Devin's title is a summary like "Ran seq"); else the title. Null when
     * the call carries neither, so update paths keep the old text.
     */
    private fun toolTitleOf(call: ToolCallInfo): String? =
        if (toolKindOf(call) == "execute") {
            (call.rawInput as? JsonObject)?.get("command").strOrNull()
                ?: call.title
        } else {
            call.title
        }

    private fun kotlinx.serialization.json.JsonElement?.strOrNull(): String? =
        (this as? JsonPrimitive)
            ?.let { if (it.isString) it.content else null }

    // ---- local transcript cache (U7) -----------------------------------------

    /**
     * Snapshot for the local transcript cache: transcript tail + turn
     * timings + the journal cursor. A mid-replay snapshot takes the
     * COMMITTED list with the replay's base seq — never the partial staged
     * copy with an already-advanced cursor, which would record coverage for
     * frames still in flight and lose them on the next attach.
     */
    fun cacheSnapshot(host: String): TranscriptCache.CachedTranscript {
        val items = _messages.value.takeLast(TranscriptCache.MAX_ITEMS)
        val kept = items.mapTo(HashSet()) { it.id }
        return TranscriptCache.CachedTranscript(
            sessionId = sessionId,
            host = host,
            savedAt = System.currentTimeMillis(),
            lastSeq = if (staged != null) replayBaseSeq else lastSeq,
            nextItemId = nextItemId,
            title = _ui.value.sessionTitle,
            items = items.map(::cacheItemOf),
            turnTimes = _turnTimes.value
                .filterKeys { it in kept }
                .mapValues { TranscriptCache.CachedTiming(it.value.start, it.value.end) },
        )
    }

    /**
     * Render a cached snapshot: transcript, timings, journal cursor and
     * title — the attach replay then appends only what the cache missed.
     */
    fun restoreFromCache(c: TranscriptCache.CachedTranscript) {
        val items = c.items.mapNotNull(::restoreItem)
        nextItemId = maxOf(c.nextItemId, (items.maxOfOrNull { it.id } ?: -1L) + 1)
        planItemId = items.lastOrNull { it.kind == Kind.Plan }?.id
        _messages.value = items
        _turnTimes.value =
            c.turnTimes.mapValues { TurnTiming(it.value.start, it.value.end) }
        seqCursor.set(c.lastSeq)
        c.title?.takeIf { it.isNotBlank() }?.let { t ->
            _ui.update { it.copy(sessionTitle = t) }
        }
    }

    private fun cacheItemOf(m: ChatItem) = TranscriptCache.CachedItem(
        id = m.id,
        kind = m.kind.name,
        text = m.text.take(TranscriptCache.TEXT_CAP),
        status = m.status,
        toolCallId = m.toolCallId,
        toolKind = m.toolKind,
        // Exec output keeps its tail in the cache too — the newest lines.
        detail = if (m.toolKind == "execute") {
            m.detail?.takeLast(TranscriptCache.DETAIL_CAP)
        } else {
            m.detail?.take(TranscriptCache.DETAIL_CAP)
        },
        detailTruncated = m.detailTruncated ||
            (m.toolKind == "execute" && (m.detail?.length ?: 0) > TranscriptCache.DETAIL_CAP),
        exitCode = m.exitCode,
        diffs = m.diffs.map {
            TranscriptCache.CachedDiff(
                it.path,
                it.oldText?.take(TranscriptCache.DIFF_TEXT_CAP),
                it.newText.take(TranscriptCache.DIFF_TEXT_CAP),
            )
        },
        planEntries = m.planEntries.map {
            TranscriptCache.CachedPlanEntry(it.content, it.status, it.priority)
        },
        failed = m.failed,
        attachmentCount = m.attachmentCount,
        steered = m.steered,
        transport = m.transport,
    )

    private fun restoreItem(c: TranscriptCache.CachedItem): ChatItem? {
        val kind = runCatching { Kind.valueOf(c.kind) }.getOrNull() ?: return null
        // Non-terminal statuses don't survive a restore: the pending/binding
        // state that would resolve them lives in memory only, so a cached
        // "running" row would shimmer forever (A7.6 review).
        val status = when {
            kind == Kind.ShellCommand &&
                (c.status == "pending" || c.status == "running") -> "failed"
            kind == Kind.Compaction && c.status == "in_progress" -> "failed"
            else -> c.status
        }
        return ChatItem(
            id = c.id, kind = kind, text = c.text, status = status,
            toolCallId = c.toolCallId, toolKind = c.toolKind, detail = c.detail,
            detailTruncated = c.detailTruncated, exitCode = c.exitCode,
            diffs = c.diffs.map { ToolDiff(it.path, it.oldText, it.newText) },
            planEntries = c.planEntries.map {
                PlanEntry(it.content, it.status, it.priority)
            },
            failed = c.failed,
            attachmentCount = c.attachmentCount,
            steered = c.steered,
            transport = c.transport,
            isReplay = true,
        )
    }

    private fun upsertPlan(entries: List<PlanEntry>) {
        streamingId = null
        mutateMessages { list ->
            val existing = list.indexOfLast { it.id == planItemId }
            if (existing >= 0) {
                list.toMutableList().apply {
                    set(existing, this[existing].copy(planEntries = entries))
                }
            } else {
                val item = ChatItem(nextItemId++, Kind.Plan, "", planEntries = entries)
                planItemId = item.id
                capMessages(list + item)
            }
        }
    }
}
