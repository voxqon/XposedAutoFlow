package com.github.voxqon.xposed.autoflow.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationMatcherTest {
    @Test
    fun filtersByAppChannelAndTextWithoutReturningNotificationContent() {
        val compiled = NotificationMatcher.compile(NotificationFilter(
            ruleId = "delivery",
            packageName = "com.shop.delivery",
            channelId = "orders",
            title = "已送达",
            operation = NotificationFilter.Operation.CONTAINS,
        ))
        val wrongApp = NotificationInput("com.other", "orders", "已送达", null, "k1")
        val match = NotificationInput("com.shop.delivery", "orders", "包裹已送达", "门口", "k2")
        assertNull(compiled.match(wrongApp, 10))
        val result = compiled.match(match, 11)!!
        assertEquals("delivery", result.ruleId)
        assertEquals("com.shop.delivery", result.packageName)
        assertFalse(result.toString().contains("门口"))
    }

    @Test
    fun initialSnapshotAndUnchangedUpdatesAreSuppressedButChangedTextIsEmitted() {
        val compiled = NotificationMatcher.compile(NotificationFilter(
            ruleId = "download", body = "完成", suppressSameContentUpdates = true,
        ))
        val first = NotificationInput("com.downloader", "status", "下载", "下载完成", "key",
            fromInitialSnapshot = true)
        assertNull(compiled.match(first, 1))
        val unchanged = first.copy(fromInitialSnapshot = false, lifecycle = Lifecycle.UPDATED)
        assertNull(compiled.match(unchanged, 2))
        val changed = unchanged.copy(body = "任务下载完成")
        assertEquals(Lifecycle.UPDATED, compiled.match(changed, 3)?.lifecycle)
        assertNull(compiled.match(changed, 4))
    }

    @Test
    fun regexMatchingIsCaseInsensitiveByDefaultAndUnsafePatternsAreRejected() {
        val filter = NotificationFilter("work", body = "^shift.*ready$",
            operation = NotificationFilter.Operation.REGEX)
        val compiled = NotificationMatcher.compile(filter)
        assertTrue(compiled.match(NotificationInput("com.calendar", null, null, "SHIFT is READY", "k"), 10) != null)
        assertFalse(NotificationMatcher.validate(filter.copy(body = "(a+)+$", ignoreCase = false)).valid)
        assertFalse(NotificationMatcher.validate(filter.copy(body = ".*.*", ignoreCase = false)).valid)
        assertFalse(NotificationMatcher.validate(filter.copy(body = "(?=code)", ignoreCase = false)).valid)
        assertFalse(NotificationMatcher.validate(filter.copy(body = "a?a?a?b")).valid)
    }

    @Test
    fun removalIsDistinctFromAnUnchangedUpdateAndResetsOnRepost() {
        val compiled = NotificationMatcher.compile(NotificationFilter("download", body = "完成"))
        val posted = NotificationInput("com.app", null, null, "完成", "download")
        val removed = posted.copy(lifecycle = Lifecycle.REMOVED)
        assertEquals(Lifecycle.POSTED, compiled.match(posted, 1)?.lifecycle)
        assertEquals(Lifecycle.REMOVED, compiled.match(removed, 2)?.lifecycle)
        assertNull(compiled.match(removed, 3))
        assertEquals(Lifecycle.POSTED, compiled.match(posted, 4)?.lifecycle)
        assertEquals(Lifecycle.REMOVED, compiled.match(removed, 5)?.lifecycle)
    }

    @Test
    fun moduleAndGroupSummaryAreExcludedByDefault() {
        val matcher = NotificationMatcher.compile(NotificationFilter("r"))
        assertNull(matcher.match(NotificationInput("com.github.voxqon.xposed.autoflow", null,
            "title", "body", "key"), 10))
        assertNull(matcher.match(NotificationInput("com.app", null, "title", "body", "key", groupSummary = true), 10))
        val summaries = NotificationMatcher.compile(NotificationFilter("r", includeGroupSummary = true))
        assertTrue(summaries.match(NotificationInput("com.app", null, "title", "body", "key",
            groupSummary = true), 11) != null)
    }
}
