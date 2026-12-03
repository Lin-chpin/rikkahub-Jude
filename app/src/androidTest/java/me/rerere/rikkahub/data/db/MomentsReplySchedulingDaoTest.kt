package me.rerere.rikkahub.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.repository.MomentReplyStatus
import me.rerere.rikkahub.data.repository.MomentRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class MomentsReplySchedulingDaoTest {
    @Test
    fun visibleReactionsAndRepliesAreUnreadButWhitespaceOnlyReactionIsSilent() = runBlocking {
        withRepository { repository ->
            val scope = Uuid.random()
            suspend fun post() = repository.postUserMoment(scope, "Moment", emptyList(), now = 100)

            repository.completeReaction(post(), liked = false, content = "  \t\n", imageDescription = null, now = 101)
            assertFalse(repository.observeHasUnread(scope).first())

            repository.completeReaction(post(), liked = true, content = "", imageDescription = null, now = 102)
            assertTrue(repository.observeHasUnread(scope).first())
            assertEquals(102L, repository.observeLatestUnreadAt(scope).first())
            repository.markViewed(scope, viewedAt = 102)
            assertFalse(repository.observeHasUnread(scope).first())
            assertNull(repository.observeLatestUnreadAt(scope).first())

            val commentedMoment = post()
            repository.completeReaction(commentedMoment, liked = false, content = "Comment", imageDescription = null, now = 103)
            assertTrue(repository.observeHasUnread(scope).first())
            repository.markViewed(scope, viewedAt = 103)
            repository.addUserComment(commentedMoment, "User comment", now = 104)
            assertFalse(repository.observeHasUnread(scope).first())
            repository.completeCommentReply(repository.getComments(commentedMoment).single(), "AI reply", now = 105)
            assertTrue(repository.observeHasUnread(scope).first())
            assertEquals(105L, repository.observeLatestUnreadAt(scope).first())
        }
    }

    @Test
    fun earliestDueSpansScopesAndUnavailableScopeCanMoveBackWithoutCompleting() = runBlocking {
        withRepository { repository ->
            val first = repository.postUserMoment(Uuid.random(), "First", emptyList(), now = 1)
            val second = repository.postUserMoment(Uuid.random(), "Second", emptyList(), now = 2_000_000)
            val comment = repository.addUserComment(second, "Comment", now = 2)
            val firstDue = checkNotNull(repository.getMoment(first)).replyDueAt
            val secondDue = checkNotNull(repository.getMoment(second)).replyDueAt
            val commentDue = checkNotNull(repository.getComments(second).single().replyDueAt)

            assertEquals(commentDue, repository.getNextPendingReplyDueAt())
            assertEquals(listOf(comment), repository.getAllDueUserComments(now = commentDue, limit = 1).map { it.id })
            assertEquals(emptyList<Uuid>(), repository.getAllDueUserMoments(now = commentDue, limit = 1).map { it.id })

            val retryAt = secondDue + 1
            repository.deferPendingComment(comment, now = commentDue, retryAt = retryAt)
            assertEquals(MomentReplyStatus.PENDING, repository.getComments(second).single().replyStatus)
            assertEquals(firstDue, repository.getNextPendingReplyDueAt())
            assertEquals(listOf(first), repository.getAllDueUserMoments(now = firstDue, limit = 1).map { it.id })

            repository.deferPendingMoment(first, now = firstDue, retryAt = retryAt)
            assertEquals(secondDue, repository.getNextPendingReplyDueAt())
            repository.completeReaction(first, liked = false, content = "", imageDescription = null, now = retryAt)
            repository.completeReaction(second, liked = false, content = "", imageDescription = null, now = retryAt)
            repository.completeCommentReply(repository.getComments(second).single(), "AI reply", now = retryAt)
            assertNull(repository.getNextPendingReplyDueAt())
        }
    }

    @Test
    fun rotatingAnEntireFailedBatchKeepsItPendingAndLetsNewerDueWorkRunNext() = runBlocking {
        withRepository { repository ->
            val scope = Uuid.random()
            val work = List(5) { index ->
                val createdAt = 1L + index * 1_000_000L
                val moment = repository.postUserMoment(scope, "Moment", emptyList(), now = createdAt)
                val comment = repository.addUserComment(moment, "Comment", now = createdAt)
                moment to comment
            }
            val now = 6_000_000L
            val retryAt = now + 120_000L
            val moments = repository.getAllDueUserMoments(now, limit = 3)
            val comments = repository.getAllDueUserComments(now, limit = 3)
            assertEquals(work.take(3).map { it.first }, moments.map { it.id })
            assertEquals(work.take(3).map { it.second }, comments.map { it.id })

            moments.forEach { repository.deferPendingMoment(it.id, now, retryAt) }
            comments.forEach { repository.deferPendingComment(it.id, now, retryAt) }

            val nextMoments = repository.getAllDueUserMoments(retryAt, limit = 3)
            val nextComments = repository.getAllDueUserComments(retryAt, limit = 3)
            assertEquals(work.drop(3).map { it.first }, nextMoments.take(2).map { it.id })
            assertEquals(work.drop(3).map { it.second }, nextComments.take(2).map { it.id })
            assertEquals(MomentReplyStatus.PENDING, nextMoments.last().replyStatus)
            assertEquals(MomentReplyStatus.PENDING, nextComments.last().replyStatus)
        }
    }

    private suspend fun withRepository(block: suspend (MomentRepository) -> Unit) {
        val database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).build()
        try {
            block(MomentRepository(database.momentDao()))
        } finally {
            database.close()
        }
    }
}
