package com.example.musicplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {

    @Test
    fun `parse extracts LRC timestamps and lyric lines correctly`() {
        val lrcContent = """
            [00:05.12] First line of song
            [00:12.50] Second line of song
            [01:03.00] Third line of song
        """.trimIndent()

        val parsed = LrcParser.parse(lrcContent)

        assertEquals(3, parsed.size)
        assertEquals(5120L, parsed[0].timestampMs)
        assertEquals("First line of song", parsed[0].text)
        assertEquals(12500L, parsed[1].timestampMs)
        assertEquals("Second line of song", parsed[1].text)
        assertEquals(63000L, parsed[2].timestampMs)
        assertEquals("Third line of song", parsed[2].text)
    }

    @Test
    fun `isLrcFormat identifies LRC formatted text versus plain text`() {
        val lrcContent = "[01:23.45] Some lyrics"
        val plainText = "Just plain text without timestamps"

        assertTrue(LrcParser.isLrcFormat(lrcContent))
        assertFalse(LrcParser.isLrcFormat(plainText))
    }

    @Test
    fun `getActiveIndex finds current active line for playback position`() {
        val lrcContent = """
            [00:10.00] Intro line
            [00:20.00] Verse 1 line
            [00:30.00] Chorus line
        """.trimIndent()

        val parsed = LrcParser.parse(lrcContent)

        assertEquals(0, LrcParser.getActiveIndex(parsed, 10000L))
        assertEquals(1, LrcParser.getActiveIndex(parsed, 22000L))
        assertEquals(2, LrcParser.getActiveIndex(parsed, 35000L))
    }
}
