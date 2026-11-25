package com.devingo.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle

/**
 * DevinGo's one motion language. Pick a spec by WHAT changes, never by
 * taste at the call site — the same kind of change moves the same way
 * everywhere.
 *
 * Spatial (position, size, rotation, layout) runs on critically damped
 * springs. A spring retargets from its current velocity, so a disclosure
 * re-tapped mid-flight or a capsule resized while still growing carries on
 * instead of restarting, and nothing overshoots where it belongs.
 *   [fast]    ≈150ms  micro feedback: press, icon swap, chevrons, checks
 *   [spatial] ≈280ms  disclosure, cards, insets, list placement
 *   [slow]    ≈420ms  page-level and long travels
 *
 * Effects (opacity, color) run on short eased tweens: [enter] (decelerate)
 * outlasts [exit] (accelerate), so arrivals read and departures get out of
 * the way.
 *
 * Distance explains origin: things rise a short way from the edge they
 * belong to, small items pop from 0.9 scale — never full-height slides
 * inside a screen.
 *
 * Under reduced motion (the system's animator scale at zero, or the
 * in-app toggle) motion becomes meaning-preserving fades, mirroring
 * iOS's "reduce motion" semantics: spatial movement snaps to its final
 * state while opacity keeps a very short cross-fade ([enter] 80ms /
 * [exit] 60ms) so changes still read as transitions, not teleporting
 * hard cuts. Loop animations (shimmer, pulse) don't run at all.
 */
@Immutable
class MotionScheme(val reduced: Boolean) {
    fun <T> fast(): FiniteAnimationSpec<T> =
        if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 1600f)

    fun <T> spatial(): FiniteAnimationSpec<T> =
        if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 500f)

    fun <T> slow(): FiniteAnimationSpec<T> =
        if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 220f)

    fun <T> enter(): FiniteAnimationSpec<T> =
        if (reduced) tween(REDUCED_ENTER_MS) else tween(ENTER_MS, easing = Decelerate)

    fun <T> exit(): FiniteAnimationSpec<T> =
        if (reduced) tween(REDUCED_EXIT_MS) else tween(EXIT_MS, easing = Accelerate)

    /** A section opening under its header (disclosure rows, detail bodies). */
    fun expandIn(): EnterTransition =
        expandVertically(spatial(), expandFrom = Alignment.Top) + fadeIn(enter())

    fun collapseOut(): ExitTransition =
        shrinkVertically(spatial(), shrinkTowards = Alignment.Top) + fadeOut(exit())

    /** Small things appearing in place: badges, chips, checks, buttons. */
    fun popIn(): EnterTransition = scaleIn(fast(), initialScale = 0.9f) + fadeIn(enter())

    fun popOut(): ExitTransition = scaleOut(fast(), targetScale = 0.9f) + fadeOut(exit())

    /** Surfaces arriving from the bottom edge: cards over the composer, capsules. */
    fun riseIn(): EnterTransition =
        slideInVertically(spatial()) { it / 4 } + fadeIn(enter())

    fun sinkOut(): ExitTransition =
        slideOutVertically(spatial()) { it / 4 } + fadeOut(exit())

    /**
     * Cards pinned above the composer (permission / question / secret):
     * the transcript makes room as the card grows upward from its bottom
     * edge — the layout never jumps ahead of the animation — while the
     * card itself rises the last few dp into place. Exit is symmetric.
     */
    fun bottomCardIn(): EnterTransition =
        expandVertically(spatial(), expandFrom = Alignment.Bottom) + riseIn()

    fun bottomCardOut(): ExitTransition =
        shrinkVertically(spatial(), shrinkTowards = Alignment.Bottom) + sinkOut()

    /** Banners hanging from the top edge. */
    fun dropIn(): EnterTransition =
        expandVertically(spatial(), expandFrom = Alignment.Top) +
            slideInVertically(spatial()) { -it / 2 } + fadeIn(enter())

    fun liftOut(): ExitTransition =
        shrinkVertically(spatial(), shrinkTowards = Alignment.Top) +
            slideOutVertically(spatial()) { -it / 2 } + fadeOut(exit())

    /** Same-slot content swap (labels, status text): cross-fade, size springs. */
    fun swap(): ContentTransform = ContentTransform(
        targetContentEnter = fadeIn(enter()),
        initialContentExit = fadeOut(exit()),
        sizeTransform = SizeTransform(clip = false) { _, _ -> spatial() },
    )

    /**
     * Directional swap: the new content rises in from below while the old
     * leaves upward ([forward]) — or the reverse. Counters going up, steps
     * advancing, the newer state replacing the older.
     */
    fun roll(forward: Boolean): ContentTransform {
        val dir = if (forward) 1 else -1
        return ContentTransform(
            targetContentEnter = slideInVertically(spatial()) { h -> dir * h / 2 } + fadeIn(enter()),
            initialContentExit = slideOutVertically(spatial()) { h -> -dir * h / 2 } + fadeOut(exit()),
            sizeTransform = SizeTransform(clip = false) { _, _ -> spatial() },
        )
    }

    /** Icon replaced in place (copy → check, send → stop). */
    fun iconSwap(): ContentTransform = ContentTransform(
        targetContentEnter = scaleIn(fast(), initialScale = 0.6f) + fadeIn(enter()),
        initialContentExit = scaleOut(fast(), targetScale = 0.6f) + fadeOut(exit()),
        sizeTransform = SizeTransform(clip = false) { _, _ -> fast() },
    )

    companion object {
        const val ENTER_MS = 180
        const val EXIT_MS = 120

        /** Reduced-motion fades: short enough to read as instant, not a cut. */
        const val REDUCED_ENTER_MS = 80
        const val REDUCED_EXIT_MS = 60
        private val Decelerate = CubicBezierEasing(0.2f, 0f, 0f, 1f)
        private val Accelerate = CubicBezierEasing(0.4f, 0f, 1f, 1f)
    }
}

val LocalMotion = staticCompositionLocalOf { MotionScheme(reduced = false) }

/**
 * Press-down feedback for tappables that own an [interactionSource]: a
 * slight sink while the finger is down, springing back on release — the
 * fast spring keeps repeated taps crisp. Pair it with the same source on
 * `clickable`.
 */
fun Modifier.pressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.96f,
): Modifier = composed {
    val motion = LocalMotion.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = motion.fast(),
        label = "pressScale",
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * An icon (or any small glyph) whose replacement pops in place instead of
 * blinking: [state] keys the content, [content] draws it.
 */
@Composable
fun <S> IconSwap(
    state: S,
    modifier: Modifier = Modifier,
    content: @Composable (S) -> Unit,
) {
    val motion = LocalMotion.current
    AnimatedContent(
        targetState = state,
        modifier = modifier,
        transitionSpec = { motion.iconSwap() },
        contentAlignment = Alignment.Center,
        label = "iconSwap",
    ) { content(it) }
}

/**
 * Text whose changed characters roll in place — iOS's numeric content
 * transition. Characters align from the right so units stay put while
 * digits change; tabular figures keep the run from reflowing. [forward]
 * rolls upward (a value going up).
 */
@Composable
fun RollingText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    forward: Boolean = true,
) {
    val motion = LocalMotion.current
    val tabular = remember(style) { style.copy(fontFeatureSettings = "tnum") }
    if (motion.reduced) {
        androidx.compose.material3.Text(text, style = tabular, color = color, modifier = modifier, maxLines = 1)
        return
    }
    Row(modifier) {
        text.forEachIndexed { i, ch ->
            key(text.length - i) {
                AnimatedContent(
                    targetState = ch,
                    transitionSpec = { motion.roll(forward) },
                    label = "rollChar",
                ) { c ->
                    androidx.compose.material3.Text(
                        c.toString(),
                        style = tabular,
                        color = color,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/**
 * [RollingText] for a number: the roll direction follows the value (up when
 * it grows). [format] renders the value — keep the unit outside it unless
 * the unit should roll along.
 */
@Composable
fun RollingNumber(
    value: Long,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    format: (Long) -> String = { it.toString() },
) {
    // A plain holder, not state: the previous value only decides direction
    // and must not trigger a recomposition of its own when updated.
    val last = remember { longArrayOf(value) }
    val forward = value >= last[0]
    androidx.compose.runtime.SideEffect { last[0] = value }
    RollingText(format(value), style, color, modifier, forward)
}
