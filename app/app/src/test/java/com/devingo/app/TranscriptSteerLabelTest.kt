package com.devingo.app

import com.devingo.app.ui.workDurationLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptSteerLabelTest {
    @Test
    fun `steered segment uses continued duration label`() {
        assertEquals("继续了 45 秒", workDurationLabel(45, continued = true))
        assertEquals("继续了 2 分 5 秒", workDurationLabel(125, continued = true))
    }

    @Test
    fun `ordinary segment keeps worked duration label`() {
        assertEquals("工作了 45 秒", workDurationLabel(45))
    }
}
