package com.hossamaldeenhassan.nazzel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchTest {
    @Test
    fun unicodeTitleIsPreserved() {
        val title = "《一生一世》片尾曲MV《續寫》單依純 再重來一次也會記得愛你這件事 | 愛奇藝"
        val clean = sanitizeFileBase(title)
        assertTrue(clean.contains("一生一世"))
        assertTrue(clean.contains("單依純"))
        assertTrue(clean.contains("愛奇藝"))
        assertFalse(clean.contains("|"))
        assertEquals("nazzel-%(id).40s-%(format_id).20s.%(ext)s", downloadTitleTemplate())
        val finalName = readableFinalName("[Engsub + Vietsub] Jung Yong Hwa - Because I miss you @OST Heartstrings {JYHeffectvn}", "nazzel-xqNHwN9LWAc-f396.mp4", "mp4")
        assertTrue(finalName.contains("Jung Yong Hwa"))
        assertTrue(finalName.endsWith("[xqNHwN9LWAc].mp4"))
        assertTrue(finalName.toByteArray(Charsets.UTF_8).size <= 145)
    }

    @Test
    fun estimateReactsToResolutionQualityAndTarget() {
        val source = 153L * 1024 * 1024
        val duration = 22L * 60 * 1000
        fun estimate(height: Int, bpp: Double, audio: Int, cap: Double, target: Double? = null) =
            estimateCompressBytes(source, duration, 1280, 720, height, bpp, audio, cap, if (cap < 0.5) 0.3 else 0.85, target)
        assertTrue(estimate(720, 0.055, 64, 0.4) > estimate(480, 0.055, 64, 0.4))
        assertTrue(estimate(480, 0.055, 64, 0.4) > estimate(360, 0.055, 64, 0.4))
        assertTrue(estimate(480, 0.14, 128, 0.7) > estimate(480, 0.055, 64, 0.4))
        assertEquals(50L * 1024 * 1024, estimate(720, 0.09, 96, 0.55, 50.0))
    }
}
