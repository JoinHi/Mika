package com.wangzan101.mika.channel

import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 所有远程渠道共用的收件规则。 */
class ChannelInboxTest {
    private val peer = ChannelPeer("any", "owner", "thread")
    private val notices = mutableListOf<Delivery.Notice>()
    private fun inbox(ask: Delivery.Ask?) = ChannelInbox("any", { ask }) { _, notice -> notices += notice }

    @Test fun onlyInputAsksTakeReplies() {
        assertEquals("a1", inbox(Delivery.Ask("d", "thread", "a1", Delivery.Ask.Kind.Input, "?")).inputAskId("thread"))
        assertNull(inbox(Delivery.Ask("d", "thread", "a1", Delivery.Ask.Kind.Confirm, "?")).inputAskId("thread"))
        assertNull(inbox(null).inputAskId("thread"))
    }

    @Test fun bareStopStopsTheThreadInsteadOfAnswering() {
        val inbox = inbox(null)
        assertNull(inbox.textReplyTo("a1", "stop", quotesMessage = false))
        assertEquals("a1", inbox.textReplyTo("a1", "stop", quotesMessage = true))
        assertEquals("a1", inbox.textReplyTo("a1", "the blue one", quotesMessage = false))
    }

    @Test fun noticeOnlyBecomesNoticeAndIsAcknowledgedWithoutInput() = runTest {
        val received = mutableListOf<ChannelInput>()
        var acked = 0
        inbox(null).dispatch(PendingChannelMessage("m1", peer, "images failed", noticeOnly = true),
            ChannelInputSink { received += it }, acknowledge = { acked++ })
        assertTrue(received.isEmpty())
        assertEquals(1, acked)
        assertEquals("any:notice:thread:m1", notices.single().id)

        inbox(null).dispatch(PendingChannelMessage("m2", peer, "hi", replyToAskId = "a1", requireMatchingAsk = true),
            ChannelInputSink { received += it }, acknowledge = { acked++ })
        assertEquals(ChannelInput.Text(peer, "m2", "hi", "a1", true), received.single())
        assertEquals(1, acked)
    }
}
