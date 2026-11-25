package com.devingo.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.devingo.app.ui.theme.DevinGoColors
import kotlin.math.ceil
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ChevronDown
import me.rerere.hugeicons.stroke.Queue01
import me.rerere.hugeicons.stroke.UserGroup

// t3code FloatingWorkingControl, ported 1:1 (MIT) — layout and priority
// logic; the motion language is the app's own MotionScheme (M10):
//   .research/t3code-20261123/apps/mobile/src/features/threads/
//     floating-working-control.tsx  (L29-43 constants, L62-388 layout)
//     floating-working-status.ts    (connection label/onReconnect priority)
private val CONTROL_HEIGHT = 40.dp // spec: 40dp pill (t3 uses 38.5)
private val CONTROL_ROW_GAP = 14.dp // t3 CONTROL_ROW_GAP (separation math only)
private val CONTROL_SEPARATION = (CONTROL_ROW_GAP + CONTROL_HEIGHT) / 2
private val SCROLL_GAP = 8.dp // spec: pill ↔ ↓ gap 8dp

/** Which status story the capsule's first segment tells (priority order). */
private enum class CapsuleStatus { Connection, Running }

/**
 * The floating work capsule above the composer: a frosted pill whose
 * segments compose by priority — connection (reconnect countdown, tap =
 * retry now) beats running (pulsing hexagon + live action + 停止), then
 * subagents (live count → list sheet, A7.4) and the queue. The circular ↓ button slides
 * out from beneath the pill's right edge while the transcript isn't at
 * bottom; the whole overlay fades when there's nothing to say.
 */
@Composable
internal fun FloatingWorkingControl(
    reconnecting: Boolean,
    connectionFailed: Boolean,
    retryEnabled: Boolean,
    reconnectRetryAtMs: Long?,
    statusText: String,
    running: Boolean,
    runningDetail: String?,
    turnStartedAtMs: Long,
    queuedCount: Int,
    subagentCount: Int,
    showScrollToEnd: Boolean,
    onReconnect: () -> Unit,
    onStop: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenSubagents: () -> Unit,
    onScrollToEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val motion = LocalMotion.current
    val status = when {
        reconnecting || connectionFailed -> CapsuleStatus.Connection
        running -> CapsuleStatus.Running
        else -> null
    }
    val hasCapsule = status != null || queuedCount > 0 || subagentCount > 0
    // M10: one curve language — horizontal movement on the spatial spring,
    // fades on enter()/exit(); the scheme itself snaps under reduced
    // motion, so nothing here branches on it.
    val segmentEnter = fadeIn(motion.enter()) + expandHorizontally(motion.spatial())
    val segmentExit = fadeOut(motion.exit()) + shrinkHorizontally(motion.spatial())
    AnimatedVisibility(
        visible = hasCapsule || showScrollToEnd,
        enter = motion.riseIn(),
        exit = motion.sinkOut(),
        modifier = modifier,
    ) {
        // t3's separationProgress: 1 = ↓ sits beside the pill, 0 = tucked
        // under its right edge. The pill shifts +SEP, the arrow −SEP.
        val p by animateFloatAsState(
            targetValue = if (showScrollToEnd) 1f else 0f,
            animationSpec = motion.spatial(),
            label = "separation",
        )
        val sepPx = with(LocalDensity.current) { CONTROL_SEPARATION.toPx() }
        Row(
            horizontalArrangement = Arrangement.spacedBy(SCROLL_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // M10: the capsule itself is an AnimatedVisibility — when the
            // work ends it shrinks out instead of vanishing, so the ↓
            // button never jumps sideways. On the capsule's first appear
            // the segments inside compose already-visible (no enter
            // animation), so nothing double-animates; a segment joining or
            // leaving an existing capsule animates on its own.
            AnimatedVisibility(
                visible = hasCapsule,
                enter = segmentEnter,
                exit = segmentExit,
            ) {
                Surface(
                    shape = CircleShape,
                    color = cs.surfaceContainerLowest.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    shadowElevation = 3.dp,
                    modifier = Modifier.graphicsLayer {
                        translationX = sepPx * (1f - p)
                    },
                ) {
                    Row(
                        Modifier.height(CONTROL_HEIGHT),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Retain the last status for the shrink-out — an
                        // empty ghost collapsing reads as a glitch (M12).
                        val lastStatus = remember { mutableStateOf(status) }
                        if (status != null) lastStatus.value = status
                        AnimatedVisibility(
                            visible = status != null,
                            enter = segmentEnter,
                            exit = segmentExit,
                        ) {
                            AnimatedContent(
                                targetState = lastStatus.value,
                                transitionSpec = { motion.swap() },
                                label = "capsuleStatus",
                            ) { s ->
                                when (s) {
                                    CapsuleStatus.Connection -> ConnectionLabel(
                                        reconnecting = reconnecting,
                                        retryEnabled = retryEnabled,
                                        retryAtMs = reconnectRetryAtMs,
                                        statusText = statusText,
                                        onClick = onReconnect,
                                    )
                                    CapsuleStatus.Running -> RunningLabel(
                                        detail = runningDetail,
                                        startedAtMs = turnStartedAtMs,
                                        onStop = onStop,
                                    )
                                    null -> Unit
                                }
                            }
                        }
                        AnimatedVisibility(
                            visible = subagentCount > 0,
                            enter = segmentEnter,
                            exit = segmentExit,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // t3: a segment's divider exists only when
                                // a prior segment does.
                                if (status != null) SegmentDivider()
                                CapsuleSegment(onClick = onOpenSubagents) {
                                    Icon(
                                        HugeIcons.UserGroup, null,
                                        modifier = Modifier.size(13.dp),
                                        tint = cs.onSurfaceVariant,
                                    )
                                    CapsuleCount(subagentCount, "子代理")
                                }
                            }
                        }
                        AnimatedVisibility(
                            visible = queuedCount > 0,
                            enter = segmentEnter,
                            exit = segmentExit,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (status != null || subagentCount > 0) {
                                    SegmentDivider()
                                }
                                CapsuleSegment(onClick = onOpenQueue) {
                                    Icon(
                                        HugeIcons.Queue01, null,
                                        modifier = Modifier.size(13.dp),
                                        tint = cs.onSurfaceVariant,
                                    )
                                    CapsuleCount(queuedCount, "条排队")
                                    Icon(
                                        HugeIcons.ChevronDown, null,
                                        modifier = Modifier.size(10.dp),
                                        tint = cs.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val scrollInteraction = remember { MutableInteractionSource() }
            Surface(
                onClick = onScrollToEnd,
                enabled = showScrollToEnd,
                interactionSource = scrollInteraction,
                shape = CircleShape,
                color = cs.surfaceContainerLowest.copy(alpha = 0.95f),
                border = BorderStroke(1.dp, cs.outlineVariant),
                shadowElevation = 3.dp,
                modifier = Modifier
                    .size(CONTROL_HEIGHT)
                    .pressScale(scrollInteraction)
                    .graphicsLayer {
                        translationX = -sepPx * (1f - p)
                        alpha = p
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        HugeIcons.ChevronDown, "滚动到底部",
                        modifier = Modifier.size(20.dp),
                        tint = cs.onSurface,
                    )
                }
            }
        }
    }
}

/** t3's `h-4 w-px bg-border` between pill segments. */
@Composable
private fun SegmentDivider() {
    Box(
        Modifier
            .height(16.dp)
            .width(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}

/** One padded, tappable segment of the capsule (t3's px-3 h-11 rows). */
@Composable
private fun CapsuleSegment(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier
            .height(CONTROL_HEIGHT)
            // M20: the capsule's segments sink slightly under the finger.
            .pressScale(interaction)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        content()
    }
}

@Composable
private fun CapsuleText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall.copy(
            fontFeatureSettings = "tnum",
        ),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * M16: a capsule counter — the digit rolls up/down as the count changes
 * (RollingNumber), the unit label stays put. Timers don't roll (they'd
 * move every second); counts change rarely enough to earn it.
 */
@Composable
private fun CapsuleCount(count: Int, label: String) {
    RollingNumber(
        value = count.toLong(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
    CapsuleText(" $label")
}

/**
 * t3's connection label: red 8dp dot + countdown/attempt text; the whole
 * segment is the tap target — it cuts the backoff wait short
 * (kickReconnect / `connectionFloatingStatus`'s onReconnect).
 */
@Composable
private fun ConnectionLabel(
    reconnecting: Boolean,
    retryEnabled: Boolean,
    retryAtMs: Long?,
    statusText: String,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // Remaining backoff seconds — ticks half-second so the ceil never
    // shows a stale digit; parked while the dial itself is in flight.
    var remaining by remember(retryAtMs) {
        mutableIntStateOf(
            retryAtMs?.let { ceil((it - System.currentTimeMillis()) / 1000f).toInt() } ?: 0,
        )
    }
    LaunchedEffect(retryAtMs) {
        val at = retryAtMs ?: return@LaunchedEffect
        while (true) {
            remaining = ceil((at - System.currentTimeMillis()) / 1000f).toInt()
            delay(500)
        }
    }
    // "点击重试" only when a retry can actually fire — a parked backoff
    // (kick shortens the wait) or a dead socket. A live-socket error and
    // an in-flight dial both ignore the tap, so neither advertises it.
    val text = when {
        retryAtMs != null ->
            "重连中 (${remaining.coerceAtLeast(0)}s) · 点击立即重试"
        reconnecting -> "重连中…"
        retryEnabled -> statusText.ifBlank { "连接失败" } + " · 点击重试"
        else -> statusText.ifBlank { "连接失败" }
    }
    val tappable = retryAtMs != null || (retryEnabled && !reconnecting)
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier
            .height(CONTROL_HEIGHT)
            .then(if (tappable) Modifier.pressScale(interaction) else Modifier)
            .clip(CircleShape)
            .let {
                if (tappable) {
                    it.clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        onClick = onClick,
                    )
                } else {
                    it
                }
            }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(cs.error),
        )
        CapsuleText(text, Modifier.widthIn(max = 220.dp))
    }
}

/** The running story: pulsing hexagon + live action + the 停止 segment. */
@Composable
private fun RunningLabel(
    detail: String?,
    startedAtMs: Long,
    onStop: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // Same per-second ticker as WorkRow's live elapsed.
    var elapsed by remember(startedAtMs) {
        mutableIntStateOf(
            if (startedAtMs > 0L) {
                ((System.currentTimeMillis() - startedAtMs) / 1000).toInt()
            } else {
                0
            },
        )
    }
    LaunchedEffect(startedAtMs) {
        if (startedAtMs <= 0L) return@LaunchedEffect
        while (true) {
            delay(1000)
            elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000).toInt()
        }
    }
    val motion = LocalMotion.current
    val detailText = detail?.takeIf { it.isNotBlank() } ?: "处理中"
    // t3's ShimmeringWorkContent on the working label — the same
    // reduced-motion/lifecycle-gated sweep as the live WorkRow.
    Row(
        Modifier
            .height(CONTROL_HEIGHT)
            .padding(start = 14.dp)
            .steppedShimmer(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusHexagon(DevinGoColors.statusOrange, size = 10.dp, pulsing = true)
        // M10: the detail crossfades through swap() — one spatial spring
        // on the width — instead of the old nested animateContentSize +
        // AnimatedContent SizeTransform double clock that made the capsule
        // "breathe" on every tool change. Hard-capped so long actions
        // ellipsize rather than stretching the pill — and capped *separate
        // from the time*, so a long detail never eats the clock. The
        // elapsed time is a sibling, not part of the swap: keyed per
        // second it would crossfade constantly (M16 — timers tick, they
        // don't roll).
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(
                targetState = detailText,
                transitionSpec = { motion.swap() },
                label = "capsuleDetail",
            ) { d ->
                CapsuleText(d, Modifier.widthIn(max = 180.dp))
            }
            if (startedAtMs > 0L) {
                CapsuleText(
                    " · ${elapsed / 60}:" + (elapsed % 60).toString().padStart(2, '0'),
                )
            }
        }
    }
    SegmentDivider()
    // A square glyph, not "停止" text — mid-transition the width clip can
    // halve a glyph into a stray 停 fragment; a shape clips clean. Same
    // filled-square affordance as the composer's stop state.
    val stopInteraction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .height(CONTROL_HEIGHT)
            .pressScale(stopInteraction)
            .clip(CircleShape)
            .clickable(
                interactionSource = stopInteraction,
                indication = LocalIndication.current,
                onClick = onStop,
            )
            .semantics { contentDescription = "停止" }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(10.dp)
                .background(cs.onSurface, RoundedCornerShape(2.5.dp)),
        )
    }
}
