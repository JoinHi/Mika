# AI 电话与语音通话

从 [architecture.md](architecture.md) 第 19 节拆出,按代码现状写,带类名和文件路径。

两件事共用前台和「听 → 想 → 说」的语音链路,但对面不同:语音通话是用户本人在 App 里和 Mika 说话;AI 电话是 Mika 替用户接打真实电话,对面是第三方。

- **语音通话**(`app/voicecall/`):`VoiceCallSession` 编排一次通话(音频焦点、开麦、播放、插话打断),`VoiceCallService` 是麦克风型前台服务,同一时刻只托管一通。通话里模型调的是前台工具,经 `VoiceDeskBridge` 交给前台:派单马上回结果,任务在后台跑,通话不等;前台的汇报排在当前这句后面说,用户插话只打断正在说的话,不碰后台任务。
- **两种通话方式**:标准(`app/voice/cascade/`,`CascadeEngine` 按语音目录的选择拼出识别、聊天、合成三段;手机自带识别听不到通话音频,所以只用服务商的识别模型)和实时(`CallRealtimeProvider`,服务商的实时语音会话)。
- **AI 电话的入口**(`core/calls/PhoneCallsCapability.kt`):任务里的 `phone_call_state`、`phone_call_dial`、`phone_call_answer`、`phone_call_hangup`、`phone_call_takeover`;只拨用户明确要求的号码,结果不明时先查状态、不重拨。安卓实现是 `app/calls/AndroidPhoneCallPort.kt`。
- **通话运行时**(`app/calls/CallRuntime.kt`):同一时刻只有一次 AI 通话;运营商通话本身仍归系统拨号器,Mika 经 `MikaInCallService` 拿通话状态和音频。来电待命是前台服务 `CallStandbyService`,开了自动接听时接起来电。
- **通话音频被占**(`app/calls/CallAudioConflicts.kt`):手机自带的通话自动录音、AI 通话助手会先占住通话音频(安卓同一时刻一般只让一方录通话),Mika 只通一个方向,自己又读不到是谁占着。
  所以只提示用户关掉:「手机通话音频」页常驻一句;通话记录疑似单向(音频桥中途断了记成 `CallRecord.audioFailed`,或 `audioReport` 里 Mika 说了话却没检测到对方说话、Mika 的声音电话一个字节没收)时在结果下面说一句;`mika_call_state` 在音频还没确认时多带一条提示(字段 audio_conflict_hint)。
  按 `Build.MANUFACTURER`/`BRAND` 认出小米、红米、POCO 时再点名系统电话里的「通话录音」自动录音和「小爱通话」,认不出的只给通用说法。
- **电话里的前台**(`app/calls/PhoneDesk.kt`):只有 `ask_owner`(请示主人),没有派活、取消和查询;问题写进这通电话所属的对话,同时发一条能直接回复的通知(`OwnerQuestions`),先到的回答算数。主人的回复和任务状态只交给模型转述,不原样念给对方。
- **设置与记录**:「AI 接打电话」的页面在 `app/calls/ui/`(号码规则、通话说明、声音、录音);通话记录和可选的录音只存在本机(`CallHistory`、`CallRecorder`)。
- **给用户看的电话提示**(`app/calls/CallMsg.kt`):反馈、失败和结束原因都是码加参数(`CallText`),界面按码取当前语言;通话记录里存的就是这个结构,不存某种语言的文案。
  `CallMsg` 每一项带中文原文(交给模型的工具结果、日志用它,也给只存了中文原文的旧记录认码)和界面资源;项名存进通话记录,不改名,新说法加新的一项。

## 通话结束后的摘要与跟进草稿

`CallRuntime.summarizeCall`（`app/calls/CallRuntime.kt`） 沿用通话摘要开关与发送前授权检查，在结束后的摘要请求中由 `CallSummaryGenerator` 同时生成结构化摘要及可空的 `CallSummary.followUpDraft`。
不增加额外模型请求；草稿最多保存 600 个字符。
缺少或格式不正确的可选草稿不影响其余摘要，旧记录默认没有草稿。
`CallHistory.saveFollowUpDraft` 通过既有互斥锁、加密文件与写成功后发布的路径保存编辑，不覆盖转写、待办或处理状态，不复活已删除记录。
`app/calls/ui/CallFollowUpDraft.kt` 仅提供编辑、保存、复制，保存失败保留编辑内容；没有联系人查找或发送能力。

## 来电待命的恢复

来电待命是一个前台服务（`app/calls/CallStandbyService.kt`）。主人在电话页点「开始待命」后，授权存进 `CallSettings`，重启、进程被回收后都还在。之后系统有两条路把它重新拉起，只恢复来电待命，从不重放外拨：

- **看得见时**：Mika 在前台、可交互时，`CallRuntime` 的恢复门重新请求待命。
- **周期检查**：`CallStandbyRecoveryJob` 是一个持久化的 JobScheduler 周期任务（约 15 分钟，系统可能推迟），开机后照样在，用来兜住系统没有重启粘性服务的情况。授权在时任务就一直排着；电池优化豁免（安卓 12 起才需要）、后台限制和通知权限都在每次运行时才查，所以权限收回时只是这次不启动，权限一回来下一次检查就重新待命，不用打开 App。

两条路走同一条规则 `CallStandbyPolicy.mayRequestIncomingStandby`（`StandbyTrigger.Visible` / `Scheduled`）：授权、自动接听就绪、通知可用，并且没有配置中、启动中、已在待命、通话或外拨工作、锁屏拨号、未接管的托管通话；只是系统允许启动的条件不同（前台可交互 / 允许任务启动前台服务）。

明确停止就是在 App 里关掉待命、自动接听或 AI 电话（撤销授权、取消任务），或者「完全退出」（`MikaQuit`：退出标记让 `hasAuthorizedIncomingStandby` 为假并取消任务，重新打开 Mika 后按存下的授权重新排上）。在最近任务里划掉不算停止；系统设置里的强行停止由系统自己取消任务和粘性重启。

待命受阻时通知点开电话页已有的待命检查页（`MainActivity.EXTRA_OPEN_CALL_STANDBY`，一次性请求，检查页打开后清掉），不另设状态。
