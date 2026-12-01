package com.devingo.app.ui

import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.devingo.app.ChatItem
import com.devingo.app.Kind
import com.devingo.app.PendingElicitation
import com.devingo.app.PendingPermission
import com.devingo.app.PendingSecret
import com.devingo.app.QueuedPrompt
import com.devingo.app.RowKind
import com.devingo.app.Subagent
import com.devingo.app.TranscriptModel
import com.devingo.app.Turn
import com.devingo.app.TurnTiming
import com.devingo.app.UiState
import com.devingo.app.WorkEntry
import com.devingo.app.isActiveTool
import com.devingo.app.ui.theme.DevinGoColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowShrink
import me.rerere.hugeicons.stroke.ArrowTurnForward
import me.rerere.hugeicons.stroke.Brain
import me.rerere.hugeicons.stroke.ChevronRight
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.RefreshCw
import me.rerere.hugeicons.stroke.Terminal
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock

internal fun formatTokens(n: Long): String = when {
    n >= 1_000_000 -> "${n / 1_000_000}M"
    n >= 1_000 -> "${n / 1_000}k"
    else -> n.toString()
}

internal fun workDurationLabel(sec: Long, continued: Boolean = false): String {
    val duration = if (sec < 60) "$sec 秒" else "${sec / 60} 分 ${sec % 60} 秒"
    return (if (continued) "继续了 " else "工作了 ") + duration
}

// ---- live thought preview ------------------------------------------------------
// Text shapers ported 1:1 from t3code (MIT):
//   .research/t3code-20261123/packages/client-runtime/src/work-log/presentation.ts
//     (liveThoughtLine)
//   .research/t3code-20261123/apps/mobile/src/lib/threadActivity.ts
//     (compactWorkEntryText, WORK_LOG_LABEL_MAX_LENGTH)
//   .research/t3code-20261123/packages/shared/src/String.ts (truncate)

private val ThoughtHeading =
    Regex("^\\s*\\*\\*([^*\r\n]+)\\*\\*[ \t]*\r?(?:\n|$)")
private val ThoughtLink = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
private val ThoughtMarks =
    Regex("^[ \t]*(?:#{1,6}|[-*+]|\\d+\\.)[ \t]+", RegexOption.MULTILINE)
private val ThoughtEmphasis = Regex("`+|\\*\\*|~~")
private val ThoughtItalic = Regex("(^|[^\\w*])[*_]([^*_\n]+)[*_](?![\\w*])")
private val CompactedWs = Regex("\\s+")
private val ThoughtSentenceEnd =
    Regex("[.?!][\"'”’)]?(?=\\s)|[。！？][\"'”’）」』]?")

private const val THOUGHT_PREVIEW_MAX_LENGTH = 200

/**
 * The line a live thought preview shows: a leading `**bold**` heading
 * wins outright; otherwise markdown is flattened and the text cuts at the
 * first sentence end (half- or full-width punctuation).
 */
private fun liveThoughtLine(markdown: String): String {
    val heading = ThoughtHeading.find(markdown)?.groupValues?.get(1)
    val text = (heading ?: markdown)
        .replace(ThoughtLink, "$1")
        .replace(ThoughtMarks, "")
        .replace(ThoughtEmphasis, "")
        .replace(ThoughtItalic, "$1$2")
        .replace(CompactedWs, " ")
        .trim()
    if (heading != null) return text
    val end = ThoughtSentenceEnd.find(text) ?: return text
    return text.substring(0, end.range.first + end.value.length)
}

/** Whitespace-collapsed, code-point-capped preview (200 chars + "..."). */
private fun compactWorkEntryText(value: String): String =
    truncate(value.replace(CompactedWs, " "), THOUGHT_PREVIEW_MAX_LENGTH)

/** JS `Array.from` counts code points, not UTF-16 units — match that. */
private fun truncate(text: String, maxLength: Int): String {
    val trimmed = text.trim()
    if (trimmed.codePointCount(0, trimmed.length) <= maxLength) return trimmed
    return trimmed.substring(0, trimmed.offsetByCodePoints(0, maxLength)) + "..."
}

/**
 * The Devin transcript: reverseLayout LazyColumn fed bottom-to-top —
 * status line first, then each turn's WorkRow, body items (reversed) and
 * user bubble. Rows never displace each other (placementSpec = null); the
 * only entry motion is the 220ms fade/rise on fresh messages (U5.2).
 */
@Composable
internal fun Transcript(
    model: TranscriptModel,
    /**
     * T3.1: the streaming tail as a STATE — rows read `.value` only when
     * their item can actually be the tail (the model's last item), so a
     * chunk invalidates exactly the one row it grows instead of every row
     * the tail used to be passed to.
     */
    tail: State<ChatItem?>,
    ui: UiState,
    pendingPermission: PendingPermission?,
    pendingElicitation: PendingElicitation?,
    /** A7.6: the secret card's ask — the status line's third wait state. */
    pendingSecret: PendingSecret?,
    timings: Map<Long, TurnTiming>,
    /** T3.8: keyed by [Turn.stableKey] so expansion survives a replay. */
    expandedWork: Map<String, Boolean>,
    queued: List<QueuedPrompt>,
    onToggleWork: (String) -> Unit,
    /** T4.2: live turn header/compact-row tap — fold ⇄ step rows. */
    onToggleLiveSteps: (Long) -> Unit,
    /** T4.2: the "更早 K 步" fold line — lift LIVE_STEP_CAP for this turn. */
    onShowAllLiveSteps: (Long) -> Unit,
    /** T4.3: a live step's detail opened — keep the turn open on settle. */
    onLiveDetailExpanded: (Long) -> Unit,
    /** N6.1: a turn/file opens the native review sheet (turnKey, filePath?). */
    onReviewDiff: (Long, String?) -> Unit,
    onUserLongPress: (ChatItem) -> Unit,
    onResend: (ChatItem) -> Unit,
    /** M9.2: the UsageLimit card's 重试 — fallback model + resend. */
    onRetryUsageLimit: (ChatItem) -> Unit,
    onEditQueued: (Long) -> Unit,
    /** Long-press 引用 on an agent message — pins it as a draft citation. */
    onQuote: (ChatItem) -> Unit,
    /** Plan card's 保存到工作区 — writes the plan as plan.md via the bridge. */
    onSavePlan: (ChatItem) -> Unit,
    /** A7.4: session subagents + the card/sheet callbacks. */
    subagents: List<Subagent> = emptyList(),
    /** Negotiated `_cognition.ai/subagent/…` surface — hides action chips. */
    subagentActionsEnabled: Boolean = true,
    onSubagentOpen: (Subagent) -> Unit = {},
    onSubagentBackground: (Subagent) -> Unit = {},
    onSubagentForeground: (Subagent) -> Unit = {},
    onSubagentCancel: (Subagent) -> Unit = {},
    listState: LazyListState,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
) {
    // The row model arrives prebuilt (SessionStore, off the main thread) —
    // a tail item still streaming text overrides the model's copy below.
    val motion = LocalMotion.current
    val cs = MaterialTheme.colorScheme
    // The 1dp work-log rail — same stroke the nested WorkLogColumn draws.
    val railColor = cs.outlineVariant
    val rows = model.rows
    val itemById = model.itemById
    val turnByKey = model.turnByKey
    val lastItemId = model.lastItemId
    val terminalAgentItemIds = model.terminalAgentItemIds
    // T4.2: the live turn's emitted step entries resolve row keys → entries.
    val workEntryByKey = model.workEntryByKey
    // A7.4: subagents render inside their owning turn's work column; one
    // whose turn was evicted (or never recorded) parks on the latest turn.
    val latestTurnKey = turnByKey.keys.lastOrNull()
    val subagentsByTurn = remember(turnByKey, subagents) {
        if (subagents.isEmpty() || latestTurnKey == null) {
            emptyMap()
        } else {
            subagents.groupBy { s ->
                if (s.turnId in turnByKey) s.turnId else latestTurnKey
            }
        }
    }

    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 18.dp,
            top = 8.dp,
            end = 18.dp,
            // U5.4: keep the status line clear of the floating capsule —
            // t3's FLOATING_WORKING_CONTROL_COVERAGE as a bottom inset.
            bottom = 8.dp + bottomInset,
        ),
    ) {
        items(
            rows,
            key = { row ->
                when (row) {
                    is RowKind.Status -> "status"
                    is RowKind.Work -> "w${row.turnKey}"
                    // T4.2: the live header shares the settled row's key —
                    // a finishing turn morphs in place (T4.3).
                    is RowKind.WorkHeader -> "w${row.turnKey}"
                    is RowKind.WorkStep -> "ws${row.turnKey}:${row.entryKey}"
                    is RowKind.WorkOlder -> "wo${row.turnKey}"
                    is RowKind.Body -> "b${row.itemId}"
                    is RowKind.User -> "u${row.itemId}"
                    is RowKind.Queue -> "qp${row.queuedId}"
                }
            },
            contentType = { row ->
                when (row) {
                    is RowKind.Status -> "status"
                    is RowKind.Work -> "work"
                    is RowKind.WorkHeader -> "work"
                    is RowKind.WorkOlder -> "older"
                    is RowKind.WorkStep -> when (
                        val e = model.workEntryByKey[row.entryKey]
                    ) {
                        is WorkEntry.Step -> when {
                            e.item.kind == Kind.Thought -> "thought"
                            e.item.kind == Kind.Answered -> "thought"
                            e.item.diffs.isNotEmpty() -> "edit"
                            e.item.toolKind == "execute" -> "exec"
                            else -> "tool"
                        }
                        is WorkEntry.ToolGroup -> "group"
                        null -> "step"
                    }
                    is RowKind.Body -> itemById[row.itemId]?.kind?.name ?: "body"
                    is RowKind.User -> "user"
                    is RowKind.Queue -> "queue"
                }
            },
        ) { row ->
            // The LazyColumn stays full width so scrolling works anywhere;
            // item content centers inside a 720dp cap on wide screens.
            // T4.3: live step/fold rows keep placement motion so the list
            // converges smoothly when the turn settles; other rows keep
            // B5's no-displacement rule.
            val liveRowMotion = row is RowKind.WorkStep || row is RowKind.WorkOlder
            Box(
                Modifier
                    .animateItem(
                        // No fade-in at this level — fresh-only entry lives
                        // in FreshEntry below; replays and streaming growth
                        // appear instantly.
                        fadeInSpec = null,
                        placementSpec = if (liveRowMotion) motion.spatial() else null,
                        fadeOutSpec = if (liveRowMotion) {
                            motion.exit()
                        } else {
                            tween(FADE_OUT_MS)
                        },
                    )
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
                    when (row) {
                        is RowKind.Status -> StatusLine(
                            ui, pendingPermission, pendingElicitation, pendingSecret,
                        )
                        is RowKind.User -> {
                            val base = itemById[row.itemId] ?: return@items
                            // T3.1: the tail is always the model's last item —
                            // only that row reads the streaming state, so a
                            // chunk recomposes one row instead of all of them.
                            val m = if (row.itemId == lastItemId) {
                                tail.value?.takeIf { it.id == base.id } ?: base
                            } else {
                                base
                            }
                            FreshEntry(m, rise = true) {
                                UserBubble(
                                    m,
                                    onLongPress = { onUserLongPress(m) },
                                    onResend = { onResend(m) },
                                )
                            }
                        }
                        is RowKind.Body -> {
                            val base = itemById[row.itemId] ?: return@items
                            val m = if (row.itemId == lastItemId) {
                                tail.value?.takeIf { it.id == base.id } ?: base
                            } else {
                                base
                            }
                            val streaming = ui.running && m.id == lastItemId &&
                                m.kind == Kind.Agent
                            if (m.kind == Kind.Agent) {
                                val turn = turnByKey[row.turnKey]
                                // Only the settled turn's last agent text
                                // carries the meta bar (t3code's
                                // showAssistantMeta); streaming stays bare.
                                val showMeta = !streaming &&
                                    m.id in terminalAgentItemIds && turn != null
                                FreshEntry(m, rise = false) {
                                    BodyItem(
                                        m,
                                        streaming = streaming,
                                        onQuote = { onQuote(m) },
                                        onSavePlan = { onSavePlan(m) },
                                        meta = if (showMeta) {
                                            {
                                                AssistantMetaBar(
                                                    turn = turn,
                                                    timing = timings[
                                                        turn.user?.id ?: turn.key,
                                                    ],
                                                    canFork = ui.revertSupported &&
                                                        turn.user != null,
                                                    onFork = {
                                                        turn.user?.let(onUserLongPress)
                                                    },
                                                    onShowDiff = {
                                                        onReviewDiff(turn.key, null)
                                                    },
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                    )
                                }
                            } else {
                                BodyItem(
                                    m,
                                    onQuote = { onQuote(m) },
                                    onSavePlan = { onSavePlan(m) },
                                    onRetryUsageLimit = { onRetryUsageLimit(m) },
                                )
                            }
                        }
                        is RowKind.Queue -> {
                            val q = queued.getOrNull(row.index) ?: return@items
                            QueuedPreviewBubble(
                                q,
                                onClick = { onEditQueued(q.id) },
                            )
                        }
                        is RowKind.WorkHeader -> {
                            val turn = turnByKey[row.turnKey] ?: return@items
                            val timing = timings[turn.user?.id ?: turn.key]
                            // T4.3: the running turn's header — the same
                            // WorkRow in its live-steps mode so a settling
                            // turn morphs into the folded row in place.
                            WorkRow(
                                turn = turn,
                                tail = tail,
                                tailItemId = lastItemId,
                                live = true,
                                liveSteps = true,
                                timing = timing,
                                expanded = false,
                                onToggle = { onToggleLiveSteps(turn.key) },
                                onShowDiff = { onReviewDiff(turn.key, null) },
                                onReviewDiff = { path ->
                                    onReviewDiff(turn.key, path)
                                },
                                subagents = subagentsByTurn[turn.key].orEmpty(),
                                subagentActionsEnabled = subagentActionsEnabled,
                                onSubagentOpen = onSubagentOpen,
                                onSubagentBackground = onSubagentBackground,
                                onSubagentForeground = onSubagentForeground,
                                onSubagentCancel = onSubagentCancel,
                            )
                        }
                        is RowKind.WorkStep -> {
                            val turn = turnByKey[row.turnKey] ?: return@items
                            val base = workEntryByKey[row.entryKey] ?: return@items
                            // T3.1: only the row holding the streaming tail
                            // reads it — the tail is the model's last item.
                            val entry = if (
                                lastItemId != null && base.hasItem(lastItemId)
                            ) {
                                tail.value?.let { base.withItem(it) } ?: base
                            } else {
                                base
                            }
                            // Same rail + indent the expanded WorkLogColumn
                            // draws — each live step is its own Lazy row.
                            WorkStepRow(
                                entry = entry,
                                live = true,
                                newest = row.newest,
                                expandedDetails = rememberSaveable(
                                    row.entryKey,
                                ) { mutableStateMapOf<Long, Boolean>() },
                                onReviewDiff = { path ->
                                    onReviewDiff(turn.key, path)
                                },
                                onDetailExpanded = {
                                    onLiveDetailExpanded(turn.key)
                                },
                                modifier = Modifier
                                    .padding(start = 7.dp)
                                    .drawBehind {
                                        drawRect(
                                            color = railColor,
                                            topLeft = Offset.Zero,
                                            size = Size(1.dp.toPx(), size.height),
                                        )
                                    }
                                    .padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
                            )
                        }
                        is RowKind.WorkOlder -> {
                            Row(
                                Modifier
                                    .padding(start = 7.dp)
                                    .drawBehind {
                                        drawRect(
                                            color = railColor,
                                            topLeft = Offset.Zero,
                                            size = Size(1.dp.toPx(), size.height),
                                        )
                                    }
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        onShowAllLiveSteps(row.turnKey)
                                    }
                                    .padding(start = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    HugeIcons.ChevronRight, null,
                                    modifier = Modifier.size(14.dp),
                                    tint = cs.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "更早 ${row.hidden} 步",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        is RowKind.Work -> {
                            val turn = turnByKey[row.turnKey] ?: return@items
                            val timing = timings[turn.user?.id ?: turn.key]
                            WorkRow(
                                turn = turn,
                                tail = tail,
                                tailItemId = lastItemId,
                                live = row.live,
                                timing = timing,
                                // T3.8: expansion keys off the replay-stable
                                // user-text key, not the regenerated item id.
                                // A folded LIVE row stays compact — its steps
                                // live in the separate rows it unfolds to.
                                expanded = !row.live &&
                                    expandedWork[turn.stableKey] == true,
                                // T4.2: a compact LIVE row only exists when
                                // the user folded it — its tap returns to
                                // the step view instead of toggling the
                                // inline log.
                                onToggle = if (row.live) {
                                    { onToggleLiveSteps(turn.key) }
                                } else {
                                    { onToggleWork(turn.stableKey) }
                                },
                                // N6.1 — the pill opens the review sheet
                                // scoped to this turn.
                                onShowDiff = { onReviewDiff(turn.key, null) },
                                onReviewDiff = { path ->
                                    onReviewDiff(turn.key, path)
                                },
                                subagents = subagentsByTurn[turn.key].orEmpty(),
                                subagentActionsEnabled = subagentActionsEnabled,
                                onSubagentOpen = onSubagentOpen,
                                onSubagentBackground = onSubagentBackground,
                                onSubagentForeground = onSubagentForeground,
                                onSubagentCancel = onSubagentCancel,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ---- status line ---------------------------------------------------------------

/** Always the last transcript item: hexagon + one-line state. */
@Composable
private fun StatusLine(
    ui: UiState,
    pendingPermission: PendingPermission?,
    pendingElicitation: PendingElicitation?,
    pendingSecret: PendingSecret?,
) {
    val cs = MaterialTheme.colorScheme
    val (text, hexColor, pulsing) = when {
        pendingPermission != null -> Triple(
            "Devin 正在等你授权",
            DevinGoColors.statusOrange,
            false,
        )
        pendingElicitation != null -> Triple(
            "Devin 正在等你回答",
            DevinGoColors.statusOrange,
            false,
        )
        pendingSecret != null -> Triple(
            "Devin 正在等你提供密钥",
            DevinGoColors.statusOrange,
            false,
        )
        ui.running -> Triple(
            "Devin 正在工作",
            DevinGoColors.statusOrange,
            true,
        )
        else -> Triple(
            "Devin 正在等待指令",
            DevinGoColors.statusOrange,
            false,
        )
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusHexagon(hexColor, pulsing = pulsing)
        Spacer(Modifier.width(8.dp))
        AnimatedContent(
            targetState = text,
            transitionSpec = {
                (fadeIn(tween(FADE_IN_MS)) togetherWith fadeOut(tween(FADE_OUT_MS)))
            },
            label = "statusText",
        ) { t ->
            Text(
                t,
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---- work row ------------------------------------------------------------------

/**
 * T4.2: does this entry hold the model's last item? Only the row that can
 * own the streaming tail reads the tail state (T3.1).
 */
private fun WorkEntry.hasItem(id: Long): Boolean = when (this) {
    is WorkEntry.Step -> item.id == id
    is WorkEntry.ToolGroup -> items.any { it.id == id }
}

/** The tail-text overlay for live step rows — WorkRow's substitution. */
private fun WorkEntry.withItem(item: ChatItem): WorkEntry = when (this) {
    is WorkEntry.Step ->
        if (this.item.id == item.id) WorkEntry.Step(item) else this
    is WorkEntry.ToolGroup ->
        if (items.none { it.id == item.id }) {
            this
        } else {
            WorkEntry.ToolGroup(
                key, toolKind,
                items.map { if (it.id == item.id) item else it },
            )
        }
}

/**
 * "正在思考…" — sent, running, nothing back yet (t3code ThreadThinkingRow).
 * The live-steps header renders it under the header; the compact row keeps
 * it as the whole row.
 */
@Composable
private fun ThinkingShimmerRow() {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .padding(vertical = 12.dp)
            .steppedShimmer(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            HugeIcons.Brain, null,
            modifier = Modifier.size(14.dp),
            tint = cs.onSurfaceVariant,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "正在思考…",
            style = MaterialTheme.typography.labelLarge,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The live turn's per-second "m:ss" ticker (T3.5) — a genuine leaf: the
 * ticking state is read only inside this non-inline composable, so the 1Hz
 * update recomposes this text alone instead of the whole WorkRow (Row and
 * Column are inline — they share their caller's recompose scope, which is
 * why the timer used to drag the entire row along). Tabular figures keep
 * the width — and everything laid out after it — perfectly still.
 */
@Composable
internal fun LiveElapsedText(
    startedAtMs: Long,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    // Seed from startedAtMs so a freshly composed row never flashes 0:00.
    var elapsed by remember(startedAtMs) {
        mutableIntStateOf(((System.currentTimeMillis() - startedAtMs) / 1000).toInt())
    }
    LaunchedEffect(startedAtMs) {
        while (true) {
            delay(1000)
            elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000).toInt()
        }
    }
    Text(
        "${elapsed / 60}:${(elapsed % 60).toString().padStart(2, '0')}",
        style = style.copy(fontFeatureSettings = "tnum"),
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * The single "> 工作了 N 秒" row closing each turn (or the live "工作中"
 * state). Tap expands the turn's steps + diff cards inline, right under the
 * header inside the same lazy item. The per-second timer ticks inside
 * [LiveElapsedText] alone.
 */
@Composable
private fun WorkRow(
    turn: Turn,
    tail: State<ChatItem?>,
    /** The model's last item id — the only item the streaming tail can be. */
    tailItemId: Long?,
    live: Boolean,
    /**
     * T4.3: the running turn's expanded header — chevron open, "· 第 N 步"
     * counter, and none of the compact row's inline preview/step/fold
     * content (the per-step Lazy rows below carry it).
     */
    liveSteps: Boolean = false,
    timing: TurnTiming?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onShowDiff: () -> Unit,
    onReviewDiff: (String) -> Unit,
    subagents: List<Subagent>,
    subagentActionsEnabled: Boolean,
    onSubagentOpen: (Subagent) -> Unit,
    onSubagentBackground: (Subagent) -> Unit,
    onSubagentForeground: (Subagent) -> Unit,
    onSubagentCancel: (Subagent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val motion = LocalMotion.current
    // T3.1: the streaming tail is always the model's last message — when it
    // is a work item at all, it is this turn's LAST one. Rows that can't
    // contain it never read the state, so a chunk recomposes only the
    // tail-owning row instead of every visible WorkRow. The live-steps
    // header only needs the step COUNT — it must not subscribe to the
    // tail's text either, so it skips the read entirely.
    val tailItem = if (
        !liveSteps && tailItemId != null &&
        turn.work.lastOrNull()?.id == tailItemId
    ) {
        tail.value
    } else {
        null
    }
    // A still-streaming tail item shows its newest text — the model's copy
    // is only refreshed on structural changes.
    val items = remember(turn.work, tailItem) {
        turn.work.map { if (it.id == tailItem?.id) tailItem else it }
    }
    // Same overlay for the grouped render list.
    val entries = remember(turn.workEntries, tailItem) {
        if (tailItem == null) {
            turn.workEntries
        } else {
            turn.workEntries.map { e ->
                when (e) {
                    is WorkEntry.Step ->
                        if (e.item.id == tailItem.id) WorkEntry.Step(tailItem) else e
                    is WorkEntry.ToolGroup ->
                        if (e.items.none { it.id == tailItem.id }) {
                            e
                        } else {
                            WorkEntry.ToolGroup(
                                e.key, e.toolKind,
                                e.items.map { if (it.id == tailItem.id) tailItem else it },
                            )
                        }
                }
            }
        }
    }
    val failed = turn.failed
    val (diffAdd, diffDel) = turn.diffStats
    val startedAt = timing?.start ?: 0L
    // t3code liveToolActivitySummary: the label IS the current activity —
    // the in-progress tool's action verbatim. Between tools the row must
    // never blank (t3 labels latestActivity regardless of status): a
    // streaming reply reads 回复中, anything else 思考中 — a missing line
    // reads as frozen. Note Agent items live in turn.body, not turn.work.
    val lastTool = items.lastOrNull { it.isActiveTool() }
    val toolStep = lastTool?.text?.takeIf { it.isNotBlank() }
    val isExec = toolStep != null && lastTool.toolKind == "execute"
    val currentStep = toolStep
        ?: if (!live) null
        // T4.1: skip transport banners — a mid-turn reconnect must not flip
        // a streaming reply's label back to 思考中.
        else if (turn.body.lastOrNull { !it.transport }?.kind == Kind.Agent) "回复中"
        else "思考中"

    // t3code's exposed thought: the newest non-empty reasoning, flattened
    // to one compacted line — while the turn is live, and afterwards while
    // the row stays collapsed (live || !expanded).
    val latestThought = items.lastOrNull {
        it.kind == Kind.Thought && it.text.isNotBlank()
    }?.text
    val thought = remember(latestThought) {
        latestThought
            ?.let { compactWorkEntryText(liveThoughtLine(it)) }
            ?.takeIf { it.isNotEmpty() }
    }
    // t3code ThreadThinkingRow: sent, running, no chunk/tool back yet —
    // a spawned subagent IS activity, so its card pre-empts the shimmer.
    val awaitingFirst = live && turn.body.isEmpty() && subagents.isEmpty()

    val chevronRot by animateFloatAsState(
        targetValue = if (expanded || liveSteps) 90f else 0f,
        animationSpec = tween(DISCLOSURE_MS),
        label = "workChevron",
    )
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
    ) {
        if (awaitingFirst && !liveSteps) {
            ThinkingShimmerRow()
            return@Column
        }
        if (thought != null && (live || !expanded) && !liveSteps) {
            // t3code ThreadWorkGroupToggle: the thought line toggles too.
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onToggle)
                    .padding(bottom = 2.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    HugeIcons.Brain, null,
                    modifier = Modifier
                        .padding(top = 3.dp)
                        .size(14.dp),
                    tint = cs.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    thought,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // t3code run-fold: the row splits into a toggle area (left) and the
        // TurnDiffStat pill (right) — separate hit targets.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    HugeIcons.ChevronRight, null,
                    modifier = Modifier
                        .size(14.dp)
                        .rotate(chevronRot),
                    tint = cs.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                // T4.3: the label swaps in place — "工作中 …" ↔ "工作了
                // X · N 步" — so a settling turn morphs its header into the
                // folded row without relayout.
                AnimatedContent(
                    targetState = live,
                    transitionSpec = { motion.swap() },
                    label = "workLabel",
                    modifier = Modifier.weight(1f, fill = false),
                ) { isLive ->
                    if (isLive) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.steppedShimmer(),
                        ) {
                            Text(
                                // No turn start (e.g. a remote turn we
                                // never saw the prompt for) → no elapsed;
                                // "0:00" would freeze.
                                if (startedAt > 0L) "工作中 · " else "工作中",
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (startedAt > 0L) {
                                LiveElapsedText(
                                    startedAtMs = startedAt,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            if (liveSteps) {
                                Text(
                                    " · 第 ",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                )
                                RollingNumber(
                                    value = items.size.toLong(),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant,
                                )
                                Text(
                                    " 步",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    } else {
                        Text(
                            // t3code "Worked for Xs · N steps".
                            timing?.durationSec?.let {
                                workDurationLabel(
                                    it,
                                    continued = turn.user?.steered == true,
                                ) + if (items.isNotEmpty()) {
                                    " · ${items.size} 步"
                                } else {
                                    ""
                                }
                            } ?: "查看过程 · ${items.size} 步",
                            style = MaterialTheme.typography.labelLarge,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (failed > 0) {
                    Text(
                        " · $failed 个失败",
                        style = MaterialTheme.typography.labelLarge,
                        color = cs.error,
                        maxLines = 1,
                    )
                }
            }
            if (diffAdd > 0 || diffDel > 0) {
                TurnDiffStatPill(diffAdd = diffAdd, diffDel = diffDel, onClick = onShowDiff)
            }
        }
        // T4.3: a brand-new live turn has no steps yet — the shimmer sits
        // under the header until the first step/body row lands.
        if (liveSteps && awaitingFirst) {
            ThinkingShimmerRow()
        }
        // Settle edge fades the activity line out instead of popping the
        // row's height (same token timing as every other swap here).
        // In live-steps mode the per-step rows carry activity instead.
        AnimatedVisibility(
            visible = !liveSteps && live && currentStep != null,
            enter = fadeIn(tween(FADE_IN_MS)),
            exit = fadeOut(tween(FADE_OUT_MS)),
        ) {
            val step = currentStep ?: return@AnimatedVisibility
            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    fadeIn(tween(FADE_IN_MS)) togetherWith fadeOut(tween(FADE_OUT_MS))
                },
                label = "workStep",
            ) { s ->
                Text(
                    // The activity line IS the live label (t3code's
                    // collapsed tool-group row): same weight as the header,
                    // the sweep makes liveness legible without a tap.
                    s,
                    style = (if (isExec) monoText(MaterialTheme.typography.labelLarge)
                    else MaterialTheme.typography.labelLarge),
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(start = 20.dp)
                        .steppedShimmer(),
                )
            }
        }
        AnimatedVisibility(
            visible = expanded && !liveSteps,
            enter = expandVertically(tween(DISCLOSURE_MS)) +
                fadeIn(tween(FADE_IN_MS)),
            exit = shrinkVertically(tween(DISCLOSURE_MS)) +
                fadeOut(tween(FADE_OUT_MS)),
        ) {
            WorkLogColumn(entries = entries, live = live, onReviewDiff = onReviewDiff)
        }
        // A7.4: the subagent group sits in the work column but outside the
        // fold — its own header already summarizes, and burying live agents
        // behind the turn's fold would hide exactly what it reports.
        if (subagents.isNotEmpty()) {
            ThreadSubagentGroupCard(
                subagents = subagents,
                actionsEnabled = subagentActionsEnabled,
                onOpen = onSubagentOpen,
                onBackground = onSubagentBackground,
                onForeground = onSubagentForeground,
                onCancel = onSubagentCancel,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
            )
        }
    }
}

/**
 * t3code TurnDiffStat (run-fold trailing): "+A −R ›" — its own hit target
 * (min 40dp), separate from the row's expand toggle.
 */
@Composable
private fun TurnDiffStatPill(
    diffAdd: Int,
    diffDel: Int,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (diffAdd > 0) {
            Text(
                "+$diffAdd",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                ),
                color = DevinGoColors.diffAdd,
                maxLines = 1,
            )
        }
        if (diffDel > 0) {
            Text(
                " −$diffDel",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                ),
                color = DevinGoColors.diffRemove,
                maxLines = 1,
            )
        }
        Icon(
            HugeIcons.ChevronRight,
            contentDescription = "查看本轮改动",
            modifier = Modifier.size(12.dp),
            tint = cs.onSurfaceVariant,
        )
    }
}

// ---- fresh-only entry motion -----------------------------------------------------

// ---- motion tokens (t3code's motion.ts values) ---------------------------------
// One language for the whole transcript: disclosure/layout changes run
// DISCLOSURE_MS; content swaps run FADE_IN/OUT; row entrances run
// ENTRY_ANIM_MS but only while the item is younger than
// FRESH_ENTRY_WINDOW_MS (t3code isFreshTimestamp — replays and LazyColumn
// reuse compose at rest, no re-animated old rows).
private const val DISCLOSURE_MS = 180
private const val FADE_IN_MS = 140
private const val FADE_OUT_MS = 120
private const val FRESH_ENTRY_WINDOW_MS = 3_000L
private const val ENTRY_ANIM_MS = 220
private val ENTRY_RISE = 25.dp

/**
 * t3code's isFreshTimestamp + entering animation (ThreadFeed): items under
 * FRESH_ENTRY_WINDOW_MS old — and never replayed history — get a 220ms fade; the user bubble
 * also rises ENTRY_RISE like RN's FadeInDown. Replays, streaming growth
 * and remounts past the window compose already at rest: zero animation.
 */
@Composable
private fun FreshEntry(
    item: ChatItem,
    rise: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val animate = !item.isReplay && !isReducedMotion() &&
        System.currentTimeMillis() - item.createdAtMs < FRESH_ENTRY_WINDOW_MS
    val progress = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(animate) {
        if (animate) {
            progress.animateTo(1f, tween(ENTRY_ANIM_MS))
        } else {
            // The freshness window can lapse mid-fade — never park partially faded.
            progress.snapTo(1f)
        }
    }
    Box(
        modifier.graphicsLayer {
            alpha = progress.value
            if (rise) translationY = (1f - progress.value) * ENTRY_RISE.toPx()
        },
    ) {
        content()
    }
}

// ---- inline body items -----------------------------------------------------------

@Composable
private fun BodyItem(
    m: ChatItem,
    streaming: Boolean = false,
    onQuote: () -> Unit = {},
    onSavePlan: () -> Unit = {},
    onRetryUsageLimit: () -> Unit = {},
    meta: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    when (m.kind) {
        Kind.Agent -> AgentText(m, streaming, onQuote, meta, modifier)
        Kind.Error -> ErrorLine(m.text, modifier)
        Kind.System -> SystemLine(m.text, modifier)
        Kind.Plan -> PlanCard(m, onSavePlan, modifier)
        Kind.Compaction -> CompactionDivider(m, modifier)
        Kind.ShellCommand -> ShellCommandLine(m, modifier)
        Kind.UsageLimit -> UsageLimitCard(m, onRetryUsageLimit, modifier)
        else -> Unit // Thought/Tool/Answered never render inline.
    }
}

/**
 * Agent markdown with the message-level citation gesture: a long-press on
 * the message opens 复制/引用 — the renderer (BetterText MarkdownBlock)
 * exposes no per-block selection callback, so quoting starts from the
 * whole message and the citation sheet trims it.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun AgentText(
    m: ChatItem,
    streaming: Boolean,
    onQuote: () -> Unit = {},
    meta: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var actionMenu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        Box {
            MarkdownBlock(
                content = m.text,
                // MarkdownBlock pads its content 4dp horizontally internally; pull
                // the block back so agent text shares the transcript's left edge.
                modifier = Modifier
                    .fillMaxWidth()
                    .offset(x = (-4).dp)
                    .padding(vertical = 4.dp)
                    .combinedClickable(
                        onClick = {},
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            actionMenu = true
                        },
                    ),
                style = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
                streaming = streaming,
            )
            DevinMenu(
                expanded = actionMenu,
                onDismissRequest = { actionMenu = false },
            ) {
                DevinMenuItem(
                    "引用",
                    onClick = {
                        actionMenu = false
                        onQuote()
                    },
                )
                DevinMenuItem(
                    "复制",
                    onClick = {
                        actionMenu = false
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        scope.launch {
                            clipboard.setClipEntry(
                                ClipEntry(ClipData.newPlainText("message", m.text)),
                            )
                        }
                    },
                )
            }
        }
        // The settled-turn bar fades in when the run ends; a row composed
        // already-settled renders it instantly (no replayed animation).
        AnimatedVisibility(
            visible = meta != null,
            enter = fadeIn(tween(FADE_IN_MS)),
        ) {
            meta?.invoke()
        }
    }
}

/**
 * t3code's settled-turn bottom bar (ThreadFeed showAssistantMeta row):
 * copy the turn's whole reply, fork from its user prompt, the +A/−R diff
 * pill and the HH:mm completion time — bottom-left under the last agent
 * message of the turn.
 */
@Composable
private fun AssistantMetaBar(
    turn: Turn,
    timing: TurnTiming?,
    canFork: Boolean,
    onFork: () -> Unit,
    onShowDiff: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(turn.key) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200) // t3code COPY_FEEDBACK_DURATION_MS
            copied = false
        }
    }
    val reply = remember(turn.body) {
        turn.body.filter { it.kind == Kind.Agent }
            .joinToString("\n\n") { it.text }
            .trim()
    }
    val (diffAdd, diffDel) = turn.diffStats
    val timeLabel = timing?.end?.let { end ->
        remember(end) {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(end))
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MetaAction(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                scope.launch {
                    clipboard.setClipEntry(
                        ClipEntry(ClipData.newPlainText("reply", reply)),
                    )
                }
                copied = true
            },
        ) {
            Icon(
                if (copied) Icons.Filled.Check else HugeIcons.Copy01,
                contentDescription = if (copied) "已复制" else "复制回复",
                modifier = Modifier.size(14.dp),
                tint = if (copied) DevinGoColors.diffAdd else cs.onSurfaceVariant,
            )
        }
        if (canFork) {
            MetaAction(onClick = onFork) {
                Icon(
                    HugeIcons.ArrowTurnForward,
                    contentDescription = "从此处分叉",
                    modifier = Modifier.size(14.dp),
                    tint = cs.onSurfaceVariant,
                )
            }
        }
        if (diffAdd > 0 || diffDel > 0) {
            // N6.1: the pill opens the native review sheet on this turn.
            Row(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onShowDiff)
                    .padding(horizontal = 6.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (diffAdd > 0) {
                    Text(
                        "+$diffAdd",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = DevinGoColors.diffAdd,
                        maxLines = 1,
                    )
                }
                if (diffDel > 0) {
                    Text(
                        " −$diffDel",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = DevinGoColors.diffRemove,
                        maxLines = 1,
                    )
                }
                Icon(
                    HugeIcons.ChevronRight,
                    contentDescription = "查看本轮改动",
                    modifier = Modifier.size(12.dp),
                    tint = cs.onSurfaceVariant,
                )
            }
        }
        timeLabel?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFeatureSettings = "tnum",
                ),
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/** 36dp-square meta-bar touch target (t3code's replyActionSize hitbox). */
@Composable
private fun MetaAction(onClick: () -> Unit, icon: @Composable () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        icon()
    }
}

@Composable
private fun ErrorLine(text: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Filled.Warning, null,
            modifier = Modifier.size(16.dp),
            tint = cs.error,
        )
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.error,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * M9.2's quota/rate-limit recovery card (t3code UsageLimitRecoveryCard
 * port): headline + one-tap 重试 that applies
 * the configured fallback model and resends the tripped prompt. After
 * firing, `status="retried"` freezes the card as a plain notice.
 */
@Composable
private fun UsageLimitCard(
    m: ChatItem,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = cs.errorContainer.copy(alpha = 0.35f),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Filled.Warning, null,
                    modifier = Modifier.size(16.dp),
                    tint = cs.error,
                )
                Text(
                    m.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurface,
                )
            }
            m.detail?.takeIf { it.isNotBlank() && it != m.text }?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp, start = 24.dp),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, start = 24.dp),
            ) {
                if (m.status == "retried") {
                    Text(
                        "已重试",
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant,
                    )
                } else {
                    OutlinePillButton(
                        "重试",
                        onClick = onRetry,
                        leadingIcon = {
                            Icon(
                                HugeIcons.RefreshCw, null,
                                modifier = Modifier.size(16.dp),
                                tint = cs.onSurface,
                            )
                        },
                        modifier = Modifier.widthIn(min = 96.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemLine(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    )
}

/**
 * A7.6's context-compaction divider (t3code ThreadContextDivider port):
 * hairline — icon + label — hairline. While `in_progress` the label rides
 * the stepped shimmer; a failed compaction turns icon+text error red. The
 * store's `detail` carries the "128k → 40k" counts once the wire reports
 * them (or the following usage_update fills them in).
 */
@Composable
private fun CompactionDivider(m: ChatItem, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val active = m.status == "in_progress"
    val failed = m.status == "failed"
    val label = m.detail?.takeIf { it.isNotBlank() }?.let {
        "${m.text} · $it"
    } ?: m.text
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            thickness = Hairline,
            color = cs.outlineVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                if (failed) Icons.Filled.Warning else HugeIcons.ArrowShrink,
                null,
                modifier = Modifier.size(12.dp),
                tint = if (failed) cs.error else cs.onSurfaceVariant,
            )
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = if (failed) cs.error else cs.onSurfaceVariant,
                maxLines = 1,
                modifier = if (active) Modifier.steppedShimmer() else Modifier,
            )
        }
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            thickness = Hairline,
            color = cs.outlineVariant,
        )
    }
}

/**
 * The `!` shell command's transcript echo (A7.6): mono `$ cmd` beside a
 * terminal glyph — shimmering while the wire reports pending/running, red
 * `exit N` on failure, 已终止 when killed. With a captured output tail the
 * row expands into the shared command-output box.
 */
@Composable
private fun ShellCommandLine(m: ChatItem, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val running = m.status == "pending" || m.status == "running"
    val failed = m.status == "failed" || (m.exitCode ?: 0) != 0
    val hasOutput = !m.detail.isNullOrBlank()
    var expanded by remember { mutableStateOf(false) }
    val chevronRot by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        label = "shellChevron",
    )
    Column(modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .then(
                    if (hasOutput) {
                        Modifier.clickable { expanded = !expanded }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .then(if (running) Modifier.steppedShimmer() else Modifier),
            ) {
                Icon(
                    HugeIcons.Terminal, null,
                    modifier = Modifier.size(14.dp),
                    tint = if (failed) cs.error else cs.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    m.text,
                    style = monoText(MaterialTheme.typography.bodyMedium),
                    color = cs.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            when {
                m.status == "killed" -> Text(
                    "已终止",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
                failed && !expanded -> Text(
                    if (m.exitCode != null) "exit ${m.exitCode}" else "失败",
                    style = monoText(MaterialTheme.typography.labelSmall),
                    color = cs.error,
                    maxLines = 1,
                )
            }
            if (hasOutput) {
                Spacer(Modifier.width(6.dp))
                Icon(
                    HugeIcons.ChevronRight, if (expanded) "收起输出" else "查看输出",
                    modifier = Modifier
                        .size(12.dp)
                        .rotate(chevronRot),
                    tint = cs.onSurfaceVariant,
                )
            }
        }
        AnimatedVisibility(
            visible = expanded && hasOutput,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            CommandOutputBox(item = m, detail = m.detail.orEmpty())
        }
    }
}

/** The plan card's markdown export: a task checklist (done entries ticked). */
internal fun planMarkdown(entries: List<com.devingo.app.acp.PlanEntry>): String =
    buildString {
        entries.forEach { e ->
            val status = e.status.orEmpty().lowercase()
            append(
                if (status.contains("complete") || status.contains("done")) {
                    "- [x] "
                } else {
                    "- [ ] "
                },
            )
            appendLine(e.content)
        }
    }

/**
 * Compact plan card: header (count + copy + collapse chevron) and a
 * collapsible entry list ending with 保存到工作区 — the plan lands as
 * plan.md in the session workspace via the bridge's /fs/write (t3code's
 * ProposedPlanCard copy/save pair).
 */
@Composable
private fun PlanCard(
    m: ChatItem,
    onSavePlan: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val entries = m.planEntries
    if (entries.isEmpty()) return
    val done = entries.count {
        it.status?.contains("complete", true) == true ||
            it.status?.contains("done", true) == true
    }
    val allDone = done == entries.size
    var expanded by remember(m.id, allDone) { mutableStateOf(!allDone) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200)
            copied = false
        }
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .animateContentSize(),
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerLowest,
        border = androidx.compose.foundation.BorderStroke(
            Hairline, cs.outlineVariant,
        ),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "计划",
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "$done/${entries.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                MetaAction(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        scope.launch {
                            clipboard.setClipEntry(
                                ClipEntry(
                                    ClipData.newPlainText("plan", planMarkdown(entries)),
                                ),
                            )
                        }
                        copied = true
                    },
                ) {
                    Icon(
                        if (copied) Icons.Filled.Check else HugeIcons.Copy01,
                        contentDescription = if (copied) "已复制" else "复制计划",
                        modifier = Modifier.size(14.dp),
                        tint = if (copied) DevinGoColors.diffAdd else cs.onSurfaceVariant,
                    )
                }
                val rot by androidx.compose.animation.core.animateFloatAsState(
                    if (expanded) 90f else 0f,
                    label = "planChevron",
                )
                Icon(
                    Icons.Filled.KeyboardArrowRight, null,
                    modifier = Modifier
                        .size(18.dp)
                        .rotate(rot),
                    tint = cs.onSurfaceVariant,
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = expanded,
                enter = androidx.compose.animation.expandVertically() +
                    androidx.compose.animation.fadeIn(),
                exit = androidx.compose.animation.shrinkVertically() +
                    androidx.compose.animation.fadeOut(),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                    entries.forEach { e ->
                        val status = e.status.orEmpty().lowercase()
                        val state = when {
                            status.contains("complete") || status.contains("done") -> 2
                            status.contains("progress") -> 1
                            else -> 0
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Box(Modifier.padding(top = 5.dp)) {
                                when (state) {
                                    2 -> Icon(
                                        Icons.Filled.Check, null,
                                        modifier = Modifier.size(12.dp),
                                        tint = cs.secondary,
                                    )
                                    1 -> StatusHexagon(
                                        DevinGoColors.statusOrange,
                                        size = 9.dp,
                                        pulsing = true,
                                    )
                                    else -> Box(
                                        Modifier
                                            .size(9.dp)
                                            .clip(CircleShape)
                                            .background(cs.outlineVariant),
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                e.content,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (state == 2) cs.onSurfaceVariant
                                else cs.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    // Writes the checklist markdown as plan.md; the result
                    // lands in the transcript as a System/Error line.
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onSavePlan)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                HugeIcons.FloppyDisk, null,
                                modifier = Modifier.size(14.dp),
                                tint = DevinGoColors.link,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "保存到工作区 plan.md",
                                style = MaterialTheme.typography.labelMedium,
                                color = DevinGoColors.link,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ---- user bubble -----------------------------------------------------------------

/**
 * U5.4: a parked prompt's placeholder in the transcript — a translucent,
 * dashed-border echo of the user bubble it becomes when it drains (t3code
 * appends queued messages as pending feed entries the same way). Tap pulls
 * it into the composer for editing.
 */
@Composable
private fun QueuedPreviewBubble(q: QueuedPrompt, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val label = when {
        q.attachments.isEmpty() -> q.text
        q.text.isEmpty() -> "[${q.attachments.size} 张图片]"
        else -> "${q.text} [${q.attachments.size} 张图片]"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(Modifier.fillMaxWidth(0.82f), contentAlignment = Alignment.CenterEnd) {
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onClick),
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        color = cs.onSurface.copy(alpha = 0.75f),
                    ),
                    modifier = Modifier
                        .drawBehind {
                            val r = CornerRadius(20.dp.toPx())
                            drawRoundRect(
                                color = cs.surfaceContainer.copy(alpha = 0.6f),
                                cornerRadius = r,
                            )
                            drawRoundRect(
                                color = cs.outline,
                                cornerRadius = r,
                                style = Stroke(
                                    width = 1.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(
                                        floatArrayOf(
                                            6.dp.toPx(),
                                            4.dp.toPx(),
                                        ),
                                    ),
                                ),
                            )
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    Modifier
                        .align(Alignment.End)
                        .padding(top = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        HugeIcons.PencilEdit01, null,
                        modifier = Modifier.size(11.dp),
                        tint = cs.onSurfaceVariant,
                    )
                    Text(
                        "排队中 · 点击编辑",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Right-aligned user message; long text collapses behind 展开. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun UserBubble(
    m: ChatItem,
    onLongPress: () -> Unit,
    onResend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var expanded by remember(m.id) { mutableStateOf(false) }
    var truncated by remember(m.id) { mutableStateOf(false) }
    // The item holds raw text; the "[N 张图片]" suffix is render-only and
    // reads attachmentCount — the bytes themselves are cleared post-send.
    val label = when {
        m.attachmentCount == 0 -> m.text
        m.text.isEmpty() -> "[${m.attachmentCount} 张图片]"
        else -> "${m.text} [${m.attachmentCount} 张图片]"
    }
    Row(
        modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        // 82%-wide slot, content hugs the bubble and right-aligns inside it.
        Box(Modifier.fillMaxWidth(0.82f), contentAlignment = Alignment.CenterEnd) {
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.combinedClickable(
                    onClick = {},
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPress()
                    },
                ),
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = if (m.failed) cs.errorContainer else cs.surfaceContainer,
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        maxLines = if (expanded) Int.MAX_VALUE else 12,
                        overflow = if (expanded) {
                            TextOverflow.Clip
                        } else {
                            TextOverflow.Ellipsis
                        },
                        onTextLayout = { truncated = it.hasVisualOverflow },
                    )
                }
                if (truncated && !expanded) {
                    Text(
                        "展开",
                        style = MaterialTheme.typography.labelMedium,
                        color = DevinGoColors.link,
                        modifier = Modifier
                            .align(Alignment.End)
                            .clickable { expanded = true }
                            .padding(top = 4.dp, end = 4.dp),
                    )
                }
                if (m.steered && !m.failed) {
                    // U5.4: mid-turn prompts wear the ↪ 已转向 corner badge.
                    Row(
                        Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            HugeIcons.ArrowTurnForward, null,
                            modifier = Modifier.size(12.dp),
                            tint = cs.onSurfaceVariant,
                        )
                        Text(
                            "已转向",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
                if (m.failed) {
                    Row(
                        Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Filled.Warning, null,
                            modifier = Modifier.size(12.dp),
                            tint = cs.error,
                        )
                        Text(
                            "未发送",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.error,
                        )
                        Text(
                            "重发",
                            style = MaterialTheme.typography.labelSmall,
                            color = DevinGoColors.link,
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .clickable { onResend() },
                        )
                    }
                }
            }
        }
    }
}
