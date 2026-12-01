package com.devingo.app

import androidx.compose.runtime.Immutable

/**
 * The transcript's row model — turns, rows and lookups — built inside
 * [SessionStore] on a background dispatcher so the UI never re-derives it
 * on the main thread. [SessionStore.transcript] emits a new model only on
 * structural changes (items added, tool status flips, …); the still-growing
 * tail item's text rides [SessionStore.streamingTail] instead.
 */

/** One conversation turn: optional user bubble + ordered non-user body. */
@Immutable
data class Turn(
    val key: Long,
    val user: ChatItem?,
    val body: List<ChatItem>,
    /** Thought/Tool items collapsed under the WorkRow — never render inline. */
    val work: List<ChatItem>,
    /** [work] as displayed: consecutive same-kind read-only tools grouped. */
    val workEntries: List<WorkEntry>,
    /** Failed tool calls — the WorkRow's "· N 个失败" badge. */
    val failed: Int,
    /**
     * Turn-level +A/−R, merged per file (first old → latest new) and summed —
     * the same net numbers the review sheet shows. Computed in [buildTurns]
     * on the Default dispatcher, never in composition (T3.2).
     */
    val diffStats: Pair<Int, Int>,
    /** Distinct file paths this turn's tool diffs touched. */
    val filesChanged: Int,
    /**
     * Replay-stable expansion key (T3.8): item ids regenerate on a
     * `session/load` replay, so expansion state keys off the user text's
     * hash plus its occurrence ordinal instead — `"u<hash>#<n>"`. Turns
     * without a user item fall back to the (unstable) item id; they are
     * system-banner turns that almost never carry expandable work.
     */
    val stableKey: String,
)

/** A tool call still in flight — created `pending` or reported `in_progress`
 *  (T4.1: tools can jump pending → completed, so both read as active). */
internal fun ChatItem.isActiveTool(): Boolean =
    kind == Kind.Tool && (status == "pending" || status == "in_progress")

/**
 * One row of the expanded work log. [Step] is a single thought/tool call;
 * [ToolGroup] is ≥2 consecutive same-kind read-only tool calls collapsed
 * into one summary row (t3code's ThreadWorkGroupToggle — U5.3). Built in
 * [buildTurns] on the Default dispatcher, never in composition.
 */
@Immutable
sealed interface WorkEntry {
    @Immutable
    data class Step(val item: ChatItem) : WorkEntry

    @Immutable
    data class ToolGroup(
        /** Stable across rebuilds — anchored on the first member's id. */
        val key: String,
        val toolKind: String,
        val items: List<ChatItem>,
    ) : WorkEntry
}

/** ACP kinds that auto-group — read-only probes only (read/search/fetch). */
private val GROUPABLE_TOOL_KINDS = setOf("read", "search", "fetch")

/**
 * Collapse runs of ≥2 same-[GROUPABLE_TOOL_KINDS] tool calls into a
 * [WorkEntry.ToolGroup]; everything else stays a [WorkEntry.Step]. Pure O(n).
 */
internal fun groupWorkEntries(work: List<ChatItem>): List<WorkEntry> {
    val out = ArrayList<WorkEntry>(work.size)
    var i = 0
    while (i < work.size) {
        val item = work[i]
        val kind = item.toolKind
        if (item.kind == Kind.Tool && kind != null && kind in GROUPABLE_TOOL_KINDS) {
            var end = i + 1
            while (end < work.size && work[end].kind == Kind.Tool &&
                work[end].toolKind == kind
            ) {
                end++
            }
            if (end - i >= 2) {
                out += WorkEntry.ToolGroup(
                    key = "g${item.id}",
                    toolKind = kind,
                    items = work.subList(i, end).toList(),
                )
                i = end
                continue
            }
        }
        out += WorkEntry.Step(item)
        i++
    }
    return out
}

/** Return [messages] with every tool diff carrying its cache-backed line stats. */
private fun enrichDiffStats(messages: List<ChatItem>): List<ChatItem> =
    messages.map { item ->
        if (item.diffs.isEmpty()) {
            item
        } else {
            item.copy(diffs = item.diffs.map { diff ->
                val s = DiffStatsCache.stats(diff.oldText, diff.newText)
                if (diff.added == s.added && diff.removed == s.removed &&
                    diff.oldLines == s.oldLines && diff.newLines == s.newLines
                ) {
                    diff
                } else {
                    diff.copy(
                        added = s.added,
                        removed = s.removed,
                        oldLines = s.oldLines,
                        newLines = s.newLines,
                    )
                }
            })
        }
    }

/** Pure O(n) turn split at every Kind.User boundary. */
internal fun buildTurns(messages: List<ChatItem>): List<Turn> {
    val enrichedMessages = enrichDiffStats(messages)
    val turns = mutableListOf<Turn>()
    var user: ChatItem? = null
    var body = mutableListOf<ChatItem>()
    // T3.8: occurrence ordinals for the replay-stable expansion key — same
    // user text sent twice keys apart, and a replay reproduces the same
    // ordinals because history order is preserved.
    val userTextOccurrences = HashMap<String, Int>()
    fun flush() {
        if (user != null || body.isNotEmpty()) {
            val work = body.filter {
                it.kind == Kind.Thought || it.kind == Kind.Tool ||
                    it.kind == Kind.Answered
            }
            val key = user?.id ?: body.firstOrNull()?.id ?: 0L
            val stableKey = user?.let { u ->
                val ordinal = userTextOccurrences.getOrDefault(u.text, 0)
                userTextOccurrences[u.text] = ordinal + 1
                "u${u.text.hashCode()}#$ordinal"
            } ?: "k$key"
            val diffs = work.flatMap { it.diffs }
            // Warm the raw per-diff entries here on the Default dispatcher —
            // DiffCard reads them later on the main thread as cache hits.
            diffs.forEach { DiffStatsCache.stats(it.oldText, it.newText) }
            val (stats, files) = mergedDiffStats(diffs)
            turns += Turn(
                key,
                user,
                body.toList(),
                work,
                groupWorkEntries(work),
                failedCount(work),
                stats,
                files,
                stableKey,
            )
        }
        body = mutableListOf()
    }
    for (m in enrichedMessages) {
        if (m.kind == Kind.User) {
            flush()
            user = m
        } else {
            body += m
        }
    }
    flush()
    return turns
}

private fun failedCount(items: List<ChatItem>): Int =
    items.count { it.kind == Kind.Tool && it.status == "failed" }

/** Flat reversed lazy-row model: index 0 is the visual bottom. */
sealed interface RowKind {
    data object Status : RowKind
    data class Work(val turnKey: Long, val live: Boolean) : RowKind
    data class Body(val itemId: Long, val turnKey: Long) : RowKind
    data class User(val itemId: Long) : RowKind

    /**
     * A not-yet-sent queued prompt's dashed preview bubble (U5.4).
     * [index] resolves the prompt in the live `queued` list; [queuedId]
     * is the stable LazyColumn key.
     */
    data class Queue(val index: Int, val queuedId: Long) : RowKind

    /**
     * T4.2: the running turn's header row — the live turn renders as one
     * header plus per-step rows instead of a single folded [Work]. Shares
     * the settled [Work] row's LazyColumn key ("w$turnKey") so a finishing
     * turn morphs in place instead of swapping items.
     */
    data class WorkHeader(val turnKey: Long) : RowKind

    /**
     * T4.2: one step of the running turn — a [WorkEntry.Step] (single
     * thought/tool/answer) or [WorkEntry.ToolGroup]; [entryKey] resolves
     * it in [TranscriptModel.workEntryByKey]. [newest] marks the
     * chronologically last step only — the one-line thought preview and
     * the liveness shimmer hang off it.
     */
    data class WorkStep(val turnKey: Long, val entryKey: String, val newest: Boolean) : RowKind

    /**
     * T4.2: the fold line over a running turn — steps older than the
     * newest [LIVE_STEP_CAP] collapse into this single "更早 K 步" row.
     */
    data class WorkOlder(val turnKey: Long, val hidden: Int) : RowKind
}

/**
 * T4.2: a running turn shows at most this many step rows — older steps
 * fold into one [RowKind.WorkOlder] until the user asks for all of them.
 */
internal const val LIVE_STEP_CAP = 40

/**
 * Everything the transcript renders, precomputed off the main thread.
 * [rows] feeds the LazyColumn directly; [itemById]/[turnByKey] resolve it.
 */
@Immutable
data class TranscriptModel(
    val rows: List<RowKind> = emptyList(),
    val itemById: Map<Long, ChatItem> = emptyMap(),
    val turnByKey: Map<Long, Turn> = emptyMap(),
    val lastItemId: Long? = null,
    /** Newest user item — the scroll-to-bottom trigger. */
    val lastUserId: Long? = null,
    /** LiveStatus detail while running (tool title / "思考中"); null = generic. */
    val runningDetail: String? = null,
    /**
     * Each settled turn's last agent-text item — the only rows that show
     * the bottom meta bar (copy/fork/diff/timestamp). The live turn is
     * excluded so streaming stays bare markdown (U5.2).
     */
    val terminalAgentItemIds: Set<Long> = emptySet(),
    /**
     * T4.2: the running turn's emitted step entries, keyed by the
     * [RowKind.WorkStep.entryKey] — "s<item.id>" for a Step, the group's
     * own key for a ToolGroup. Folded (older-than-cap) entries are absent:
     * they materialize once showAllLiveSteps re-emits them.
     */
    val workEntryByKey: Map<String, WorkEntry> = emptyMap(),
    /** Aggregated tool diffs — the review sheet's session/turn scopes. */
    val diffs: SessionDiffs = SessionDiffs.EMPTY,
) {
    companion object {
        val EMPTY = TranscriptModel()
    }
}

/**
 * Rebuild the row model for [messages]. [running] decides whether the last
 * turn gets its live WorkRow — it must be a build input, not a UI-time
 * overlay, or a run ending wouldn't refresh the rows.
 */
internal fun buildTranscriptModel(
    messages: List<ChatItem>,
    running: Boolean,
    queued: List<QueuedPrompt> = emptyList(),
    /**
     * A7.4: turn keys owning ≥1 subagent. A pure-delegation turn has no
     * work rows — without this its card would vanish once the turn settles
     * (subagents are diverted out of `messages`).
     */
    subagentTurnIds: Set<Long> = emptySet(),
    /**
     * T4.2: live turns the user folded back to the compact single row —
     * they render as [RowKind.Work](live = true) instead of expanding.
     */
    collapsedLiveTurns: Set<Long> = emptySet(),
    /** T4.2: live turns whose "更早 K 步" fold was lifted (no cap). */
    showAllLiveSteps: Set<Long> = emptySet(),
): TranscriptModel {
    val modelMessages = enrichDiffStats(messages)
    val turns = buildTurns(modelMessages)
    // Orphan subagents park on the latest turn, same as Transcript's
    // subagentsByTurn fallback.
    val turnKeys = turns.mapTo(HashSet()) { it.key }
    val latestKey = turns.lastOrNull()?.key
    val subagentKeys = subagentTurnIds.mapNotNullTo(HashSet()) {
        if (it in turnKeys) it else latestKey
    }
    // T4.2: the running turn's emitted step entries — the LazyColumn rows
    // carry only keys and resolve against this map.
    val workEntryByKey = LinkedHashMap<String, WorkEntry>()
    val rows = buildList {
        if (messages.isNotEmpty() || queued.isNotEmpty()) add(RowKind.Status)
        // U5.4: parked prompts preview directly above the status line —
        // exactly where the bubbles land as they drain, earliest first.
        queued.forEachIndexed { i, p -> add(RowKind.Queue(i, p.id)) }
        turns.asReversed().forEachIndexed { revIdx, turn ->
            val isLast = revIdx == 0
            // Transport banners sit at the turn's very edge — index 0 is
            // the visual bottom, so they emit before the work fold.
            turn.body.asReversed().forEach { item ->
                if (item.transport) add(RowKind.Body(item.id, turn.key))
            }
            if (isLast && running && turn.key !in collapsedLiveTurns) {
                // T4.2: the live turn expands — WorkHeader plus per-step
                // WorkStep/Body rows in wire order, newest first.
                emitLiveTurnRows(
                    turn,
                    showAll = turn.key in showAllLiveSteps,
                    entrySink = workEntryByKey,
                ) { add(it) }
            } else {
                if (turn.work.isNotEmpty() || turn.key in subagentKeys ||
                    (isLast && running)
                ) {
                    add(RowKind.Work(turn.key, isLast && running))
                }
                turn.body.asReversed().forEach { item ->
                    // Thoughts, tools and answered questions collapse into
                    // the turn's WorkRow — they never render inline.
                    if (!item.transport && !isWorkItem(item)) {
                        add(RowKind.Body(item.id, turn.key))
                    }
                }
            }
            turn.user?.let { add(RowKind.User(it.id)) }
        }
    }
    // t3code's terminalAssistantMessageIds: the last agent message of each
    // settled turn carries the meta bar; the live turn's rows stay bare.
    val terminalAgentIds = turns.mapIndexedNotNullTo(HashSet()) { i, turn ->
        if (running && i == turns.lastIndex) {
            null
        } else {
            turn.body.lastOrNull { it.kind == Kind.Agent }?.id
        }
    }
    return TranscriptModel(
        rows = rows,
        itemById = modelMessages.associateBy { it.id },
        turnByKey = turns.associateBy { it.key },
        workEntryByKey = workEntryByKey,
        lastItemId = modelMessages.lastOrNull()?.id,
        lastUserId = modelMessages.lastOrNull { it.kind == Kind.User }?.id,
        runningDetail = run {
            // T4.1: only the LAST turn speaks — an in_progress tool orphaned
            // in an earlier (interrupted) turn must not pin the label, and a
            // thought from an hour ago is not the current activity either.
            // Newest activity in time order: an active (pending/in_progress)
            // tool wins outright; otherwise the latest non-transport item
            // reads as 思考中 (thought) or 回复中 (agent text). Transport
            // banners (connect/restore) aren't activity — scanning them
            // would blank the label exactly across a mid-turn reconnect.
            val lastBody = turns.lastOrNull()?.body.orEmpty()
            val action = lastBody
                .lastOrNull { it.isActiveTool() }
                ?.text?.takeIf { it.isNotBlank() }
                ?: when (lastBody.lastOrNull { !it.transport }?.kind) {
                    Kind.Thought -> "思考中"
                    Kind.Agent -> "回复中"
                    else -> null
                }
            // The live turn's step count — same N the WorkRow fold shows;
            // it accumulates, so the capsule/notification read as progress,
            // not a static spinner.
            val steps = turns.lastOrNull()?.work?.size ?: 0
            when {
                action == null -> null
                steps > 0 -> "$action · $steps 步"
                else -> action
            }
        },
        terminalAgentItemIds = terminalAgentIds,
        diffs = buildSessionDiffs(turns),
    )
}

/** Kinds that fold into a turn's work log (never render as inline body). */
private fun isWorkItem(item: ChatItem): Boolean =
    item.kind == Kind.Thought || item.kind == Kind.Tool ||
        item.kind == Kind.Answered

/** A chronological piece of the live turn: a grouped work run, or one body item. */
private sealed interface LivePart {
    data class Steps(val entries: List<WorkEntry>) : LivePart
    data class BodyRow(val item: ChatItem) : LivePart
}

/**
 * T4.2: emit the running turn's rows — [RowKind.WorkHeader] followed by
 * per-step [RowKind.WorkStep]s interleaved with [RowKind.Body] items in
 * wire order (the mockup's "正文按时间顺序穿插在步骤之间"). Rows are a
 * reversed list (index 0 = visual bottom), so this walks newest→oldest:
 * the [RowKind.WorkHeader] is added LAST, landing at the section top.
 *
 * Maximal runs of work items group per run via [groupWorkEntries] — a
 * group can't smear across an agent-text boundary. Steps beyond the
 * newest [LIVE_STEP_CAP] fold into one [RowKind.WorkOlder] emitted at the
 * fold line, unless [showAll]. Every emitted entry is parked in
 * [entrySink] so row keys stay scalar.
 */
private fun emitLiveTurnRows(
    turn: Turn,
    showAll: Boolean,
    entrySink: MutableMap<String, WorkEntry>,
    add: (RowKind) -> Unit,
) {
    // Forward pass — split the body into chronological parts. Transport
    // banners already emitted at the turn's bottom edge by the caller.
    val parts = ArrayList<LivePart>()
    val body = turn.body
    var i = 0
    while (i < body.size) {
        val item = body[i]
        when {
            item.transport -> i++
            !isWorkItem(item) -> {
                parts += LivePart.BodyRow(item)
                i++
            }
            else -> {
                var end = i + 1
                while (end < body.size && isWorkItem(body[end]) &&
                    !body[end].transport
                ) {
                    end++
                }
                parts += LivePart.Steps(groupWorkEntries(body.subList(i, end)))
                i = end
            }
        }
    }
    var total = 0
    parts.forEach { if (it is LivePart.Steps) total += it.entries.size }
    val cap = if (showAll) Int.MAX_VALUE else LIVE_STEP_CAP
    val hidden = if (total > cap) total - cap else 0

    var emitted = 0
    var olderAdded = false
    var newest = true
    parts.asReversed().forEach { part ->
        when (part) {
            is LivePart.BodyRow -> add(RowKind.Body(part.item.id, turn.key))
            is LivePart.Steps -> part.entries.asReversed().forEach { entry ->
                if (emitted >= cap) {
                    // First folded entry — the fold line sits right above
                    // the newest visible step; later folds add nothing.
                    if (!olderAdded) {
                        add(RowKind.WorkOlder(turn.key, hidden))
                        olderAdded = true
                    }
                } else {
                    val key = when (entry) {
                        is WorkEntry.Step -> "s${entry.item.id}"
                        is WorkEntry.ToolGroup -> entry.key
                    }
                    entrySink[key] = entry
                    add(RowKind.WorkStep(turn.key, key, newest))
                    newest = false
                    emitted++
                }
            }
        }
    }
    add(RowKind.WorkHeader(turn.key))
}

// ---- diff stats (shared by WorkRow badges and DiffCard) --------------------

/**
 * One (oldText, newText) pair's precomputed line stats: the multiset +/−
 * the diff pills show plus both sides' line counts (DiffCard's tooLarge
 * check reads them instead of scanning on the main thread).
 */
@Immutable
data class ToolDiffStats(
    val added: Int,
    val removed: Int,
    val oldLines: Int,
    val newLines: Int,
)

/**
 * Global line-stats cache keyed by content hash (never the texts themselves —
 * keys must not pin megabytes of file content for the process's lifetime).
 * Populated on the Default dispatcher inside [buildTurns]/[buildSessionDiffs];
 * the UI only ever reads warm entries. A hash collision costs a wrong +/−
 * badge and nothing else — accepted per the v0.2.4 spec.
 */
internal object DiffStatsCache {
    private const val MAX_ENTRIES = 512

    private data class CacheKey(
        val oldHash: Int,
        val newHash: Int,
        val oldLen: Int,
        val newLen: Int,
    ) {
        constructor(oldText: String?, newText: String) : this(
            oldText?.hashCode() ?: 0,
            newText.hashCode(),
            oldText?.length ?: -1,
            newText.length,
        )
    }

    private val cache = object : LinkedHashMap<CacheKey, ToolDiffStats>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<CacheKey, ToolDiffStats>?,
        ): Boolean = size > MAX_ENTRIES
    }
    private val lock = Any()

    /** Test hook: how many real line scans happened (cache misses). */
    internal val computationCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun stats(oldText: String?, newText: String): ToolDiffStats {
        val key = CacheKey(oldText, newText)
        synchronized(lock) {
            cache[key]?.let { return it }
        }
        val computed = computeLineStats(oldText, newText)
        computationCount.incrementAndGet()
        synchronized(lock) {
            // A concurrent loser overwrite is harmless — same input, same value.
            cache[key] = computed
        }
        return computed
    }

    /** Multiset line difference + line counts of one old/new pair — the
     *  exact counting rule the pre-cache implementation ran per frame. */
    private fun computeLineStats(oldText: String?, newText: String): ToolDiffStats {
        val oldLines = oldText?.lineSequence()?.toList().orEmpty()
        val newLines = newText.lineSequence().toList()
        var added = 0
        var removed = 0
        val oldLeft = oldLines.groupingBy { it }.eachCount().toMutableMap()
        newLines.forEach { line ->
            val c = oldLeft[line] ?: 0
            if (c > 0) oldLeft[line] = c - 1 else added++
        }
        val newLeft = newLines.groupingBy { it }.eachCount().toMutableMap()
        oldLines.forEach { line ->
            val c = newLeft[line] ?: 0
            if (c > 0) newLeft[line] = c - 1 else removed++
        }
        return ToolDiffStats(added, removed, oldLines.size, newLines.size)
    }
}

/** Merge diffs by path: first reported oldText, latest newText per path,
 *  in first-appearance order. */
private fun mergeByPath(diffs: List<ToolDiff>): LinkedHashMap<String, Pair<String?, String>> {
    val merged = LinkedHashMap<String, Pair<String?, String>>()
    diffs.forEach { d ->
        val prev = merged[d.path]
        // `prev?.first ?: d.oldText` would be wrong here: a file CREATED in
        // this merge scope carries first=null, and the elvis would adopt the
        // next edit's oldText — turning net creation into a phantom edit.
        merged[d.path] = (if (prev != null) prev.first else d.oldText) to d.newText
    }
    return merged
}

/**
 * Net per-file +A/−R summed over [diffs], plus the distinct file count —
 * cache-backed, so a rebuild only rescans content that actually changed.
 */
private fun mergedDiffStats(diffs: List<ToolDiff>): Pair<Pair<Int, Int>, Int> {
    if (diffs.isEmpty()) return (0 to 0) to 0
    val merged = mergeByPath(diffs)
    var added = 0
    var removed = 0
    for ((_, texts) in merged) {
        val s = DiffStatsCache.stats(texts.first, texts.second)
        added += s.added
        removed += s.removed
    }
    return (added to removed) to merged.size
}

/**
 * Merge tool diffs by path — first reported [ToolDiff.oldText], latest
 * [ToolDiff.newText], multiset +/− counts. Path order = first appearance.
 */
private fun mergeDiffsByPath(diffs: List<ToolDiff>): List<SessionFileDiff> {
    return mergeByPath(diffs).map { (path, texts) ->
        val s = DiffStatsCache.stats(texts.first, texts.second)
        SessionFileDiff(
            path = path,
            oldText = texts.first,
            newText = texts.second,
            additions = s.added,
            deletions = s.removed,
        )
    }
}

/**
 * SessionDiffs for [turns]: session-wide merge ("本会话工具变更") plus a
 * per-turn merge ("本轮变更") for every turn that produced diffs. Runs in
 * [buildTranscriptModel] — off the main thread, only on structural change.
 */
internal fun buildSessionDiffs(turns: List<Turn>): SessionDiffs {
    val byTurn = LinkedHashMap<Long, List<SessionFileDiff>>()
    turns.forEach { turn ->
        val diffs = turn.work.flatMap { it.diffs }
        if (diffs.isNotEmpty()) byTurn[turn.key] = mergeDiffsByPath(diffs)
    }
    if (byTurn.isEmpty()) return SessionDiffs.EMPTY
    val files = mergeDiffsByPath(turns.flatMap { it.work }.flatMap { it.diffs })
    return SessionDiffs(
        files = files,
        byTurn = byTurn,
        turnOrder = byTurn.keys.toList(),
        additions = files.sumOf { it.additions },
        deletions = files.sumOf { it.deletions },
    )
}
