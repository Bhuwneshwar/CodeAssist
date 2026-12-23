package dev.ide.core.profiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProfilerWireTest {

    @Test
    fun parsesBinderSampleJsonCleanly() {
        val raw = """
            {"ts":1700000000000,"fps":59.4,"totalFrames":120,"jankyFrames":3,"p95FrameMs":14.2,"javaUsedMb":42.5,"javaMaxMb":256.0,"nativeUsedMb":18.3,"pssTotalMb":88.7,"cpuPct":12.6,"threadCount":24,"threads":[{"name":"main","state":"RUNNABLE"},{"name":"RenderThread","state":"TIMED_WAITING"}]}
        """.trimIndent()
        val s = assertNotNull(ProfilerWire.parseBinderSample(raw))
        assertEquals("binder", s.source)
        assertEquals(59.4f, s.fps)
        assertEquals(120, s.totalFrames)
        assertEquals(3, s.jankyFrames)
        assertEquals(14.2f, s.p95FrameMs)
        assertEquals(42.5f, s.javaHeapUsedMb)
        assertEquals(256.0f, s.javaHeapMaxMb)
        assertEquals(18.3f, s.nativeHeapMb)
        assertEquals(88.7f, s.pssTotalMb)
        assertEquals(12.6f, s.cpuPercent)
        assertEquals(24, s.threadCount)
        assertEquals(2, s.threads.size)
        assertEquals("main", s.threads[0].name)
    }

    @Test
    fun parsesDumpsysMeminfoGfxinfoAndPsCpu() {
        val memRaw = """
            App Summary
                                   Pss(KB)                        Rss(KB)
                                   ------                         ------
                       Java Heap:    40960                          45000
                     Native Heap:    20480                          22000
                           Code:     12000                          15000
                      TOTAL PSS:    92160            TOTAL RSS:    120000
        """.trimIndent()
        val mem = ProfilerWire.parseDumpsysMeminfo(memRaw)
        assertEquals(40.0f, mem.javaHeapMb)
        assertEquals(20.0f, mem.nativeHeapMb)
        assertEquals(90.0f, mem.pssTotalMb)

        val gfxRaw = """
            Total frames rendered: 180
            Janky frames: 9 (5.00%)
            90th percentile: 12ms
            95th percentile: 18.5ms
        """.trimIndent()
        val gfx = ProfilerWire.parseDumpsysGfxinfo(gfxRaw)
        assertEquals(180, gfx.totalFrames)
        assertEquals(9, gfx.jankyFrames)
        assertEquals(18.5f, gfx.p95FrameMs)
        assertTrue(gfx.fps in 50f..60f)

        val psRaw = """
            PID %CPU ARGS
            10421 14.8 com.example.myapp
            10500 0.2 com.android.systemui
        """.trimIndent()
        assertEquals(14.8f, ProfilerWire.parsePsCpu("com.example.myapp", psRaw))
    }
}
