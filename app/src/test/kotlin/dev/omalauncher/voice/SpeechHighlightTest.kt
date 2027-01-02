package dev.omalauncher.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechHighlightTest {
    @Test fun findsDirectVerbatimWordRange() {
        val text = "Halo dunia, ini tes stabilo."
        val start = text.indexOf("dunia")
        val end = start + "dunia".length
        val range = SpeechHighlighter.findRange(text, SpeechHighlight(text, start, end))
        assertEquals(start until end, range)
        assertEquals("dunia", text.substring(range!!))
    }

    @Test fun mapsMarkdownStrippedSpokenWordToDisplayText() {
        val display = "Lihat **dokumentasi** di [situs resmi](https://example.com) sekarang."
        val spoken = "Lihat dokumentasi di situs resmi sekarang."
        val start = spoken.indexOf("dokumentasi")
        val end = start + "dokumentasi".length
        val range = SpeechHighlighter.findRange(display, SpeechHighlight(spoken, start, end))
        assertNotNull(range)
        assertEquals("dokumentasi", display.substring(range!!))
    }

    @Test fun disambiguatesRepeatedWordsByPosition() {
        val display = "satu dua satu tiga"
        val spoken = "satu dua satu tiga"
        val secondStart = spoken.lastIndexOf("satu")
        val range = SpeechHighlighter.findRange(display, SpeechHighlight(spoken, secondStart, secondStart + 4))
        assertEquals(secondStart until secondStart + 4, range)
    }

    @Test fun chunkFallbackSpansFirstToLastMatchedWord() {
        val display = "Paragraf satu. **Halo dunia** hari ini."
        val range = SpeechHighlighter.findRange(display, SpeechHighlight("Halo dunia hari ini.", 0, 20, isChunk = true))
        assertNotNull(range)
        assertTrue(display.substring(range!!).contains("Halo"))
        assertTrue(display.substring(range).contains("ini"))
    }

    @Test fun wordRangeAtFractionProgressesMonotonicallyAndHandlesEdges() {
        val text = "Satu, dua tiga empat."
        val r0 = SpeechHighlighter.wordRangeAtFraction(text, 0f)
        val rMid = SpeechHighlighter.wordRangeAtFraction(text, 0.55f)
        val r1 = SpeechHighlighter.wordRangeAtFraction(text, 1f)
        assertEquals("Satu", text.substring(r0!!))
        assertNotNull(rMid)
        assertTrue(rMid!!.first >= r0.first)
        assertEquals("empat", text.substring(r1!!))
        assertNull(SpeechHighlighter.wordRangeAtFraction("   ", 0.5f))
        assertFalse(SpeechHighlighter.matchesEntry("", SpeechHighlight(text, 0, 4)))
    }
}
