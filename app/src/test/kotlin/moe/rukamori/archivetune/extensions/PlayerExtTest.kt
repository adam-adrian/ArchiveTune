/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.extensions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class PlayerExtTest {
    @Test
    fun `empty queue returns null without indexing`() {
        val result =
            findMediaItemIndexById(
                itemCount = 0,
                currentIndex = 0,
                mediaId = "song-1",
                mediaIdAt = {
                    fail("mediaIdAt should not be invoked when itemCount == 0")
                    ""
                },
            )

        assertNull(result)
    }

    @Test
    fun `finds match at current index`() {
        val queue = listOf("song-0", "song-1", "song-2")

        val result =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = 1,
                mediaId = "song-1",
                mediaIdAt = queue::get,
            )

        assertEquals(1, result)
    }

    @Test
    fun `finds forward match after current index`() {
        val queue = listOf("song-0", "song-1", "song-2", "song-3")

        val result =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = 1,
                mediaId = "song-3",
                mediaIdAt = queue::get,
            )

        assertEquals(3, result)
    }

    @Test
    fun `wraps around to find match before current index`() {
        val queue = listOf("song-0", "song-1", "song-2", "song-3")

        val result =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = 2,
                mediaId = "song-0",
                mediaIdAt = queue::get,
            )

        assertEquals(0, result)
    }

    @Test
    fun `duplicate ids prefer match at or after current index before wrapping`() {
        val queue = listOf("dup", "song-1", "song-2", "dup", "song-4")

        val fromCurrent =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = 2,
                mediaId = "dup",
                mediaIdAt = queue::get,
            )
        val wrappedDuplicate =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = 4,
                mediaId = "dup",
                mediaIdAt = queue::get,
            )

        assertEquals(3, fromCurrent)
        assertEquals(0, wrappedDuplicate)
    }

    @Test
    fun `unset or out-of-bounds current index safely falls back to scanning from zero`() {
        val queue = listOf("song-0", "song-1", "song-2")

        val fromUnset =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = -1,
                mediaId = "song-2",
                mediaIdAt = queue::get,
            )
        val fromTooLarge =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = queue.size,
                mediaId = "song-1",
                mediaIdAt = queue::get,
            )

        assertEquals(2, fromUnset)
        assertEquals(1, fromTooLarge)
    }

    @Test
    fun `absent id returns null`() {
        val queue = listOf("song-0", "song-1", "song-2")

        val result =
            findMediaItemIndexById(
                itemCount = queue.size,
                currentIndex = 1,
                mediaId = "missing",
                mediaIdAt = queue::get,
            )

        assertNull(result)
    }
}
