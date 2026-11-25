package com.devingo.app.ui

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.devingo.app.R
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shared primitives kept from the v1 workbench: hairlines, monospace text
 * helpers, reduced-motion detection, the status hexagon and its pulse.
 * The v1 rail/timeline primitives are gone — v2 renders turns and work
 * rows instead; the shimmer sweep and press-scale feedback moved to
 * WorkShimmer.kt (`steppedShimmer`) and Motion.kt (`pressScale`).
 */

/** Devin's separators are hairlines; half-density pixels read as 1px lines. */
val Hairline = 0.5.dp

/** JetBrains Mono for code, commands, paths, ids and token counts only. */
val MonoFamily = FontFamily(Font(R.font.jetbrains_mono))

/**
 * True while motion should reduce to short fades: the system's animator
 * or transition scale is at zero, or the in-app 减少动态效果 toggle is on.
 * Reads the theme's [LocalMotion] so all call sites react live — the
 * scheme itself is rebuilt in DevinGoTheme when either source flips.
 */
@Composable
fun isReducedMotion(): Boolean = LocalMotion.current.reduced

/**
 * T7.0's system half: reduced when *either* animation scale is off —
 * the animator scale gates most motion, but a user can zero the
 * transition scale alone and the design must still respect it.
 */
internal fun reducedFromScales(animatorScale: Float, transitionScale: Float): Boolean =
    animatorScale == 0f || transitionScale == 0f

private fun systemReducedMotion(resolver: ContentResolver): Boolean = reducedFromScales(
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
    Settings.Global.getFloat(resolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f),
)

/**
 * Live view of the system's reduced-motion setting: a ContentObserver on
 * the animator/transition scales, re-read on every change. Flipping the
 * developer-option scale takes effect without an app restart. (Compose
 * already multiplies animation durations by the scale — this observer
 * exists so the *design* can change: movement becomes fades, loops stop.)
 */
@Composable
fun rememberSystemReducedMotion(): State<Boolean> {
    val resolver = LocalContext.current.contentResolver
    val reduced = remember { mutableStateOf(systemReducedMotion(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced.value = systemReducedMotion(resolver)
            }
        }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer,
        )
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.TRANSITION_ANIMATION_SCALE),
            false,
            observer,
        )
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduced
}

/** Monospace body text for code, paths, terminal output and ids. */
@Composable
fun monoText(base: TextStyle = MaterialTheme.typography.bodySmall): TextStyle =
    base.copy(fontFamily = MonoFamily)

/**
 * The shared activity pulse: alpha breathing between 0.45 and 1 in 900ms
 * legs while [active] (the sanctioned loop of the motion language —
 * pulses are exempt from the token durations, never run under reduced
 * motion). When the pulse stops, the alpha glides back to solid with
 * `fast()` instead of jumping mid-breath (M18).
 *
 * Read the returned state inside a *draw* lambda (`drawBehind`, Canvas)
 * or `graphicsLayer` — never in composition — so the pulse repaints
 * without recomposing (T3.6).
 */
@Composable
fun rememberPulseAlpha(active: Boolean): State<Float> {
    val motion = LocalMotion.current
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(active, motion.reduced) {
        if (active && !motion.reduced) {
            while (true) {
                alpha.animateTo(0.45f, tween(900))
                alpha.animateTo(1f, tween(900))
            }
        } else {
            alpha.animateTo(1f, motion.fast())
        }
    }
    return alpha.asState()
}

/**
 * Devin's activity glyph: a pointy-top hexagon. [pulsing] breathes the alpha
 * between 0.45 and 1 over 900ms — disabled under reduced motion.
 */
@Composable
fun StatusHexagon(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 11.dp,
    pulsing: Boolean = false,
) {
    val alpha = rememberPulseAlpha(pulsing)
    Canvas(modifier.size(size)) {
        val radius = this.size.minDimension / 2f
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val path = androidx.compose.ui.graphics.Path().apply {
            for (i in 0 until 6) {
                val angle = Math.toRadians(-90.0 + i * 60.0)
                val x = cx + radius * cos(angle).toFloat()
                val y = cy + radius * sin(angle).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
        // Draw-phase read: the pulse repaints without recomposing.
        drawPath(path, color.copy(alpha = alpha.value))
    }
}
