package com.galiais.agent

import com.galiais.agent.engine.browser.sampleFrame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserScreenshotFrameTest {
    @Test fun uniformlyPaintedFrameIsUniform() {
        val sampling = sampleFrame(width = 720, height = 1440) { _, _ -> 0xFFFFFFFF.toInt() }
        assertFalse(sampling.transparent)
        assertTrue(sampling.uniform)
    }

    @Test fun frameWithPageContentIsNotUniform() {
        val sampling = sampleFrame(width = 720, height = 1440) { x, _ ->
            if (x < 360) 0xFFFFFFFF.toInt() else 0xFF1A1A1AU.toInt()
        }
        assertFalse(sampling.transparent)
        assertFalse(sampling.uniform)
    }

    @Test fun fullyTransparentFrameIsTransparent() {
        val sampling = sampleFrame(width = 720, height = 1440) { _, _ -> 0x00FFFFFF }
        assertTrue(sampling.transparent)
    }
}
