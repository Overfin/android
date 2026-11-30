package io.github.overfin.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NowPlayingTest {
    @Test
    fun parse() {
        assertEquals(
            NowPlaying(true, 61_000, 2_700_000, 1920, 800, "Pilot", "A series", "S1 · E1", "https://example.org/images/x?width=512"),
            NowPlaying.parse("""{"playing":true,"position":61000,"duration":2700000,"width":1920,"height":800,"title":"Pilot","artist":"A series","album":"S1 · E1","artwork":"https://example.org/images/x?width=512"}"""),
        )
        // No video, or nonsense: nothing.
        assertNull(NowPlaying.parse("{}"))
        assertNull(NowPlaying.parse("not json"))
        assertNull(NowPlaying.parse("""{"playing":"maybe"}"""))
        // Negative numbers come as nothing; a long title is cut.
        val odd = NowPlaying.parse("""{"playing":false,"position":-5,"duration":-1,"width":-1,"height":0,"title":"${"x".repeat(400)}"}""")!!
        assertEquals(0L, odd.positionMs)
        assertEquals(0L, odd.durationMs)
        assertEquals(0, odd.width)
        assertEquals(300, odd.title.length)
        assertEquals("", odd.artwork)
    }
}
