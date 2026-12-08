package com.wangzan101.mika.telegram

import com.wangzan101.mika.core.cap.telegram.TelegramAccount
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.RunDeliveryIds
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TelegramStoreAndChannelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val texts = com.wangzan101.mika.i18n.ChineseTexts()

    private lateinit var server: MockWebServer
    private lateinit var store: TelegramStore
    private lateinit var channel: TelegramChannel

    private val passThroughCipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray): ByteArray = plain
        override fun decrypt(cipher: ByteArray): ByteArray = cipher
    }

    private val testAccount = TelegramAccount(
        botToken = "123456:ABCdefGHIjklMNOpqrsTUVwxyz",
        botId = 123456L,
        botUsername = "mika_test_bot",
        botName = "Mika",
        ownerUserId = 777L,
        ownerChatId = 777L,
        ownerUsername = "owner",
        ownerDisplayName = "Owner",
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = TelegramStore(tmp.newFolder("tg"), passThroughCipher)
        val api = TelegramApi(OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))
        channel = TelegramChannel(store, api, log = {})
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `unlock grant fails closed across rebind and disable`() {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val peer = store.messagePeer(testAccount)!!
        assertFalse(store.canUnlock(peer))

        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(peer))

        // Disabling receiving immediately revokes unlock permission
        store.setEnabled(false)
        assertFalse(store.canUnlock(peer))

        // Re-binding a different owner revokes unlock grant
        store.setEnabled(true)
        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(peer))
        store.saveAccount(testAccount.copy(ownerUserId = 888L, ownerChatId = 888L))
        assertFalse(store.canUnlock(peer))
    }

    @Test
    fun `channel accepts private owner messages and ignores strangers and groups`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)

        val received = mutableListOf<ChannelInput.Text>()
        val reg = channel.start(object : ChannelInputSink {
            override suspend fun receive(input: ChannelInput) {
                if (input is ChannelInput.Text) received += input
            }
        })

        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "result": [
                        {"update_id": 10, "message": {"message_id": 1, "from": {"id": 999, "is_bot": false}, "chat": {"id": 999, "type": "private"}, "text": "stranger"}},
                        {"update_id": 11, "message": {"message_id": 2, "from": {"id": 777, "is_bot": false}, "chat": {"id": -100, "type": "group"}, "text": "group msg"}},
                        {"update_id": 12, "message": {"message_id": 3, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "text": "/start PAIR123"}},
                        {"update_id": 13, "message": {"message_id": 4, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "text": "check my schedule"}}
                    ]
                }""",
            ),
        )

        channel.pollOnce()
        assertEquals(1, received.size)
        assertEquals("check my schedule", received[0].text)
        assertEquals(14L, store.offset())

        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"message_id":5,"chat":{"id":777,"type":"private"}}}"""))
        val outcome = channel.send(received[0].peer, Delivery.Result("r1", received[0].peer.threadId, "All clear"))
        assertEquals(SendOutcome.Delivered, outcome)
        reg.close()
    }

    @Test
    fun `owner's voice and file get one unsupported notice while strangers stay ignored`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val received = mutableListOf<ChannelInput>()
        val notices = mutableListOf<Delivery.Notice>()
        val api = TelegramApi(OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))
        val channel = TelegramChannel(store, api, log = {}, reportImageFailure = { _, n -> notices += n })
        val reg = channel.start(ChannelInputSink { received += it })
        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "result": [
                        {"update_id": 20, "message": {"message_id": 1, "from": {"id": 999, "is_bot": false}, "chat": {"id": 999, "type": "private"}, "voice": {"file_id": "v0"}}},
                        {"update_id": 21, "message": {"message_id": 2, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "voice": {"file_id": "v1"}}},
                        {"update_id": 22, "message": {"message_id": 3, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "caption": "summarize", "document": {"file_id": "d1", "mime_type": "application/pdf"}}}
                    ]
                }""",
            ),
        )
        channel.pollOnce()
        assertTrue(received.isEmpty())
        assertEquals(listOf("这类消息暂不支持，请发文字或图片。", "这类消息暂不支持，请发文字或图片。"), notices.map { it.text })
        assertTrue(store.pending().isEmpty())
        reg.close()
    }

    @Test
    fun `result and ask go out as new messages and delete their own run's placeholder`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val peer = store.messagePeer(testAccount)!!
        fun sent(id: Int) = MockResponse().setBody("""{"ok":true,"result":{"message_id":$id,"chat":{"id":777,"type":"private"}}}""")

        // 同一对话里两件任务先后登记,各有一条占位
        server.enqueue(sent(101)); server.enqueue(sent(102))
        channel.send(peer, Delivery.Notice(RunDeliveryIds.accepted("run-1"), peer.threadId, "Mika is thinking…"))
        channel.send(peer, Delivery.Notice(RunDeliveryIds.accepted("run-2"), peer.threadId, "Mika is thinking…"))
        server.takeRequest(); server.takeRequest()

        // 第一件的结果:新发一条,再删第一件自己的占位(101),不是后登记的 102
        server.enqueue(sent(103)); server.enqueue(MockResponse().setBody("""{"ok":true,"result":true}"""))
        assertEquals(SendOutcome.Delivered, channel.send(peer, Delivery.Result(RunDeliveryIds.result("run-1"), peer.threadId, "Done!")))
        val result = server.takeRequest()
        assertTrue(result.path!!.endsWith("/sendMessage"))
        assertTrue(result.body.readUtf8().contains("Done!"))
        val delete = server.takeRequest()
        assertTrue(delete.path!!.endsWith("/deleteMessage"))
        assertTrue(delete.body.readUtf8().contains("\"message_id\":101"))

        // 第二件的提问同样新发,删 102;删不掉也算送达
        server.enqueue(sent(104))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"ok":false,"error_code":400,"description":"message can't be deleted"}"""))
        assertEquals(SendOutcome.Delivered, channel.send(peer,
            Delivery.Ask(RunDeliveryIds.ask("run-2", "a1"), peer.threadId, "ask-1", Delivery.Ask.Kind.Input, "Which one?")))
        assertTrue(server.takeRequest().path!!.endsWith("/sendMessage"))
        val askDelete = server.takeRequest()
        assertTrue(askDelete.path!!.endsWith("/deleteMessage"))
        assertTrue(askDelete.body.readUtf8().contains("\"message_id\":102"))

        // 占位已取走:同一任务之后的结果只新发,不再删
        server.enqueue(sent(105))
        channel.send(peer, Delivery.Result(RunDeliveryIds.result("run-2"), peer.threadId, "Final"))
        assertTrue(server.takeRequest().path!!.endsWith("/sendMessage"))
        assertEquals(7, server.requestCount)
    }
}
