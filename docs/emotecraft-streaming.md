# Emotecraft 流式传输调研

调研日期为 2026-12-12。范围是 Minecraft 26.3 上本仓库锁定的 Emotecraft `3.5.0-b.build.179`（Modrinth `TYkuVa5C`）。Gradle 缓存 JAR 的 SHA-1 为 `286a800d23d7f00898146974aa914c5175b66de7`，与发行记录一致。协议关键行为以该 JAR 的 `javap -p -c` 为准。上游发行源码固定到提交 `72a445e`。证据覆盖发行包字节码和工作区源码，联机传输、延迟和代理兼容性待实测。[依赖声明](../build.gradle#L28-L33) · [发行记录](https://api.modrinth.com/v2/version/TYkuVa5C) · [上游参考提交](https://github.com/KosmX/emotes/commit/72a445eda99b94cec288517e44e71c49f00007f9)

## `STREAM` 在网络上发送什么

1. **发送端。** `ClientEmoteAPI.playEmote(animation, tick)` 进入 `ClientEmotePlay`，以 `Animation` 和起播 tick 构造 `PacketTask.STREAM`，并启动本地动作。`NetData.prepareAndValidate()` 要求 `STREAM` 带动画。包头包含协议版本、任务和子段计数，子段有独立的 ID、版本和字节长度。[ClientEmotePlay](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/main/network/ClientEmotePlay.java) · [NetData](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/objects/NetData.java) · [EmotePacket](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/EmotePacket.java)
2. **音频子段。** `SongPacket` v3 从动画的 `sound` 扩展数据取出 `OpusSound`，将 pre-skip、增益、尾部裁剪、循环点以及全部 Opus 包的长度和字节写进同一子段。接收端读完整段后构造 `OpusSound`。Opus 帧存在于一个 Emotecraft 消息内，协议没有用于追加帧的会话、序号或增量解码入口。[SongPacket](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/objects/SongPacket.java)
3. **服务器中继。** 服务器根据连接身份确定发送者，校验后登记动作和服务器收包时间，再把动作发给跟踪发送者的玩家。开启服务端状态跟踪时，中途进入跟踪范围的接收者会收到当前动作和计算出的当前 tick。音频随重发的完整动作发送，并受该接收者的协议版本和大小预算约束。首次中继传递请求中的起播 tick。中途进入时，服务器用自收包起的经过时间除以 50 ms 计算重发 tick，所以通过非零 tick 起播或跳转后，新跟踪者可能从更早的位置开始。普通播放走 `emotecraft:emote`，其中任务码为 `STREAM`。Fabric 还注册了另一个 `emotecraft:stream` channel，build 179 的服务端 play handler 收到它会断开该客户端，客户端 handler 只记录日志。[ClientNetwork](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/arch/network/client/ClientNetwork.java) · [McServerEmotePlay](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/arch/network/server/McServerEmotePlay.java) · [AbstractServerEmotePlay](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesServer/src/main/java/io/github/kosmx/emotes/server/network/AbstractServerEmotePlay.java) · [ServerNetworkInstance](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesServer/src/main/java/io/github/kosmx/emotes/server/network/instance/ServerNetworkInstance.java)
4. **接收端播放。** `EmotePlayer` 用动画时间（秒）乘以 `48000` 算采样位置。`EmoteSoundInstance.stream()` 等 `OpusSound.decoded(...)` 得到整段 PCM，再创建 `PcmAudioStream` 供本地声音引擎按需读取。解码期间动画仍有机会前进，起播按当前采样位置定位。声音随动作状态管理。[EmotePlayer](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/main/emotePlay/EmotePlayer.java) · [EmoteSoundInstance](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/main/emotePlay/instances/EmoteSoundInstance.java)

整个生命周期可概括为 `整段编码 → 带音频的动作包 → 服务端中继 → 整段解码 → 本地 PCM 分块播放`。

## 大小和时钟约束

- 发行包 `CommonData.MAX_PACKET_SIZE` 是 `1,048,576 B`。`SongPacket` 是可选子段，超预算时序列化器可退回其写入并标记跳过，接收者可能只收到动作。普通 Minecraft 客户端预留 16 B，给 Emotecraft 内层消息的预算是 1,048,560 B。Fabric 已为该 channel 注册专用 codec，Minecraft 26.3 的 32,767 B C2S 限制属于未知 payload 的回退 codec。代理路径还要独立确认。[ClientNetwork](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/arch/network/client/ClientNetwork.java) · [Fabric payload 注册](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/fabric/java/io/github/kosmx/emotes/fabric/network/PayloadTypeRegistator.java) · [EmotePacket](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/EmotePacket.java)
- 发行包 `OpusSound` 校验最多 `28,800,000` 个 48 kHz 采样（600 秒），并将平均码率上限取 `96,000 bit/s` 和大小预算折算值中的较小者。假设按 96 kb/s 计算，1 MiB 只装得下约 87 秒纯音频字节，动作和子段开销会进一步减少容量。十分钟是采样数上限，长音频需要降低码率。[OpusSound](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/emotesAPI/src/main/java/io/github/kosmx/emotes/common/opus/OpusSound.java)
- 本仓库另设 `.opus` 文件上限 `1,024,000 B`（1000 KiB）。`MusicTracks.checkedAnimation()` 用默认版本实际序列化 C2S 和 S2C 两个方向，有任一子段被跳过或总长超限就拒绝。该检查覆盖本地构造，服务器对每个接收者的实际协商结果仍需联机核对。[MusicTracks](../src/main/java/dev/emotecraftmusic/MusicTracks.java#L111-L149)
- 上游的中途同步以 tick 指定起播偏移，本仓库合成动作的帧数按每 tick `2400` 个采样计算。`playEmote()` 成功与接收端开始出声是两个不同事件，现有路径没有音频就绪回执。[MusicTracks](../src/main/java/dev/emotecraftmusic/MusicTracks.java#L153-L175) · [ClientEmotePlay](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/main/network/ClientEmotePlay.java)

Online Emotes 客户端 WebSocket 路径将完整的 Emotecraft 消息装入一个 `EMOTE` 帧，内层预算为 2,097,150 B（2 MiB 减 2 B 帧头）。`OpusSound` 仍使用自己的大小和时长限制。客户端在主通道不可用或子版本过旧时选择代理，该逻辑未将音频子段因大小跳过作为代理触发条件。托管中继的实际限制待实测。[OnlineNetworkInstance](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/arch/online/OnlineNetworkInstance.java) · [ClientPacketManager](https://github.com/KosmX/emotes/blob/72a445eda99b94cec288517e44e71c49f00007f9/minecraft/src/main/java/io/github/kosmx/emotes/main/network/ClientPacketManager.java)

## 仓库现状

| 功能 | 实际处理 |
| --- | --- |
| 音乐 | URL 音源下载到临时文件。转码路径生成 48 kHz 单声道 Opus，再拟合文件与包预算。`PreparedMusic` 预解码并保留 PCM，供发送端起播和跳转。远端仍通过 Emotecraft 接收整段。[AudioSources](../src/main/java/dev/emotecraftmusic/AudioSources.java#L173) · [PreparedMusic](../src/main/java/dev/emotecraftmusic/PreparedMusic.java#L13) · [MusicMod](../src/main/java/dev/emotecraftmusic/MusicMod.java#L708) |
| 按键语音 | 录音最多 10 秒，采集 16 kHz PCM，松键后交给后台工作线程编码，再播放携带该音频的动作。录音期间没有向听众发送帧。[VoiceAudio](../src/main/java/dev/emotecraftmusic/VoiceAudio.java#L23) · [VoiceEmote](../src/main/java/dev/emotecraftmusic/VoiceEmote.java#L14) · [VoiceChat](../src/main/java/dev/emotecraftmusic/VoiceChat.java#L110) |
| SSTV | 远端从动作拿到整段音频并等待解码。数字模式可逐条交付已校验的图像条带，界面再按动作的播放采样位置推进。显影的渐进性来自本地解码和展示。[SstvTransfer](../src/main/java/dev/emotecraftmusic/SstvTransfer.java#L451) |

## 边传边播的实现边界

| 要解决的问题 | 对应的传输设计 |
| --- | --- |
| 整首音乐超过单包限制 | 在客户端和服务器增加分块传输、流 ID、偏移和有界缓存。若目标仅是传大文件，可先完整重组，再沿用当前解码。若需要缩短首播等待，接收端要能够用已到达的部分连续解码和供声。 |
| 长音乐边收边播 | 增加 `Start`、`Data`、`Stop` 消息，用媒体采样序号和起播时间维护接收缓冲。支持跳转时用流世代或新 ID 隔离旧数据。服务端给中途进入者发送时间锚点和从可解码位置开始的数据。 |
| 按住说、对方立刻听 | 需要持久 Opus 编码器与每路接收解码器，可先以 20 ms 为帧长做原型并实测缓冲。跨 Fabric 连接时要测可靠有序传输在延迟和突发拥塞下的积压，只保留有界待播数据。 |

现有 Mod 的 entrypoint 是客户端，若走 Fabric 自定义 payload，服务端也要注册收发类型并实现中继，客户端要接入独立的 Opus 帧解码与 PCM 播放。在只安装现有 Emotecraft 的听众上，已验证的兼容路径仍是完整的动作与音频子段。与代码相关的入口见 [fabric.mod.json](../src/main/resources/fabric.mod.json#L9-L10) · [Fabric Networking](https://docs.fabricmc.net/develop/networking) · [RFC 6716 §2.1.4](https://www.rfc-editor.org/rfc/rfc6716.html#section-2.1.4)。

联机验证可用一台 Fabric 服务端和两个客户端，分别记录发送请求、服务端收包、接收端收到数据、PCM 就绪和实际出声时间。用近上限曲目确认双向大小与音频子段保留情况，再测试中途进入跟踪范围、离开后重进、停止和跳转。实时原型另外测 RTT 与突发延迟下的首播、欠载次数、队列峰值和丢弃过期数据后的恢复时间。
