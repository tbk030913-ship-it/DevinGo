package com.devingo.app

import androidx.compose.animation.core.AnimationConstants
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import com.devingo.app.ui.MotionScheme
import com.devingo.app.ui.reducedFromScales
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T7.0 contract: reduced motion turns spatial springs into snaps and keeps
 * very short fades (80/60ms) instead of dropping opacity motion entirely;
 * the full scheme keeps its documented springs/tweens otherwise.
 */
class Motion_DTest {

    private val full = MotionScheme(reduced = false)
    private val reduced = MotionScheme(reduced = true)

    @Test
    fun `full scheme spatial specs are critically damped springs`() {
        val fast = full.fast<Float>() as SpringSpec
        assertEquals(1f, fast.dampingRatio, 0.001f)
        assertEquals(1600f, fast.stiffness, 0.001f)

        val spatial = full.spatial<Float>() as SpringSpec
        assertEquals(1f, spatial.dampingRatio, 0.001f)
        assertEquals(500f, spatial.stiffness, 0.001f)

        val slow = full.slow<Float>() as SpringSpec
        assertEquals(1f, slow.dampingRatio, 0.001f)
        assertEquals(220f, slow.stiffness, 0.001f)
    }

    @Test
    fun `full scheme fades use the documented durations`() {
        assertEquals(MotionScheme.ENTER_MS, (full.enter<Float>() as TweenSpec).durationMillis)
        assertEquals(MotionScheme.EXIT_MS, (full.exit<Float>() as TweenSpec).durationMillis)
        assertEquals(180, MotionScheme.ENTER_MS)
        assertEquals(120, MotionScheme.EXIT_MS)
    }

    @Test
    fun `reduced scheme snaps all spatial motion`() {
        assertTrue(reduced.fast<Float>() is SnapSpec)
        assertTrue(reduced.spatial<Float>() is SnapSpec)
        assertTrue(reduced.slow<Float>() is SnapSpec)
    }

    @Test
    fun `reduced scheme keeps very short fades instead of snapping opacity`() {
        val enter = reduced.enter<Float>() as TweenSpec
        val exit = reduced.exit<Float>() as TweenSpec
        assertEquals(MotionScheme.REDUCED_ENTER_MS, enter.durationMillis)
        assertEquals(MotionScheme.REDUCED_EXIT_MS, exit.durationMillis)
        assertEquals(80, MotionScheme.REDUCED_ENTER_MS)
        assertEquals(60, MotionScheme.REDUCED_EXIT_MS)
        // Short enough to read as instant — never a multi-hundred-ms fade.
        assertTrue(enter.durationMillis <= AnimationConstants.DefaultDurationMillis)
    }

    @Test
    fun `reduced motion triggers when either system scale is zero`() {
        // T7.0: both scales are observed — zeroing just one already means
        // the user asked for less motion.
        assertTrue(reducedFromScales(animatorScale = 0f, transitionScale = 1f))
        assertTrue(reducedFromScales(animatorScale = 1f, transitionScale = 0f))
        assertTrue(reducedFromScales(animatorScale = 0f, transitionScale = 0f))
        assertFalse(reducedFromScales(animatorScale = 1f, transitionScale = 1f))
        // Non-zero scalings (0.5x, 5x, 10x) are motion, just slower/faster.
        assertFalse(reducedFromScales(animatorScale = 0.5f, transitionScale = 0.5f))
        assertFalse(reducedFromScales(animatorScale = 5f, transitionScale = 1f))
    }
}
