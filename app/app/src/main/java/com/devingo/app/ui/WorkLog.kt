package com.devingo.app.ui

import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.devingo.app.ChatItem
import com.devingo.app.Kind
import com.devingo.app.ToolDiff
import com.devingo.app.WorkEntry
import com.devingo.app.isActiveTool
import com.devingo.app.ui.theme.DevinGoColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ChevronRight
import me.rerere.hugeicons.stroke.Comment01
import me.rerere.hugeicons.stroke.Expand
import me.rerere.hugeicons.stroke.File01

// ---- expanded work log ---------------------------------------------------------

// t3code ThreadWorkGroupList port (MIT):
//   .research/t3code-20261123/apps/mobile/src/features/threads/thread-work-log.tsx
//     (WORK_GROUP_MAX_HEIGHT, EdgeFade, maintainScrollAtEnd)
//   .research/t3code-20261123/apps/mobile/src/features/threads/thread-command-output.tsx
//     (FOLLOW_SLACK)
private val WORK_LOG_MAX_H = 320.dp
private val WORK_LOG_RELAXED_H = 460.dp
private val WORK_LOG_FADE_H = 20.dp
private val FOLLOW_SLACK = 8.dp

/**
 * The inline expansion under a turn's WorkRow: a 1dp rail at the left with
 * thought/tool steps indented 16dp from it, capped at [WORK_LOG_MAX_H]
 * ([WORK_LOG_RELAXED_H] once a row's detail or a DiffCard is expanded
 * inside) and scrolled internally. Top/bottom edge fades track the scroll
 * position like t3code's EdgeFade; while the user is parked at the bottom,
 * appending steps keep the tail pinned (maintainScrollAtEnd).
 */
@Composable
internal fun WorkLogColumn(
    entries: List<WorkEntry>,
    live: Boolean,
    modifier: Modifier = Modifier,
    /** N6.1: DiffCard's 全屏审查 affordance — opens the review sheet. */
    onReviewDiff: (String) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    // Row-detail expansion is lifted here so the container can relax its
    // cap while a detail card or diff is open inside.
    val expandedDetails = remember { mutableStateMapOf<Long, Boolean>() }
    val hasDiffs = remember(entries) {
        entries.any { it is WorkEntry.Step && it.item.diffs.isNotEmpty() }
    }
    val relaxed = hasDiffs || expandedDetails.values.any { it }
    val motion = LocalMotion.current
    val maxH by animateDpAsState(
        targetValue = if (relaxed) WORK_LOG_RELAXED_H else WORK_LOG_MAX_H,
        animationSpec = motion.fast(),
        label = "workLogMaxH",
    )

    val scroll = rememberScrollState()
    val fadePx = with(LocalDensity.current) { WORK_LOG_FADE_H.toPx() }
    val slackPx = with(LocalDensity.current) { FOLLOW_SLACK.toPx() }
    // t3code EdgeFade: each fade's alpha is the scrolled distance past its
    // edge over the fade height — off while content doesn't continue past it.
    val topFade by remember {
        derivedStateOf {
            val max = scroll.maxValue
            if (max <= 0 || max == Int.MAX_VALUE) {
                0f
            } else {
                (scroll.value / fadePx).coerceIn(0f, 1f)
            }
        }
    }
    val bottomFade by remember {
        derivedStateOf {
            val max = scroll.maxValue
            if (max <= 0 || max == Int.MAX_VALUE) {
                0f
            } else {
                ((max - scroll.value) / fadePx).coerceIn(0f, 1f)
            }
        }
    }
    // Follow the tail: re-evaluated live while the user scrolls (>FOLLOW_SLACK
    // off the bottom pauses follow, parking back at the bottom resumes it);
    // content growth without a scroll in flight leaves the flag alone.
    // T4.3: initial = live — t3code's RUNNING work group opens pinned to the
    // tail so new steps are visible (thread-work-log.tsx ~442, 725); a
    // settled log still opens at the top in reading order.
    var stickToEnd by remember { mutableStateOf(live) }
    LaunchedEffect(scroll) {
        snapshotFlow {
            Triple(scroll.value, scroll.maxValue, scroll.isScrollInProgress)
        }.collect { (v, max, inProgress) ->
            if (inProgress && max != Int.MAX_VALUE) {
                stickToEnd = max - v <= slackPx
            }
        }
    }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.maxValue }.collect { max ->
            // Never queue a snap behind a user gesture — a scrollTo suspended
            // on the mutator mutex would land after their fling and yank the
            // view back to the end.
            if (max != Int.MAX_VALUE && max > 0 && stickToEnd &&
                !scroll.isScrollInProgress
            ) {
                scroll.scrollTo(max)
            }
        }
    }
    LaunchedEffect(stickToEnd) {
        if (stickToEnd && scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE) {
            scroll.scrollTo(scroll.maxValue)
        }
    }

    Box(
        modifier
            .fillMaxWidth()
            .padding(start = 7.dp)
            .drawBehind {
                drawRect(
                    color = cs.outlineVariant,
                    topLeft = Offset.Zero,
                    size = Size(1.dp.toPx(), size.height),
                )
            }
            .heightIn(max = maxH),
    ) {
        Column(
            Modifier
                .verticalScroll(scroll)
                .padding(start = 16.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            entries.forEach { entry ->
                WorkStepRow(
                    entry = entry,
                    live = live,
                    newest = false,
                    expandedDetails = expandedDetails,
                    onReviewDiff = onReviewDiff,
                )
            }
            if (entries.isEmpty()) {
                Text(
                    if (live) "Devin 正在思考…" else "没有过程记录",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        if (topFade > 0f) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(WORK_LOG_FADE_H)
                    .align(Alignment.TopCenter)
                    .graphicsLayer { alpha = topFade }
                    .background(
                        Brush.verticalGradient(
                            listOf(cs.surface, Color.Transparent),
                        ),
                    ),
            )
        }
        if (bottomFade > 0f) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(WORK_LOG_FADE_H)
                    .align(Alignment.BottomCenter)
                    .graphicsLayer { alpha = bottomFade }
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, cs.surface),
                        ),
                    ),
            )
        }
    }
}

/**
 * One work-log step, live or settled (T4.3): the running turn's per-step
 * Lazy rows and a settled turn's [WorkLogColumn] share this renderer so
 * both look identical. [expandedDetails] keys per-item expansion — a live
 * row gets a rememberSaveable map of its own (survives scroll-off),
 * [WorkLogColumn] passes its column-level map (drives the relaxed height
 * cap). [onDetailExpanded] fires once when a detail opens so the caller
 * can keep the turn open once it settles.
 */
@Composable
internal fun WorkStepRow(
    entry: WorkEntry,
    live: Boolean,
    /** True on the chronologically last step only — the live thought
     *  preview and the liveness shimmer hang off it. */
    newest: Boolean,
    modifier: Modifier = Modifier,
    expandedDetails: SnapshotStateMap<Long, Boolean> =
        rememberSaveable { mutableStateMapOf<Long, Boolean>() },
    onReviewDiff: (String) -> Unit = {},
    onDetailExpanded: () -> Unit = {},
) {
    fun toggle(id: Long) {
        val next = expandedDetails[id] != true
        expandedDetails[id] = next
        if (next) onDetailExpanded()
    }
    Box(modifier) {
        when (entry) {
            is WorkEntry.Step -> when (entry.item.kind) {
                Kind.Thought -> ThoughtLogRow(
                    item = entry.item,
                    expanded = expandedDetails[entry.item.id] == true,
                    onToggleExpand = { toggle(entry.item.id) },
                    // T4.3: live thoughts fold to one line — only the
                    // newest shows the single-line preview + shimmer.
                    showPreview = !live || newest,
                    active = live && newest,
                )
                Kind.Tool -> ToolLogRow(
                    item = entry.item,
                    expanded = expandedDetails[entry.item.id] == true,
                    onToggleExpand = { toggle(entry.item.id) },
                    onReviewDiff = onReviewDiff,
                    onDetailExpanded = onDetailExpanded,
                )
                // A7.2: elicitation answers the user submitted — t3code's
                // QuestionAnswerHistory row in the work log.
                Kind.Answered -> AnsweredLogRow(
                    item = entry.item,
                    expanded = expandedDetails[entry.item.id] == true,
                    onToggleExpand = { toggle(entry.item.id) },
                )
                else -> Unit
            }
            is WorkEntry.ToolGroup -> ToolGroupRow(
                group = entry,
                expandedDetails = expandedDetails,
                onReviewDiff = onReviewDiff,
                onDetailExpanded = onDetailExpanded,
            )
        }
    }
}

/** Collapsed "思考" row; expands to a scrollable thought body. */
@Composable
private fun ThoughtLogRow(
    item: ChatItem,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    /** A single-line preview under the title — live turns only preview
     *  the newest thought. */
    showPreview: Boolean = true,
    /** Newest live thought — the title sweeps the stepped shimmer. */
    active: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val motion = LocalMotion.current
    val rot by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = motion.fast(),
        label = "thoughtChevron",
    )
    val preview = remember(item.text) {
        item.text.replace(Regex("\\s+"), " ").trim()
    }
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clickable(onClick = onToggleExpand),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "思考",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .then(if (active) Modifier.steppedShimmer() else Modifier),
            )
            Icon(
                HugeIcons.ChevronRight, null,
                modifier = Modifier
                    .size(14.dp)
                    .rotate(rot),
                tint = cs.onSurfaceVariant,
            )
        }
        // Preview collapses while the body expands — both on motion tokens,
        // no animateContentSize wrapper (M2: no nested size animations).
        AnimatedVisibility(
            visible = showPreview && preview.isNotEmpty() && !expanded,
            enter = motion.expandIn(),
            exit = motion.collapseOut(),
        ) {
            Text(
                preview,
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .then(if (active) Modifier.steppedShimmer() else Modifier),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = motion.expandIn(),
            exit = motion.collapseOut(),
        ) {
            // t3code ThreadReasoningGroup: the body scrolls inside a capped
            // box; the bottom edge fade tracks remaining scroll distance
            // (opacity = remaining / fadeHeight).
            val scroll = rememberScrollState()
            val fadePx = with(LocalDensity.current) { 24.dp.toPx() }
            val fadeAlpha by remember {
                derivedStateOf {
                    val max = scroll.maxValue
                    if (max <= 0 || max == Int.MAX_VALUE) {
                        0f
                    } else {
                        ((max - scroll.value) / fadePx).coerceIn(0f, 1f)
                    }
                }
            }
            Box {
                Text(
                    item.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .verticalScroll(scroll)
                        .padding(bottom = 6.dp),
                )
                if (fadeAlpha > 0f) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(24.dp)
                            .align(Alignment.BottomCenter)
                            .graphicsLayer { alpha = fadeAlpha }
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, cs.surface),
                                ),
                            ),
                    )
                }
            }
        }
    }
}

/**
 * A7.2's "已回答" row (t3code QuestionAnswerHistory): the collapsed line is
 * the summary — "已回答 · question → answer" or "已回答 N 个问题"; the
 * expanded body lists every question's answer, one per line.
 */
@Composable
private fun AnsweredLogRow(
    item: ChatItem,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val motion = LocalMotion.current
    val detail = item.detail?.takeIf { it.isNotBlank() }
    val rot by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = motion.fast(),
        label = "answeredChevron",
    )
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clickable(enabled = detail != null, onClick = onToggleExpand),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                HugeIcons.Comment01, null,
                modifier = Modifier.size(14.dp),
                tint = cs.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                item.text,
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (detail != null) {
                Icon(
                    HugeIcons.ChevronRight, null,
                    modifier = Modifier
                        .size(14.dp)
                        .rotate(rot),
                    tint = cs.onSurfaceVariant,
                )
            }
        }
        if (detail != null) {
            AnimatedVisibility(
                visible = expanded,
                enter = motion.expandIn(),
                exit = motion.collapseOut(),
            ) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                )
            }
        }
    }
}

/** Row-flash duration on copy — t3code COPY_FEEDBACK_DURATION_MS. */
private const val COPY_FEEDBACK_MS = 1_200L

/**
 * Tool step: one-line title (mono for execute), trailing spinner/error, tap
 * expands the detail (exec calls get the ANSI [CommandOutputBox]), long-press
 * copies command + output (green "已复制" flash). Every reported diff renders
 * as a [DiffCard] underneath.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolLogRow(
    item: ChatItem,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onReviewDiff: (String) -> Unit,
    /** Fires when the user opens any detail inside this row (T4.3 —
     *  the settle handler keeps such turns expanded). */
    onDetailExpanded: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val motion = LocalMotion.current
    // T4.1: pending counts as active too — a tool can jump pending →
    // completed without ever reporting in_progress.
    val running = item.isActiveTool()
    val detail = item.detail?.takeIf { it.isNotBlank() }
    val hasDetail = detail != null
    val clipboard = LocalClipboard.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPY_FEEDBACK_MS)
            copied = false
        }
    }
    val copyText = remember(item.text, detail) {
        listOfNotNull(
            item.text.ifBlank { null },
            detail?.let { stripAnsi(foldCarriageReturn(it)) },
        ).joinToString("\n")
    }
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(6.dp))
                .combinedClickable(
                    onClick = { if (hasDetail) onToggleExpand() },
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        scope.launch {
                            clipboard.setClipEntry(
                                ClipEntry(ClipData.newPlainText("tool", copyText)),
                            )
                        }
                        copied = true
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                item.text.ifBlank { toolKindLabel(item.toolKind) },
                style = if (item.toolKind == "execute") {
                    monoText(MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp))
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // T4.3: an active step's title sweeps the shimmer beside
                // the trailing spinner.
                modifier = Modifier
                    .weight(1f)
                    .then(if (running) Modifier.steppedShimmer() else Modifier),
            )
            if (copied) {
                Text(
                    "已复制",
                    style = MaterialTheme.typography.labelSmall,
                    color = DevinGoColors.diffAdd,
                    maxLines = 1,
                )
            } else when {
                running -> CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = cs.onSurfaceVariant,
                )
                item.status == "failed" -> Icon(
                    Icons.Filled.Close, "失败",
                    modifier = Modifier.size(14.dp),
                    tint = cs.error,
                )
                hasDetail -> {
                    // Right-pointing base + 0→90° + fast() — the unified
                    // disclosure chevron (D/M23).
                    val rot by animateFloatAsState(
                        targetValue = if (expanded) 90f else 0f,
                        animationSpec = motion.fast(),
                        label = "toolChevron",
                    )
                    Icon(
                        HugeIcons.ChevronRight, null,
                        modifier = Modifier
                            .size(14.dp)
                            .rotate(rot),
                        tint = cs.onSurfaceVariant,
                    )
                }
            }
        }
        if (hasDetail) {
            AnimatedVisibility(
                visible = expanded,
                enter = motion.expandIn(),
                exit = motion.collapseOut(),
            ) {
                if (item.toolKind == "execute") {
                    CommandOutputBox(item = item, detail = detail)
                } else {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = cs.surfaceContainerLowest,
                        border = androidx.compose.foundation.BorderStroke(
                            Hairline, cs.outlineVariant,
                        ),
                    ) {
                        Text(
                            detail.lineSequence().take(40).joinToString("\n"),
                            style = monoText(
                                MaterialTheme.typography.labelSmall.copy(fontSize = 12.5.sp),
                            ),
                            color = cs.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
        if (item.diffs.isNotEmpty()) {
            Column(
                Modifier.padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item.diffs.forEach { diff ->
                    DiffCard(
                        diff = diff,
                        memoKey = item.id,
                        onReview = { onReviewDiff(diff.path) },
                        onBodyExpand = onDetailExpanded,
                    )
                }
            }
        }
    }
}

// ---- command output (execute rows) -------------------------------------------

private val COMMAND_OUT_MAX_H = 240.dp
private const val COMMAND_OUT_MAX_CHARS = 4_000
private const val COMMAND_OUT_MAX_LINES = 200

/**
 * t3code ThreadCommandOutput port: a capped, internally scrolling mono box.
 * The window keeps the trailing [COMMAND_OUT_MAX_CHARS] chars /
 * [COMMAND_OUT_MAX_LINES] lines with an "Earlier output not shown" marker
 * when the head was dropped; ANSI SGR colors/bold render via
 * [ansiToAnnotatedString]. While the call runs the box follows appended
 * output — scrolling >[FOLLOW_SLACK] off the bottom pauses, parking back
 * resumes. A non-zero exit prints a red `exit N` line.
 */
@Composable
internal fun CommandOutputBox(
    item: ChatItem,
    detail: String,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val (window, headDropped) = remember(detail) {
        val folded = foldCarriageReturn(detail)
        var tail = folded.takeLast(COMMAND_OUT_MAX_CHARS)
        // The char cap can slice an ANSI sequence at the window start —
        // drop the leading fragment (an escape tail can't be styled).
        if (tail.length < folded.length) {
            tail = LEADING_ESC_FRAGMENT.replace(tail, "")
        }
        val lines = tail.split('\n')
        val kept = if (lines.size > COMMAND_OUT_MAX_LINES) {
            lines.takeLast(COMMAND_OUT_MAX_LINES)
        } else {
            lines
        }
        (kept.joinToString("\n")) to
            (tail.length < folded.length || kept.size < lines.size)
    }
    val styled = remember(window) { ansiToAnnotatedString(window) }
    val scroll = rememberScrollState()
    val slackPx = with(LocalDensity.current) { FOLLOW_SLACK.toPx() }
    var follow by remember { mutableStateOf(true) }
    // t3code's onScroll: follow holds while the offset is within FOLLOW_SLACK
    // of the end. Evaluated only on scroll positions the user is driving;
    // pure content growth (maxValue change, no scroll) leaves it untouched.
    LaunchedEffect(scroll) {
        snapshotFlow {
            Triple(scroll.value, scroll.maxValue, scroll.isScrollInProgress)
        }.collect { (v, max, inProgress) ->
            if (inProgress && max != Int.MAX_VALUE) {
                follow = max - v <= slackPx
            }
        }
    }
    // t3code's onContentSizeChange → scrollToEnd while following — but never
    // queue a snap behind a user gesture (see WorkLogColumn).
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.maxValue }.collect { max ->
            if (max != Int.MAX_VALUE && max > 0 && follow &&
                !scroll.isScrollInProgress
            ) {
                scroll.scrollTo(max)
            }
        }
    }
    LaunchedEffect(follow) {
        if (follow && scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE) {
            scroll.scrollTo(scroll.maxValue)
        }
    }
    Column(modifier) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            shape = RoundedCornerShape(10.dp),
            color = cs.surfaceContainerLowest,
            border = androidx.compose.foundation.BorderStroke(
                Hairline, cs.outlineVariant,
            ),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = COMMAND_OUT_MAX_H)
                    .verticalScroll(scroll)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                if (headDropped || item.detailTruncated) {
                    Text(
                        "Earlier output not shown",
                        style = monoText(
                            MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        ),
                        color = cs.outline,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                Text(
                    styled,
                    style = monoText(
                        MaterialTheme.typography.labelSmall.copy(fontSize = 12.5.sp),
                    ),
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        val exitCode = item.exitCode
        if (exitCode != null && exitCode != 0) {
            Text(
                "exit $exitCode",
                style = monoText(
                    MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                ),
                color = cs.error,
                modifier = Modifier.padding(top = 6.dp, start = 4.dp),
            )
        }
    }
}

// ---- same-kind tool group -----------------------------------------------------

/** Summary line for a collapsed group ("读取了 6 个文件" — t3code port). */
private fun toolGroupSummary(group: WorkEntry.ToolGroup): String =
    when (group.toolKind) {
        "read" -> "读取了 ${group.items.size} 个文件"
        "search" -> "搜索了 ${group.items.size} 处代码"
        "fetch" -> "抓取了 ${group.items.size} 个网页"
        else -> "调用了 ${group.items.size} 次工具"
    }

/**
 * Collapsed-by-default row for ≥2 consecutive same-kind read-only tool
 * calls (t3code ThreadWorkGroupToggle): category icon + one-line summary +
 * chevron. While the group's tail call is still running the summary gets
 * the stepped shimmer; tapping expands to the member rows.
 */
@Composable
private fun ToolGroupRow(
    group: WorkEntry.ToolGroup,
    expandedDetails: SnapshotStateMap<Long, Boolean>,
    onReviewDiff: (String) -> Unit,
    onDetailExpanded: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val motion = LocalMotion.current
    // T4.3: saveable — a live group's fold survives scroll-off.
    var expanded by rememberSaveable(group.key) { mutableStateOf(false) }
    val running = group.items.last().isActiveTool()
    val rot by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = motion.fast(),
        label = "groupChevron",
    )
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable {
                    expanded = !expanded
                    if (expanded) onDetailExpanded()
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .then(if (running) Modifier.steppedShimmer() else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    toolKindIcon(group.toolKind), null,
                    modifier = Modifier.size(14.dp),
                    tint = cs.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    toolGroupSummary(group),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                HugeIcons.ChevronRight, null,
                modifier = Modifier
                    .size(14.dp)
                    .rotate(rot),
                tint = cs.onSurfaceVariant,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = motion.expandIn(),
            exit = motion.collapseOut(),
        ) {
            Column(
                Modifier.padding(start = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                group.items.forEach { member ->
                    ToolLogRow(
                        item = member,
                        expanded = expandedDetails[member.id] == true,
                        onToggleExpand = {
                            val next = expandedDetails[member.id] != true
                            expandedDetails[member.id] = next
                            if (next) onDetailExpanded()
                        },
                        onReviewDiff = onReviewDiff,
                    )
                }
            }
        }
    }
}

// ---- diff card --------------------------------------------------------------------

internal enum class DiffKind { CONTEXT, ADD, DEL }

internal data class DiffRow(
    val kind: DiffKind,
    val text: String,
    val oldNo: Int = 0,
    val newNo: Int = 0,
)

private sealed interface DiffDisplay {
    data class Line(val row: DiffRow) : DiffDisplay
    data object Separator : DiffDisplay
}

private const val DIFF_MAX_BODY_LINES = 4000
private const val DIFF_LCS_LIMIT = 1500
private const val DIFF_COLLAPSED_LINES = 6
private const val DIFF_EXPANDED_LINES = 400
private const val DIFF_CONTEXT = 2

/**
 * One file diff: header (icon, basename, +A/−R stats) over a mono line body.
 * The LCS runs off the main thread and is memoized per (item id, diff
 * content) — same-length edits still recompute (T3.4); bodies over 4000
 * total lines hide.
 */
@Composable
internal fun DiffCard(
    diff: ToolDiff,
    memoKey: Long,
    modifier: Modifier = Modifier,
    /** N6.1: 全屏审查 affordance — opens the review sheet on this file. */
    onReview: () -> Unit = {},
    /** Fires when the user unfolds the card body (T4.3 settle-keep). */
    onBodyExpand: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    // C4/T3.2: stats were filled while the transcript model was built off
    // the main thread — the card reads fields, never scans lines here.
    val tooLarge = diff.oldLines + diff.newLines > DIFF_MAX_BODY_LINES
    val added = diff.added
    val removed = diff.removed
    val basename = diff.path.replace('\\', '/').substringAfterLast('/')
        .ifBlank { diff.path }

    val motion = LocalMotion.current
    // T4.3: the header folds the whole card — state keyed by the owning
    // item id (memoKey) + file path so a live step row keeps it across
    // scroll-off.
    var collapsed by rememberSaveable(memoKey, diff.path) { mutableStateOf(false) }
    val collapseRot by animateFloatAsState(
        targetValue = if (collapsed) 0f else 90f,
        animationSpec = motion.fast(),
        label = "diffCollapse",
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerLowest,
        border = androidx.compose.foundation.BorderStroke(Hairline, cs.outlineVariant),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        collapsed = !collapsed
                        if (!collapsed) onBodyExpand()
                    }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    HugeIcons.File01, null,
                    modifier = Modifier.size(16.dp),
                    tint = cs.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    basename,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.Medium,
                    ),
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = diff.path },
                )
                if (added > 0) {
                    Text(
                        "+$added",
                        style = MaterialTheme.typography.labelMedium,
                        color = DevinGoColors.diffAdd,
                        maxLines = 1,
                    )
                }
                if (removed > 0) {
                    Text(
                        " −$removed",
                        style = MaterialTheme.typography.labelMedium,
                        color = DevinGoColors.diffRemove,
                        maxLines = 1,
                    )
                }
                Icon(
                    HugeIcons.Expand, "全屏审查",
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onReview)
                        .padding(7.dp),
                    tint = cs.onSurfaceVariant,
                )
                Icon(
                    HugeIcons.ChevronRight,
                    contentDescription = if (collapsed) "展开差异" else "收起差异",
                    modifier = Modifier
                        .size(14.dp)
                        .rotate(collapseRot),
                    tint = cs.onSurfaceVariant,
                )
            }
            AnimatedVisibility(
                visible = !collapsed,
                enter = motion.expandIn(),
                exit = motion.collapseOut(),
            ) {
                if (tooLarge) {
                    Text(
                        "文件较大，未显示差异",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                } else {
                    DiffBody(diff, memoKey, onBodyExpand)
                }
            }
        }
    }
}

/** Collapsible hunked body: first 6 rows + fade, or up to 400 + remainder. */
@Composable
private fun DiffBody(
    diff: ToolDiff,
    memoKey: Long,
    onBodyExpand: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val rows by produceState<List<DiffRow>?>(
        initialValue = null,
        memoKey,
        // T3.4: key on the diff value itself — data-class equality covers
        // path + both texts, so a same-length content change recomputes
        // instead of showing the stale rows the length keys used to pin.
        diff,
    ) {
        value = withContext(Dispatchers.Default) {
            computeDiffRows(diff.oldText, diff.newText)
        }
    }
    val all = rows
    if (all == null) {
        // Line-count placeholder while the LCS runs off the main thread.
        Text(
            "差异计算中 · ${diff.newLines} 行",
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
        return
    }
    val display = remember(all) { hunkRows(all) }
    // T4.3: saveable — a live step row keeps the unfolded body across
    // scroll-off (its Lazy key owns the state slot).
    var expanded by rememberSaveable(memoKey, diff.path) { mutableStateOf(false) }
    val shown = if (expanded) {
        display.take(DIFF_EXPANDED_LINES)
    } else {
        display.take(DIFF_COLLAPSED_LINES)
    }
    val hidden = display.size - shown.size

    Column(Modifier.fillMaxWidth()) {
        Box {
            DiffLines(shown)
            if (!expanded && display.isNotEmpty()) {
                // Bottom fade hinting more content below.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(28.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, cs.surfaceContainerLowest),
                            ),
                        ),
                )
            }
        }
        if (!expanded) {
            Text(
                "展开 · ${display.size} 行",
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        expanded = true
                        onBodyExpand()
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        } else if (hidden > 0) {
            Text(
                "… 还有 $hidden 行",
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * Mono line body with a fixed-width right-aligned number column.
 * T4.4: rows size themselves (wrap width under the horizontal scroll,
 * fixed line height) — no IntrinsicSize pre-measure pass per row.
 */
@Composable
private fun DiffLines(display: List<DiffDisplay>) {
    val cs = MaterialTheme.colorScheme
    val rows = display.filterIsInstance<DiffDisplay.Line>().map { it.row }
    if (rows.isEmpty()) return
    val maxNo = rows.maxOf { maxOf(it.oldNo, it.newNo) }
    val numWidth = with(LocalDensity.current) {
        (maxNo.toString().length * 6.8f).sp.toDp()
    } + 10.dp
    val codeStyle = monoText(
        MaterialTheme.typography.bodySmall.copy(
            fontSize = 12.sp,
            lineHeight = 18.sp,
        ),
    )
    val numStyle = monoText(
        MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
    )
    val lineH = with(LocalDensity.current) { codeStyle.lineHeight.toDp() }
    Box(Modifier.horizontalScroll(rememberScrollState())) {
        Column {
            display.forEach { item ->
                when (item) {
                    is DiffDisplay.Separator -> Row(
                        Modifier.height(lineH),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spacer(Modifier.width(2.dp + numWidth))
                        Text(
                            "⋯",
                            style = numStyle,
                            color = cs.outline,
                            maxLines = 1,
                        )
                    }
                    is DiffDisplay.Line -> DiffCodeLine(
                        row = item.row,
                        cs = cs,
                        codeStyle = codeStyle,
                        numStyle = numStyle,
                        numWidth = numWidth,
                        lineH = lineH,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiffCodeLine(
    row: DiffRow,
    cs: androidx.compose.material3.ColorScheme,
    codeStyle: androidx.compose.ui.text.TextStyle,
    numStyle: androidx.compose.ui.text.TextStyle,
    numWidth: androidx.compose.ui.unit.Dp,
    lineH: androidx.compose.ui.unit.Dp,
) {
    val (bg, bar) = when (row.kind) {
        DiffKind.ADD -> DevinGoColors.diffAdd.copy(alpha = 0.12f) to DevinGoColors.diffAdd
        DiffKind.DEL -> DevinGoColors.diffRemove.copy(alpha = 0.10f) to DevinGoColors.diffRemove
        DiffKind.CONTEXT -> Color.Transparent to Color.Transparent
    }
    // The 2dp kind bar paints behind the number column — drawn at layout
    // time so no fillMaxHeight/intrinsic pass is needed.
    Row(
        Modifier
            .heightIn(min = lineH)
            .drawBehind {
                drawRect(
                    color = bar,
                    topLeft = Offset.Zero,
                    size = Size(2.dp.toPx(), size.height),
                )
            }
            .padding(start = 2.dp),
    ) {
        Text(
            when (row.kind) {
                DiffKind.DEL -> row.oldNo.takeIf { it > 0 }?.toString().orEmpty()
                else -> row.newNo.takeIf { it > 0 }?.toString().orEmpty()
            },
            style = numStyle,
            color = cs.outline,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier
                .width(numWidth)
                .padding(end = 8.dp),
        )
        Text(
            row.text,
            style = codeStyle,
            color = cs.onSurface,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .background(bg)
                .padding(horizontal = 8.dp),
        )
    }
}

// ---- diff engine -------------------------------------------------------------------

/** Aligned old→new line diff with ±2 context hunks and ⋯ separators.
 *  Internal for the T3.4 unit test — not a public surface. */
internal fun computeDiffRows(oldText: String?, newText: String): List<DiffRow> {
    val a = oldText?.lineSequence()?.toList().orEmpty()
    val b = newText.lineSequence().toList()
    var start = 0
    while (start < a.size && start < b.size && a[start] == b[start]) start++
    var aEnd = a.size
    var bEnd = b.size
    while (aEnd > start && bEnd > start && a[aEnd - 1] == b[bEnd - 1]) {
        aEnd--
        bEnd--
    }
    val rows = mutableListOf<DiffRow>()
    for (i in 0 until start) {
        rows += DiffRow(DiffKind.CONTEXT, a[i], oldNo = i + 1, newNo = i + 1)
    }
    val midA = a.subList(start, aEnd)
    val midB = b.subList(start, bEnd)
    var oldNo = start + 1
    var newNo = start + 1
    for (op in lcsOps(midA, midB)) {
        when (op.kind) {
            DiffKind.CONTEXT -> {
                rows += DiffRow(op.kind, op.text, oldNo, newNo)
                oldNo++; newNo++
            }
            DiffKind.DEL -> {
                rows += DiffRow(op.kind, op.text, oldNo = oldNo)
                oldNo++
            }
            DiffKind.ADD -> {
                rows += DiffRow(op.kind, op.text, newNo = newNo)
                newNo++
            }
        }
    }
    // Suffix context: new index shifts by the size delta.
    val shift = b.size - a.size
    for (i in aEnd until a.size) {
        rows += DiffRow(DiffKind.CONTEXT, a[i], oldNo = i + 1, newNo = i + 1 + shift)
    }
    return rows
}

private data class DiffOp(val kind: DiffKind, val text: String)

/** LCS backtrack for middles ≤ DIFF_LCS_LIMIT lines; else del+add block. */
private fun lcsOps(a: List<String>, b: List<String>): List<DiffOp> {
    if (a.isEmpty()) return b.map { DiffOp(DiffKind.ADD, it) }
    if (b.isEmpty()) return a.map { DiffOp(DiffKind.DEL, it) }
    if (a.size + b.size > DIFF_LCS_LIMIT) {
        return a.map { DiffOp(DiffKind.DEL, it) } +
            b.map { DiffOp(DiffKind.ADD, it) }
    }
    val n = a.size
    val m = b.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (a[i] == b[j]) {
                dp[i + 1][j + 1] + 1
            } else {
                maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
    }
    val out = mutableListOf<DiffOp>()
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            a[i] == b[j] -> {
                out += DiffOp(DiffKind.CONTEXT, a[i]); i++; j++
            }
            dp[i + 1][j] >= dp[i][j + 1] -> {
                out += DiffOp(DiffKind.DEL, a[i]); i++
            }
            else -> {
                out += DiffOp(DiffKind.ADD, b[j]); j++
            }
        }
    }
    while (i < n) { out += DiffOp(DiffKind.DEL, a[i]); i++ }
    while (j < m) { out += DiffOp(DiffKind.ADD, b[j]); j++ }
    return out
}

/** Keep ±2 context around every change; join hunks with a ⋯ separator. */
private fun hunkRows(rows: List<DiffRow>): List<DiffDisplay> {
    if (rows.isEmpty()) return emptyList()
    val keep = BooleanArray(rows.size)
    rows.forEachIndexed { i, r ->
        if (r.kind != DiffKind.CONTEXT) {
            val lo = (i - DIFF_CONTEXT).coerceAtLeast(0)
            val hi = (i + DIFF_CONTEXT).coerceAtMost(rows.size - 1)
            for (j in lo..hi) keep[j] = true
        }
    }
    val out = mutableListOf<DiffDisplay>()
    var pendingSep = false
    rows.forEachIndexed { i, r ->
        if (!keep[i]) {
            if (out.isNotEmpty()) pendingSep = true
            return@forEachIndexed
        }
        if (pendingSep) {
            out += DiffDisplay.Separator
            pendingSep = false
        }
        out += DiffDisplay.Line(r)
    }
    return out
}
