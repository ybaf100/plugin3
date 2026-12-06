package dev.groupsurvival.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackTest {
    private fun item(id: Long) = FeedbackItem(id, id * 1000, id % 2 == 0L, "글 $id")

    @Test
    fun parsesServerResponseWithoutAuthor() {
        val list = FeedbackItem.parseList(
            """{"enabled":true,"latest":2,"items":[{"id":1,"time":5,"kind":"feedback","text":"좋아요"},
               {"id":2,"time":6,"kind":"bug","text":"버그 상자\n안 열림"}]}"""
        )
        assertEquals(listOf(1L, 2L), list.map { it.id })
        assertTrue(list[1].bug)
        assertEquals("버그 상자\n안 열림", list[1].text)
        assertEquals(list, FeedbackItem.parseList(FeedbackItem.listJson(list)))
    }

    @Test
    fun mergeKeepsOrderNoDuplicatesAndLimit() {
        val merged = FeedbackItem.merge(listOf(item(1), item(2)), listOf(item(2), item(3)), latest = 3, keep = 2)
        assertEquals(listOf(2L, 3L), merged.map { it.id })
    }

    @Test
    fun serverResetClearsCache() {
        val merged = FeedbackItem.merge(listOf(item(5), item(6)), listOf(item(1)), latest = 1)
        assertEquals(listOf(1L), merged.map { it.id })
    }

    @Test
    fun feedbackUrlFromStatusAddress() {
        assertEquals("http://1.2.3.4:25580/feedback?after=7", StatusClient.feedbackUrl("1.2.3.4:25580", 7))
        assertEquals("https://x.com/feedback?after=0", StatusClient.feedbackUrl("https://x.com/status", 0))
    }

    @Test
    fun statusWithoutFeedbackFieldIsZero() {
        assertEquals(0L, ServerStatus.parse("""{"bootId":"a"}""").feedbackLatest)
        assertEquals(4L, ServerStatus.parse("""{"bootId":"a","feedbackLatest":4}""").feedbackLatest)
    }
}
