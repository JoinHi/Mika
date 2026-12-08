package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.RunOrigin

/**
 * 任务来源 → 能拿到哪些能力,只在这一处定义。[RunToolStage] 装工具时查这张表,
 * 再叠加和来源无关的本次条件(条件检查、只读、有没有人在、功能开关、用户原话)。
 *
 * | 来源    | 付款必问 | 子代理 | 自身端口 | 设备导入 | 短信登录 | 建定时 | 管定时 | 通知原文 | 推机主渠道 |
 * |---------|---------|-------|---------|---------|---------|-------|-------|---------|-----------|
 * | Ui      |         | ✓     | ✓       | ✓       | ✓       | ✓     | ✓     | ✓       | ✓         |
 * | Channel |         |       |         |         |         | ✓     | ✓     |         |           |
 * | Trigger |         |       |         |         |         |       |       |         |           |
 * | Mcp     | ✓       | ✓     |         |         |         |       |       |         |           |
 * | Child   |         |       |         |         |         |       |       |         |           |
 */
data class OriginCapabilities(
    /** 不管「自主模式」开没开,付款照样先问。 */
    val alwaysAskPayments: Boolean = false,
    /** spawn_agent 子代理。 */
    val childAgents: Boolean = false,
    /** 看/操作 Mika 自己的界面。 */
    val selfPort: Boolean = false,
    /** 从设备文件、授权文件夹导入工作区(相册导入不看来源)。 */
    val deviceImports: Boolean = false,
    /** 读验证码短信完成登录。 */
    val smsLogin: Boolean = false,
    /** 建定时计划;渠道来源记下渠道,到点结果发回。 */
    val schedule: Boolean = false,
    /** 列出、暂停、删除定时计划。 */
    val scheduleAdmin: Boolean = false,
    /** 主动能力攒下的通知原文与归纳。 */
    val notices: Boolean = false,
    /** channel_send_owner:把结果推到机主的消息渠道。 */
    val channelOwner: Boolean = false,
) {
    companion object {
        fun of(origin: RunOrigin): OriginCapabilities = when (origin) {
            RunOrigin.Ui -> OriginCapabilities(childAgents = true, selfPort = true, deviceImports = true,
                smsLogin = true, schedule = true, scheduleAdmin = true, notices = true, channelOwner = true)
            RunOrigin.Channel -> OriginCapabilities(schedule = true, scheduleAdmin = true)
            RunOrigin.Mcp -> OriginCapabilities(alwaysAskPayments = true, childAgents = true)
            RunOrigin.Trigger, RunOrigin.Child -> OriginCapabilities()
        }
    }
}
