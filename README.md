# 耳诵（NotificationReader2）

一个面向 Android 的通知朗读应用。用户选择需要播报的应用后，系统收到通知时，应用会在本地解析通知内容，并通过 Android Text-to-Speech（TTS）朗读出来。

## 功能

- 监听系统通知，并朗读应用名、通知标题和正文。
- 支持“详细内容”和“新消息提醒”两种播报方式。
- 可按应用单独开启或关闭朗读，设置全天或指定播报时段（支持跨午夜）。
- 新版仪表盘展示通知授权、TTS 和音频状态，应用管理支持搜索、通知次数统计及清空历史名单。
- 支持 JSON 配置导入/导出。
- 支持蓝牙耳机模式和系统默认音频输出模式。
- 可设置仅在锁屏或息屏时播报。
- 通话期间自动暂停或跳过播报。
- 支持耳机/媒体暂停控制，停止当前语音并清空排队内容。
- 从通知的消息快照提取新增消息，详细内容按顺序排队；只有“新消息提醒”合并待播提醒。
- 内置三星中文 A/B 音色，可在“语音设置”切换音色、调整语速、音高和播报音量，并试听。
- 支持选择系统中其他可用的 TTS 引擎。

## 工作流程

```text
系统通知
  -> NotificationTtsListenerService
  -> 读取用户的应用和播放设置
  -> 解析通知文本并去重
  -> TtsForegroundService 排队
  -> Android TextToSpeech 播放
```

## 环境要求

- Android 10（API 29）或更高版本，ARM64 设备
- Android Studio / JDK 17
- 编译 SDK 34
- 已内置中文 TTS 引擎和 A/B 语音数据，无需额外安装语音 App

## 构建

```bash
git clone --branch main-worktree-samsung-tts-integrated https://github.com/xixilalaha/ersong.git
cd ersong

# 通过 local.properties 的 sdk.dir 或 ANDROID_HOME 配置 Android SDK 路径

# 运行单元测试
./gradlew :app:testDebugUnitTest

# 构建 Debug APK
./gradlew :app:assembleDebug
```

本分支已直接包含三星引擎及 A/B 音色资源（约 166 MiB），无需另行下载或提取语音数据。资源版本和校验方式见 [三星语音构建说明](tools/README-samsung-tts.md)。

生成的 Debug APK 位于：

```text
app/build/outputs/apk/debug/app-debug.apk
```

Release 签名配置不包含在仓库中。需要签名构建时，请在本地准备 `keystore.properties` 和密钥库文件；这些文件已被 `.gitignore` 排除。

## 首次使用

1. 安装并打开应用。
2. 在系统设置中开启“通知使用权”。
3. 打开“语音设置”，选择内置 A/B 音色并试听；如选择外部引擎，需另外准备该引擎的中文语音。
4. 在“管理朗读应用”中选择需要播报的应用。
5. 打开“开启通知播报”，按需要选择蓝牙模式或正常模式。

部分手机的省电策略会限制后台服务。若息屏时无法播报，请在系统设置或厂商手机管家中允许本应用后台活动或自启动。

## 权限说明

| 权限/能力 | 用途 |
| --- | --- |
| 通知使用权 | 读取用户授权范围内的系统通知并转换为语音 |
| `POST_NOTIFICATIONS` | Android 13+ 显示前台服务通知 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | 在后台稳定运行朗读服务 |
| `QUERY_ALL_PACKAGES` | 展示设备上可供用户选择的应用列表 |
| `READ_PHONE_STATE` | 检测通话状态，通话中暂停或跳过播报 |

## 隐私说明

- 本项目没有声明 `INTERNET` 权限，也没有内置服务器、统计 SDK 或网络上传逻辑。
- 通知解析、去重、播报队列和用户开关都在设备本地完成。
- 应用设置会在本地保存开关、播报模式、应用包名和各应用累计收到的通知次数；通知正文不写入 `SharedPreferences`，播报队列和去重信息只在运行期间保存在内存中。
- 开启通知使用权后，应用能够读取授权范围内的通知内容，这是本应用实现朗读功能所必需的。请仅为你信任的应用开启该权限。
- 播报链路日志记录来源包名、快照/新增/排队数量、播放标识及结果，不记录通知正文和标题。

## 项目结构

- `app/src/main/java/com/example/notificationreader2/NotificationTtsListenerService.kt`：接收并解析通知。
- `app/src/main/java/com/example/notificationreader2/TtsForegroundService.kt`：维护后台朗读服务和播放队列。
- `app/src/main/java/com/example/notificationreader2/TtsSpeaker.kt`：封装 Android TTS 引擎。
- `app/src/main/java/com/example/notificationreader2/ReadAloudPrefs.kt`：保存本地开关和应用选择。
- `app/src/main/java/com/example/notificationreader2/SpeechTextNormalizer.kt`：处理孤立数字和符号的播报文本。
- `PROJECT_MAP.md`：更完整的代码导航和模块说明。
- `CHANGELOG.md`：版本更新记录。

## 连续消息与播放恢复

- 优先读取 `MessagingStyle` 的消息数组；缺少该数组时才使用 `TEXT_LINES` 或正文，避免多种表示重复播报。
- 有消息时间时，按通知 key、发送者标识、消息时间、原始正文和重复出现次数去重。新收到的两条“好的”会分别排队。
- 无消息时间的多行通知按前后快照的重叠及重复次数取增量；只有正文的通知用 `postTime` 区分更新。
- 详细消息追加到 FIFO，通知更新不会删除之前待播的消息。长内容按最多 240 个 UTF-16 单元分段，保留顺序并避免拆开代理对。
- 最多保存 256 个待播片段，满时拒绝新增片段并记录 `rejected` 日志，保留已经接收的片段。队列仅保存在内存，进程被杀不能保证补播。
- 蓝牙模式在提交语音前检查耳机连接，并监听输出设备移除和 `AUDIO_BECOMING_NOISY`；断开时取消当前及排队语音。Android TTS 使用系统路由，已连接耳机并不等同于强制指定该耳机，仍需在目标手机验证手动切换输出的行为。
- TTS 初始化每次最多等待 5 秒，最多尝试 3 次；最终失败提示检查中文语音设置并结束服务。播放失败或超时先停止旧语音，再重试当前片段一次；旧播放回调不会影响新播放。
- 耳机暂停、通话、失去音频焦点会停止播报；仅锁屏模式解锁时清理待播内容，已经实际开始的片段播完。

排查漏播时可以查看 `NotifTTS` 和 `NotifTTS_FG` 日志：`snapshot/new` 表示收到的消息快照和新增量，`enqueue/rejected` 表示入队情况，`dequeue/complete` 表示播放提交和完成。日志不保存正文。

## 已知限制

- 应用只能读取通知中由其他应用暴露出来的标题、正文或消息列表，无法读取聊天应用内部数据库。如果系统回调只提供最后一条，无法还原未提供的中间消息。
- 没有消息时间或唯一标识时，无法完美区分相同正文的新消息和旧通知刷新；正文通知刷新可能重复播报，无时间的相同长度消息列表也可能无法识别新消息。
- 不同 Android 厂商的后台限制、TTS 引擎和通知格式存在差异，实际行为可能不同。
- 目前仓库未附带开源许可证文件；如需在公开仓库基础上再分发，请先补充合适的许可证和版权说明。
