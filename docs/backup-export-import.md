# 备份与数据（设置 › 备份与数据）

把全部数据导出成一个普通 ZIP 文件，或从这样的文件恢复。ZIP 有意不加密：它就是一个交给新安装的普通文件。

## 为什么需要备份

密钥类数据用 AndroidKeyStore 的密钥做 AES-GCM 加密，卸载会让这些密钥失效，所以原样拷文件到签名不同的新安装上读不出来。这个 App 关掉了 Android 自动备份，没 root 的手机也拿不到私有数据目录。导出只能在旧安装还在的时候做：只有它手里的 KeyStore 密钥能解开数据。

## 做了什么

`BackupEngine` 遍历 App 的 files 目录和 SharedPreferences，用各自的 KeyStore 密钥解开每个加密文件，把明文和一份 `manifest.json`（备份格式版本 1）打进一个 ZIP。导入先校验整个 ZIP（清单、版本、条目列表、路径），再用新安装的 KeyStore 密钥把每个密钥类数据重新加密。

## 备份里有什么

files 目录和 SharedPreferences 里除下面列出的目录以外的全部内容，包括：

- 服务商和模型密钥、聊天、人格、技能、记忆、工作流、保存的清单、任务运行记录（不含截图）、主动服务数据、定时计划。
- 小应用及其数据（导出前先把每个小应用的数据库写回磁盘）。
- 绑定的渠道账号：微信、Telegram、Discord、Slack。
- 连接用的凭据：电脑连 Mika MCP 服务用的 token、中转配对、MCP 服务器的凭据、网络代理和容器代理设置。
- 设备解锁凭据（设过的话，Mika 用来解锁手机的 PIN 或密码）和项目环境变量。
- 设置，包括联网搜索/网页读取的密钥、语音账号、通话记录和通话设置、短信登录授权、设备目录设置和 App 语言。

以上内容在 ZIP 里都是明文。

## 备份里没有什么

- 体积大或只对这台手机有意义、有意不备份的目录（`BackupEngine.excludedDirs`；导入时新安装上的这些目录也原样保留）：
  - `sandbox`：沙箱工作区；
  - `library-attachments`：文件库附件；
  - `voice-models`：离线语音包（恢复后重新下载）；
  - `call-recordings`：通话录音；
  - `runs/*/screens`：每次任务运行存下的截图（运行记录本身会备份）；
  - `personal/replays`：个人模式对话的回放画面。
- 无线调试配对（不在 files 目录里；导入后重新配对）和无障碍服务开关（到 Android 设置里重新打开）。
- 缓存和 WebView 数据（Cookie、网站存储）：它们不在 files 目录里。

解不开的服务商密钥或加密的偏好值会被跳过（在清单里记成 `skippedProviderKeys` / `skippedPrefs`），导出照常完成，页面会说跳过了几项。其他加密文件解不开时整次导出失败。

## 限制

- **128 MB 上限。** 导出的数据超过 128 MB 时报错停止；导入也拒绝内容超过 128 MB 的 ZIP（写入任何东西之前要把整个备份读进内存校验）。
- **拒绝更新版本的备份。** 比当前安装更新的 Mika 导出的备份不导入，页面提示先升级 Mika。格式版本不认识的备份也拒绝。
- **全部替换。** 这台安装上已有聊天或服务商时，导入要确认「全部替换」；备份里没有的文件会被删掉（上面不备份的目录除外）。

ZIP 里所有密钥都是明文。页面提醒用户妥善保管、不要分享、导入后删除。不会上传到任何地方。

## 导入之后

服务商、聊天和记忆在启动时读一次并缓存在内存里，所以恢复的数据要重启后才生效。导入对话框提供关闭 App 的按钮；用户重新打开 App、重新配对无线调试、重新打开无障碍服务。

## 代码

- `app/src/main/java/com/wangzan101/mika/backup/BackupEngine.kt`：ZIP 引擎、不备份的目录、加密文件登记、大小上限和清单。纯 JVM，不用 Android API，单测用假的 `KeyCipher` 跑。
- `app/src/main/java/com/wangzan101/mika/backup/BackupPrefs.kt`：以 base64 密文存的 SharedPreferences 值，以及导出时解密、导入时重新加密的 XML 转换。
- `app/src/main/java/com/wangzan101/mika/backup/ui/BackupScreen.kt`：设置页（经系统文件选择器导出；已有数据时导入要确认「全部替换」）。
- `app/src/test/java/com/wangzan101/mika/backup/BackupEngineTest.kt`：两把不同密钥的往返、损坏的 ZIP、未来的格式版本、覆盖已有数据导入。
