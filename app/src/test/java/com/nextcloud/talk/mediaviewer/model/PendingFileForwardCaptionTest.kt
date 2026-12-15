/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.mediaviewer.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The confirmation of a file forward: the text the user confirmed in the dialog becomes the caption that is sent
 * under the file, per file.
 */
class PendingFileForwardCaptionTest {

    private fun entry(caption: String) =
        PendingFileForward.Entry(
            userId = 1L,
            remotePath = "/Talk/a.jpg",
            caption = caption,
            fileId = "7",
            fileName = "a.jpg",
            fileSize = 10L
        )

    @Test
    fun `the text confirmed in the dialog becomes the caption of the taken entry`() {
        val key = PendingFileForward.put(entry("Forwarded from Ada\nhow it looks"))
        val captions = mapOf(key to "how it looks")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("how it looks", confirmed.single().caption)
        assertNull(PendingFileForward.peek(key))
    }

    @Test
    fun `a cleared field forwards the file without a text`() {
        val key = PendingFileForward.put(entry("Forwarded from Ada\nhow it looks"))
        val captions = mapOf(key to "")

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals("", confirmed.single().caption)
    }

    @Test
    fun `a field kept as it was sends the caption of the entry byte for byte`() {
        val caption = "Forwarded from Ada\nhow it looks"
        val key = PendingFileForward.put(entry(caption))
        val captions = mapOf(key to caption)

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), captions)

        assertEquals(entry(caption), confirmed.single())
    }

    @Test
    fun `every file gets the text of its own field`() {
        val first = PendingFileForward.put(entry("Forwarded from Ada\nfirst"))
        val second = PendingFileForward.put(entry("Forwarded from Ada\nsecond"))
        val captions = mapOf(first to "edited first", second to "Forwarded from Ada\nsecond")

        val confirmed = PendingFileForward.takeConfirmed(listOf(first, second), captions)

        assertEquals(listOf("edited first", "Forwarded from Ada\nsecond"), confirmed.map { it.caption })
        assertEquals(listOf("/Talk/a.jpg", "/Talk/a.jpg"), confirmed.map { it.remotePath })
    }

    @Test
    fun `a key without a text keeps the caption of its entry`() {
        val key = PendingFileForward.put(entry("Forwarded from Ada\nhow it looks"))

        val confirmed = PendingFileForward.takeConfirmed(listOf(key), emptyMap())

        assertEquals("Forwarded from Ada\nhow it looks", confirmed.single().caption)
    }
}
