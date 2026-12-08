package com.wangzan101.mika.core.cap.channel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 显式「发我微信」意图闸门:中英两套模式都命中,否定句排除,长句不按字数窗口截断。 */
class ChannelOwnerRequestTest {
    @Test fun chineseExplicitSendMatches() {
        assertTrue(explicitOwnerChannelRequest("把今天的新闻摘要发到我的微信"))
        assertTrue(explicitOwnerChannelRequest("查一下快递进度,结果发我微信"))
    }

    @Test fun englishExplicitSendMatches() {
        assertTrue(explicitOwnerChannelRequest("summarize my emails and send the result to my WeChat"))
    }

    @Test fun longSentenceStillMatches() {
        assertTrue(explicitOwnerChannelRequest("把结果发到我的微信,顺便订个闹钟明早八点提醒我带上伞出门"))
    }

    @Test fun negatedRequestsDoNotMatch() {
        assertFalse(explicitOwnerChannelRequest("不要把结果推送到我的微信"))
        assertFalse(explicitOwnerChannelRequest("don't send anything to my wechat"))
    }

    @Test fun readingWechatIsNotSending() {
        assertFalse(explicitOwnerChannelRequest("帮我看看微信里有什么新消息"))
    }

    @Test fun unrelatedGoalDoesNotMatch() {
        assertFalse(explicitOwnerChannelRequest("今天天气怎么样"))
    }

    @Test fun everyBoundChannelNameCounts() {
        assertTrue(explicitOwnerChannelRequest("把结果发到我的 Telegram"))
        assertTrue(explicitOwnerChannelRequest("整理完推送到我的Slack"))
        assertTrue(explicitOwnerChannelRequest("send the summary to my Discord"))
        assertFalse(explicitOwnerChannelRequest("打开 Slack 看看有没有新消息"))
    }
}
