# 耳诵内置 A/B 语音

A = zho-CHN-l02（模型版本码 312500900）；B = zho-CHN-g02（模型版本码 312500000）。
使用已在真机验证的三星 3.5.02.46 引擎、ARM64 原生库和原始模型。
代码仓库只保存兼容层和设置功能，原生库、模型、密钥均被 Git 忽略。

## 本地构建

准备三个已验证的原始 APK 后执行（脚本会校验 SHA-256）：

```sh
python3 tools/prepare_samsung_tts.py /path/SamsungTTS.apk /path/SamsungTTSVoice_zh_CN_l02.apk /path/SamsungTTSVoice_zh_CN_g02.apk
JAVA_HOME=/path/to/jdk17 ./gradlew :app:assembleRelease :app:testDebugUnitTest
```

还需要常规 Android SDK local.properties，以及本地 release 签名配置。构建前会检查语音资源是否完整。当前包只支持 ARM64。

## 实现约定

- 独立的 :samsung_tts 进程通过标准 TextToSpeechService 接收请求；通知监听与队列仍在主进程。无需测试 App、网络、root 或系统签名。
- 音色、语速（0.5–2.0）、音高（0.5–1.5）和音量（0–100%）保存在耳诵配置中，下一条播报生效；导入导出包含这些设置。
- 音色由客户端按每次请求指定，避免跨进程 SharedPreferences 缓存。Native 接收的文件描述符需要 detachFd，不能与 ParcelFileDescriptor 重复关闭。
- 试听走同一播报队列，遵守通话和蓝牙播放限制；试听允许在解锁及总开关关闭时使用。退出设置或停止试听仅移除该页面的试听，保留真实通知。
- 超时按语速调整；断开耳机、停止及过期回调隔离沿用既有实现。日志只记录参数和长度，不记录通知正文。
- 从旧测试引擎 com.example.samsungttsprobe 自动迁移到内置引擎；用户明确选中的其他引擎保留。

三星原生库和语音模型不是本项目原创开源代码；此目录不授予其再分发许可。
