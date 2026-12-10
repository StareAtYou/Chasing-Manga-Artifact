package com.chasingmanga.android

import org.junit.Assert.*
import org.junit.Test

class DownloadPolicyTest {
    private fun entry(id: String, work: String) =
        DownloadEntry(
            id,
            MangaWork("source", work, work),
            MangaChapter("source|$work", "chapter$id", id, 0),
        )

    @Test
    fun distributesSlotsAcrossWorksBeforeStartingSecondChapter() {
        val queue = listOf(entry("a1", "a"), entry("a2", "a"), entry("b1", "b"))
        assertEquals("b1", DownloadPolicy.next(queue, listOf(entry("active", "a")))?.id)
    }

    @Test
    fun boundsParallelChaptersForEachWork() {
        val active = listOf(entry("a1", "a"), entry("a2", "a"))
        assertNull(DownloadPolicy.next(listOf(entry("a3", "a")), active))
    }

    @Test
    fun pausedAndFinishedTasksAreNeverScheduled() {
        val queued = entry("queued", "b")
        val tasks =
            listOf(
                entry("paused", "a").copy(state = "paused"),
                entry("done", "a").copy(state = "completed"),
                queued,
            )
        assertEquals(queued, DownloadPolicy.next(tasks, emptyList()))
    }

    @Test
    fun globalChapterLimitIsEnforcedAcrossIndependentWorks() {
        val active = (1..4).map { entry("$it", "work$it") }
        assertNull(DownloadPolicy.next(listOf(entry("next", "another")), active))
    }

    @Test
    fun processRecoveryOnlyRestartsInterruptedTasks() {
        assertEquals("queued", DownloadPolicy.restoredState("running"))
        assertEquals("paused", DownloadPolicy.restoredState("paused"))
        assertEquals("failed", DownloadPolicy.restoredState("failed"))
    }
}
