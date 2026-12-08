package com.wangzan101.mika.core.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelTextTest {

    @Test fun splitPrefersParagraphThenSentenceAndStaysWithinLimit() {
        val p1 = "a".repeat(120)
        val p2 = "b".repeat(120)
        assertEquals(listOf(p1, p2), ChannelText.split("$p1\n\n$p2", maxLen = 200))

        // 没有换行时切在句末标点后,而不是硬切在句子中间。
        val text = "第一句话说完了。".repeat(20) + "最后一句"
        val chunks = ChannelText.split(text, maxLen = 50)
        assertTrue(chunks.all { it.length <= 50 })
        assertTrue(chunks.dropLast(1).all { it.endsWith("。") })
        assertEquals(text, chunks.joinToString(""))

        val english = "This is one sentence. ".repeat(10).trim()
        assertTrue(ChannelText.split(english, maxLen = 60).dropLast(1).all { it.endsWith(".") })
    }

    @Test fun hardCutKeepsSurrogatePairTogether() {
        val text = "中".repeat(1999) + "😀" + "文"
        assertEquals(listOf("中".repeat(1999), "😀文"), ChannelText.split(text, maxLen = 2000))
        assertEquals(emptyList<String>(), ChannelText.split("  ", maxLen = 2000))
    }

    @Test fun markdownIsConvertedPerChannel() {
        val md = "## 标题\n**粗体** 和 *斜体*,~~删掉~~,见 [文档](https://x.dev/a?b=1&c=2)\n- 第一项\n> 引用\n`a*b*c`\n```kotlin\nval x = 1 < 2\n```"

        assertEquals(md, ChannelText.format(md, ChannelMarkup.Markdown))

        assertEquals(
            "*标题*\n*粗体* 和 _斜体_,~删掉~,见 <https://x.dev/a?b=1&amp;c=2|文档>\n• 第一项\n> 引用\n`a*b*c`\n```val x = 1 &lt; 2```",
            ChannelText.format(md, ChannelMarkup.SlackMrkdwn),
        )

        assertEquals(
            "标题\n粗体 和 斜体,删掉,见 文档 (https://x.dev/a?b=1&c=2)\n• 第一项\n引用\na*b*c\nval x = 1 < 2",
            ChannelText.format(md, ChannelMarkup.Plain),
        )
    }

    @Test fun snakeCaseAndBareAsterisksAreLeftAlone() {
        val text = "run my_tool_name with 2 * 3 * 4"
        assertEquals(text, ChannelText.format(text, ChannelMarkup.Plain))
        assertEquals(text, ChannelText.format(text, ChannelMarkup.SlackMrkdwn))
    }
}
