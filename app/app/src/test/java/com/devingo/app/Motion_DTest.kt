package com.devingo.app

import androidx.compose.animation.core.AnimationConstants
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import com.devingo.app.ui.MotionScheme
import org.junit.Assert.assertEquals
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
}
