package com.wangzan101.mika.slack

import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackFile
import com.wangzan101.mika.core.cap.slack.SlackMessage
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.RunDeliveryIds
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class SlackStoreAndChannelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val passthroughCipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }

    private val peer = ChannelPeer(SlackChannel.ID, "U_OWNER", "D_DM")

    private fun sampleAccount() = SlackAccount(
        botToken = "xoxb-test",
        appToken = "xapp-test",
        botUserId = "U_BOT",
        botName = "Mika",
        teamId = "T1",
        teamName = "Acme",
        ownerUserId = "U_OWNER",
        dmChannelId = "D_DM",
        enabled = true,
    )

    private fun images(fail: Boolean) = object : SlackImages {
        override suspend fun saveIncoming(botToken: String, message: SlackMessage, peer: ChannelPeer, maxBytes: Long): List<SavedSlackImage> =
            if (fail) throw IOException("too large") else listOf(SavedSlackImage("/workspace/inbox/slack_${message.eventId}.png", 10L))
        override suspend fun verify(peer: ChannelPeer, image: Delivery.Image) = false
        override suspend fun read(peer: ChannelPeer, image: Delivery.Image) = ByteArray(0)
    }

    private class Harness(val store: SlackStore, val channel: SlackChannel) {
        val received = mutableListOf<ChannelInput>()
        val notices = mutableListOf<Delivery.Notice>()
    }

    private fun harness(
        ask: Delivery.Ask? = null,
        failImages: Boolean = false,
        store: SlackStore = SlackStore(tmp.newFolder(), passthroughCipher).apply { saveAccount(sampleAccount()) },
    ): Harness {
        lateinit var h: Harness
        val channel = SlackChannel(
            SlackApi(OkHttpClient()), store, images(failImages), { 1024L }, { "images failed" },
            activeAsk = { ask },
            reportImageFailure = { _, notice -> h.notices += notice },
        )
        h = Harness(store, channel)
        channel.start(ChannelInputSink { h.received += it })
        return h
    }

    private suspend fun Harness.receive(message: SlackMessage) {
        val account = checkNotNull(store.current())
        channel.stageIncoming(message, account)
        channel.drainIncoming(account)
    }

    private fun dm(id: String, text: String, threadTs: String? = null, image: Boolean = false) = SlackMessage(
        eventId = id,
        channelId = "D_DM",
        channelType = "im",
        userId = "U_OWNER",
        teamId = "T1",
        text = text,
        threadTs = threadTs,
        files = if (image) listOf(SlackFile("F$id", "photo.png", "image/png", 10L, "https://files.slack.com/photo.png")) else emptyList(),
    )

    @Test fun storePersistsAccountUnlockGrantAndDeduplicatesMessages() {
        val dir = tmp.newFolder()
        val store = SlackStore(dir, passthroughCipher)
        assertNull(store.current())
        assertFalse(store.canUnlock(peer))

        store.saveAccount(sampleAccount())
        assertTrue(store.isOwner("U_OWNER", "D_DM"))
        assertFalse(store.isOwner("U_OTHER", "D_DM"))

        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(peer))
        assertFalse(store.canUnlock(ChannelPeer(SlackChannel.ID, "U_OTHER", "D_DM")))
        assertFalse(store.canUnlock(ChannelPeer("wechat", "U_OWNER", "D_DM")))

        val event = SlackIncoming(dm("Ev1", "hello"), null)
        val account = checkNotNull(store.current())
        assertTrue(store.stage(event, peer, account))
        assertFalse(store.stage(event, peer, account))
        store.acknowledge("Ev1")
        assertTrue(store.hasMessage("Ev1"))

        val reloaded = SlackStore(dir, passthroughCipher)
        assertNotNull(reloaded.current())
        assertTrue(reloaded.canUnlock(peer))
        assertTrue(reloaded.hasMessage("Ev1"))

        // 关掉接收后不再解锁
        reloaded.setEnabled(false)
        assertFalse(reloaded.canUnlock(peer))
    }

    @Test fun channelFiltersNonOwnerAndRoutesStopAndText() = runTest {
        val h = harness()
        h.receive(dm("e1", "hi").copy(userId = "U_OTHER"))
        h.receive(dm("e2", "hi").copy(channelId = "C_CHAN", channelType = "channel"))
        h.receive(dm("e3", "!pair ABC123"))
        assertTrue(h.received.isEmpty())

        h.receive(dm("e4", "check status"))
        h.receive(dm("e4", "check status"))
        h.receive(dm("e5", "/stop"))

        assertEquals(listOf("check status", "/stop"), h.received.map { (it as ChannelInput.Text).text })
    }

    /** 任务在等回答时,私信里的回复要带上提问编号;不在消息列里的「停止」不带,停整条线。 */
    @Test fun replyWhileAskIsOpenCarriesAskIdExceptBareStop() = runTest {
        val h = harness(ask = Delivery.Ask("d1", "D_DM", "ask-1", Delivery.Ask.Kind.Input, "Which one?"))
        h.receive(dm("e1", "the blue one"))
        h.receive(dm("e2", "stop"))
        h.receive(dm("e3", "stop", threadTs = "100.1"))
        h.receive(dm("e4", "this", image = true))

        val texts = h.received.map { it as ChannelInput.Text }
        assertEquals(listOf("ask-1", null, "ask-1", "ask-1"), texts.map { it.replyToAskId })
        assertEquals(listOf(false, false, false, true), texts.map { it.requireMatchingAsk })
    }

    /** 图片收不下来:只回一条提示并确认,不把提示当成用户的话起任务。 */
    @Test fun imageFailureSendsNoticeAndNeverStartsTask() = runTest {
        val h = harness(failImages = true)
        h.receive(dm("e1", "look at this", image = true))

        assertTrue(h.received.isEmpty())
        assertEquals("images failed", h.notices.single().text)
        assertTrue(h.store.hasMessage("e1"))
        assertTrue(h.store.pending().isEmpty())
    }

    @Test fun unacknowledgedMessagesAreReplayedAfterReconnect() = runTest {
        val h = harness()
        val account = checkNotNull(h.store.current())
        h.receive(dm("e1", "first"))
        h.channel.drainIncoming(account, replayPending = true)
        assertEquals(listOf("e1", "e1"), h.received.map { (it as ChannelInput.Text).messageId })

        h.channel.acknowledge("e1")
        h.channel.drainIncoming(account, replayPending = true)
        assertEquals(2, h.received.size)
    }

    @Test fun stagedImageSurvivesRestartBeforeDownload() = runTest {
        val dir = tmp.newFolder()
        val store = SlackStore(dir, passthroughCipher).apply { saveAccount(sampleAccount()) }
        val h = harness(store = store)
        val message = dm("e1", "look at this", threadTs = "100.1", image = true)
        h.channel.stageIncoming(message, checkNotNull(store.current()))
        assertTrue(h.received.isEmpty())
        assertTrue(store.pending().isEmpty())

        val reopened = SlackStore(dir, passthroughCipher)
        val resumed = harness(store = reopened)
        resumed.channel.drainIncoming(checkNotNull(reopened.current()), replayPending = true)

        val delivery = resumed.received.single() as ChannelInput.Text
        assertEquals("e1", delivery.messageId)
        assertTrue("/workspace/inbox/slack_e1.png" in delivery.text)
        assertEquals("100.1", reopened.lastThread(peer))
        assertTrue(reopened.incoming().isEmpty())
        assertEquals("e1", reopened.pending().single().messageId)

        resumed.channel.acknowledge("e1")
        resumed.receive(message)
        assertEquals(1, resumed.received.size)
    }

    @Test fun askGoesOutAsNewMessageAndDeletesItsRunsPlaceholder() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val store = SlackStore(tmp.newFolder(), passthroughCipher).apply { saveAccount(sampleAccount()) }
            val channel = SlackChannel(
                SlackApi(OkHttpClient(), baseUrl = server.url("/api").toString().trimEnd('/')),
                store, images(false), { 1024L }, { "images failed" },
            )
            server.enqueue(MockResponse().setBody("""{"ok":true,"ts":"200.1"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true,"ts":"200.2"}"""))
            channel.send(peer, Delivery.Notice(RunDeliveryIds.accepted("run-1"), peer.threadId, "Mika is thinking…"))
            channel.send(peer, Delivery.Notice(RunDeliveryIds.accepted("run-2"), peer.threadId, "Mika is thinking…"))
            server.takeRequest(); server.takeRequest()

            server.enqueue(MockResponse().setBody("""{"ok":true,"ts":"200.3"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            assertEquals(SendOutcome.Delivered, channel.send(peer,
                Delivery.Ask(RunDeliveryIds.ask("run-2", "a1"), peer.threadId, "ask-1", Delivery.Ask.Kind.Input, "Which one?")))

            val ask = server.takeRequest()
            assertEquals("/api/chat.postMessage", ask.path)
            assertTrue(ask.body.readUtf8().contains("Which one?"))
            val delete = server.takeRequest()
            assertEquals("/api/chat.delete", delete.path)
            assertTrue(delete.body.readUtf8().contains("\"ts\":\"200.2\""))
        } finally {
            server.shutdown()
        }
    }

    @Test fun reconnectCatchesUpOwnerMessagesAfterTheLastOneSeenAndDedupesByTs() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val store = SlackStore(tmp.newFolder(), passthroughCipher).apply { saveAccount(sampleAccount()) }
            val received = mutableListOf<ChannelInput>()
            val channel = SlackChannel(
                SlackApi(OkHttpClient(), baseUrl = server.url("/api").toString().trimEnd('/')),
                store, images(false), { 1024L }, { "images failed" },
            )
            channel.start(ChannelInputSink { received += it })
            val account = checkNotNull(store.current())
            channel.stageIncoming(dm("Ev1", "seen live").copy(ts = "1700000000.000100"), account)
            channel.drainIncoming(account)
            server.enqueue(MockResponse().setBody("""{"ok":true,"messages":[
                {"type":"message","user":"U_BOT","bot_id":"B1","text":"reply","ts":"1700000002.000100"},
                {"type":"message","user":"U_OWNER","text":"second","ts":"1700000001.000200"},
                {"type":"message","user":"U_OWNER","text":"first","ts":"1700000001.000100"},
                {"type":"message","subtype":"message_changed","ts":"1700000001.000300"}
            ]}"""))

            channel.catchUp(account)
            channel.drainIncoming(account)
            // 同一条之后又从 Socket 到了(事件编号不同),按 ts 不再收
            channel.stageIncoming(dm("Ev9", "first").copy(ts = "1700000001.000100"), account)
            channel.drainIncoming(account)

            val request = server.takeRequest()
            assertTrue(request.path!!.startsWith("/api/conversations.history?channel=D_DM&oldest=1700000000.000100"))
            assertEquals(listOf("seen live", "first", "second"), received.map { (it as ChannelInput.Text).text })
        } finally {
            server.shutdown()
        }
    }
}
