package io.github.overfin.android

import org.junit.Assert.assertEquals
import org.junit.Test

class MetadataTest {
    @Test
    fun parse() {
        assertEquals(
            Metadata("Pilot", "A series", "S1 · E1", "https://example.org/images/x?width=512"),
            Metadata.parse("""{"title":"Pilot","artist":"A series","album":"S1 · E1","artwork":"https://example.org/images/x?width=512"}"""),
        )
        // Nothing, or nonsense: nothing shown.
        assertEquals(Metadata("", "", "", ""), Metadata.parse(""))
        assertEquals(Metadata("", "", "", ""), Metadata.parse("not json"))
        assertEquals(300, Metadata.parse("""{"title":"${"x".repeat(400)}"}""").title.length)
    }
}
