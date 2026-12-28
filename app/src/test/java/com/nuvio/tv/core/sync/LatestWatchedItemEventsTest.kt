package com.nuvio.tv.core.sync

import com.nuvio.tv.data.remote.supabase.SupabaseWatchedItemEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class LatestWatchedItemEventsTest {
    private fun event(id: Long, operation: String, episode: Int? = null) = SupabaseWatchedItemEvent(
        eventId = id,
        operation = operation,
        contentId = "tt1",
        contentType = "movie",
        season = episode?.let { 1 },
        episode = episode,
        watchedAt = 1L
    )

    @Test
    fun `a mark undone in the same page stays undone`() {
        val latest = latestWatchedItemEvents(
            listOf(event(1, "upsert"), event(3, "delete"), event(2, "upsert", episode = 4))
        )
        assertEquals(mapOf(3L to "delete", 2L to "upsert"), latest.associate { it.eventId to it.operation })
    }
}
