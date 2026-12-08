package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.R
import com.wangzan101.mika.channel.ChannelConnectionState
import com.wangzan101.mika.discord.DiscordRuntime
import com.wangzan101.mika.discord.ui.DiscordEntryStatus
import com.wangzan101.mika.slack.SlackRuntime
import com.wangzan101.mika.slack.ui.SlackEntryStatus
import com.wangzan101.mika.telegram.ui.TelegramEntryStatus
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.PageIntro
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import com.wangzan101.mika.wechat.ui.WechatEntryStatus

/**
 * Hub screen grouping all remote messaging channels (WeChat, Telegram, Discord, Slack)
 * with live connection badges and one-tap navigation into each platform's settings.
 */
@Composable
internal fun MessagingChannelsScreen(
    wechatState: ChannelConnectionState,
    wechatBound: Boolean,
    onOpenWechat: () -> Unit,
    telegramState: ChannelConnectionState,
    telegramBound: Boolean,
    onOpenTelegram: () -> Unit,
    discord: DiscordRuntime?,
    onOpenDiscord: () -> Unit,
    slack: SlackRuntime?,
    onOpenSlack: () -> Unit,
    onBack: () -> Unit,
    scrollState: ScrollState = rememberScrollState(),
) {
    PageScaffold(
        stringResource(R.string.messaging_channels_title),
        onBack = onBack,
        scrollState = scrollState,
    ) {
        PageIntro(stringResource(R.string.messaging_channels_intro))

        GroupLabel(stringResource(R.string.messaging_channels_section))
        GroupCard(note = stringResource(R.string.messaging_channels_footer)) {
            ListRow(
                MikaIcons.Chats,
                stringResource(R.string.wechat_title),
                subtitle = stringResource(R.string.messaging_wechat_subtitle),
                first = true,
                onClick = onOpenWechat,
            ) {
                WechatEntryStatus(wechatState, wechatBound)
                RowChevron()
            }
            ListRow(
                MikaIcons.Message,
                stringResource(R.string.telegram_title),
                subtitle = stringResource(R.string.messaging_telegram_subtitle),
                onClick = onOpenTelegram,
            ) {
                TelegramEntryStatus(telegramState, telegramBound)
                RowChevron()
            }
            if (discord != null) {
                ListRow(
                    MikaIcons.Message,
                    stringResource(R.string.discord_title),
                    subtitle = stringResource(R.string.discord_entry_subtitle),
                    onClick = onOpenDiscord,
                ) {
                    Text(
                        DiscordEntryStatus(discord),
                        style = MikaType.Caption,
                        color = MikaTheme.colors.ink3,
                    )
                    RowChevron()
                }
            }
            if (slack != null) {
                ListRow(
                    MikaIcons.Message,
                    stringResource(R.string.slack_title),
                    subtitle = stringResource(R.string.slack_entry_subtitle),
                    onClick = onOpenSlack,
                ) {
                    Text(
                        SlackEntryStatus(slack),
                        style = MikaType.Caption,
                        color = MikaTheme.colors.ink3,
                    )
                    RowChevron()
                }
            }
        }
    }
}

/** Concise live status summary shown on the Settings Home "Messaging channels" row. */
@Composable
internal fun MessagingChannelsSummary(
    wechatState: ChannelConnectionState,
    telegramState: ChannelConnectionState,
    discord: DiscordRuntime?,
    slack: SlackRuntime?,
) {
    val discordState = discord?.state?.collectAsState()?.value
    val slackState = slack?.state?.collectAsState()?.value
    val connectedCount = countConnectedChannels(
        wechatConnected = wechatState is ChannelConnectionState.Connected,
        telegramConnected = telegramState is ChannelConnectionState.Connected,
        discordConnected = discordState is ChannelConnectionState.Connected,
        slackConnected = slackState is ChannelConnectionState.Connected,
    )
    if (connectedCount > 0) {
        Text(
            stringResource(R.string.messaging_channels_connected_count, connectedCount),
            style = MikaType.Caption,
            color = MikaTheme.colors.accent,
        )
    } else {
        Text(
            stringResource(R.string.messaging_channels_none_connected),
            style = MikaType.Caption,
            color = MikaTheme.colors.ink3,
        )
    }
}

internal fun countConnectedChannels(
    wechatConnected: Boolean,
    telegramConnected: Boolean,
    discordConnected: Boolean,
    slackConnected: Boolean,
): Int = listOf(wechatConnected, telegramConnected, discordConnected, slackConnected).count { it }
