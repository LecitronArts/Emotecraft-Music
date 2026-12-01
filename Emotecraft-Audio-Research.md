# Emotecraft API 调研：不播放动作的服务器音效与音乐

调研日期：2026-11-21。审阅的是 `KosmX/emotes` 默认 `dev` 分支提交 [`5a6a957`](https://github.com/KosmX/emotes/commit/5a6a957932e9888875092676035989b903c5e4c5)。该提交的 [`gradle.properties`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/gradle.properties) 标注 Minecraft `26.3`、Emotecraft `version_base=3.5.0`，这是源码基线，不等于已验证的发行版或目标服务器版本。本文仅做源码与文档核对，未编译、联机或试听。

## 结论

在审阅的版本里，Emotecraft 能随表情传输 Opus 音频，但**没有独立于表情状态的公开音频播放 API，也没有可由现有接收端处理的纯音频 `STREAM` 消息**。做正常的服务器音效板，建议将音频从 Emotecraft 解耦：**固定曲库用原版声效事件 + 服务器资源包；确实要支持临时上传本地文件时，另做客户端的音频播放和独立协议。**

## Emotecraft 的 API 和数据流

| 入口或实现 | 实际用途 |
| --- | --- |
| [`ClientEmoteAPI`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/api/events/client/ClientEmoteAPI.java) | `playEmote(Animation[, tick])` 启动表情，`stopEmote()` 停止；返回值不代表服务端已接受。实际的 [`ClientEmotePlay`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/minecraft/src/main/java/io/github/kosmx/emotes/main/network/ClientEmotePlay.java#L27-L39) 构造表情广播包并在本地启动表情。 |
| [`ServerEmoteAPI`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/api/events/server/ServerEmoteAPI.java) | `setPlayerPlayingEmote`、`forcePlayEmote`、`playEmote` 都接收 `Animation`，`null` 表示停止；`getPlayedEmote` 查询状态。服务端 [`AbstractServerEmotePlay`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesServer/src/main/java/io/github/kosmx/emotes/server/network/AbstractServerEmotePlay.java#L29-L132) 处理并同步表情状态。 |
| [`ClientEmoteEvents`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/api/events/client/ClientEmoteEvents.java)、[`ServerEmoteEvents`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/api/events/server/ServerEmoteEvents.java)、[`ClientNetworkEvents`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/api/events/client/ClientNetworkEvents.java) | 表情验证、开始/停止与发包钩子；不是独立的播放入口。 |
| [`EmoteSerializer`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesServer/src/main/java/io/github/kosmx/emotes/server/serializer/EmoteSerializer.java#L76-L103) → [`SongPacket`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/objects/SongPacket.java) | 读取与表情文件同名的 `.opus`，作为 `OpusSound` 存入 `Animation` 的额外数据键 `sound`；包内音频是可选段，按对端版本选择。该源码的 `.nbs` 只保留给旧端兼容或存档，不是当前客户端播放路线。 |
| [`NetData`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/objects/NetData.java#L68-L74) → [`EmotePlayer`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/minecraft/src/main/java/io/github/kosmx/emotes/main/emotePlay/EmotePlayer.java#L108-L160) | `STREAM` 要求 `emoteData` 非空；客户端只在表情运行且可听时从当前动画取 `sound`，用动画时钟算偏移，并随表情生命周期停播。 |

`SongPacket` 虽然名字像独立音乐包，实际不是。可选音频段还会受 [`EmotePacket.Builder`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/common/network/EmotePacket.java#L125-L166) 的大小预算约束；当前 [`CommonData`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/emotesAPI/src/main/java/io/github/kosmx/emotes/common/CommonData.java#L56) 的默认上限为 1 MiB，实际链路可能更低。不能据此承诺任意长音乐可以发给所有客户端。

如果硬性要求“只装原来的 Emotecraft 客户端也能收到临时音频”，可做**无可见动作的合成表情**原型：做一段有时长的无可见姿态变化动画，挂 `OpusSound`，再调用现有 API。但它仍占用表情槽；[`EmoteAvatarMixin`](https://github.com/KosmX/emotes/blob/5a6a957932e9888875092676035989b903c5e4c5/minecraft/src/main/java/io/github/kosmx/emotes/arch/mixin/EmoteAvatarMixin.java#L49-L58) 在触发动画前调用 `stopEmote()`，并初始化表情视角，所以可能打断现有动作或改变本地视角，也受强制表情等规则影响；空/中性动画是否会被目标版本接受、旁观视角是否完全不变，都需要实测。这不符合“完全不启动表情”的严格要求。不建议通过反射、Mixin 或伪造 `SongPacket` 把它做成长期方案。

## 推荐方案 A：服务器音效板（MVP）

**固定曲库，不需要听众安装 Emotecraft 或额外音频 Mod。** 原版音效直接用已有 sound ID；自定义音频随服务器资源包下发 `assets/emotemusic/sounds.json` 与 `.ogg`（Vorbis），长音乐可用 `stream: true`。这里的 `stream` 是客户端读取已下载资产时的播放方式，并不是玩家上传或实时网络串流。资料：[Fabric 自定义音效](https://docs.fabricmc.net/develop/sounds/custom)、[Fabric 播放音效](https://docs.fabricmc.net/develop/sounds/using-sounds)、[Paper Player API](https://jd.papermc.io/paper/1.21.11/org/bukkit/entity/Player.html)、[服务器资源包配置](https://docs.papermc.io/paper/reference/server-properties/)。

- **服务器端**：Fabric 服务端 Mod（若部署在 Paper，则做插件，不做两套起步）。读取管理员维护的曲库，暴露 `/music list`、`/music play <id>`、`/music stop`、`/music mute`。后续可选客户端快捷键或菜单，不影响只装原版的听众。
- **发送路径**：玩家只提交曲目 ID → 服务端检查权限、冷却与并发 → 为同维度、范围内且未静音玩家发送音效事件。短音效以发送者当时坐标为声源；背景音乐需要全域时，单独设计白名单权限和非空间播放模式，不通过调大音量来扩大范围。
- **范围与停止语义**：MVP 定义为发起时的听众快照、固定声源，不承诺声音跟随、后来进入范围可补听、离开范围自动停播或严谨进度同步。音效接收范围和客户端空间衰减是两个独立概念。原版停止按音效 ID/类别匹配，不是按自定义播放实例 ID；首版对每个听众限制一个音乐会话，且不允许需独立停止的同 ID 音轨重叠。记录实际接收人，停止、静音或清理时按此路由。
- **安全与体验**：仅曲库 ID，拒绝文件路径、URL 或字节上传；按玩家限速，限制全服同时播放，默认只允许附近短音效，长曲与全服播放另授权。资源包未应用时，自定义音乐不会正常播放；原版音效不要求资源包。
- **验收**：一台目标版本专用服 + 两个原版客户端；实测自定义资源包、同维度范围、播放与停止、静音与防刷，以及播放时已有 Emotecraft 动作不受影响。另测未接受资源包和同曲重复播放。

## 方案 B：玩家从本地选文件（后续）

只有当“发送”指上传曲库里没有的新录音/音乐，才建议进入此路线。需要服务器支持、发送端具备上传入口、收听端安装支持独立音频的客户端 Mod。固定资源包方案不能直接接收这种临时音频。[Fabric 自定义网络文档](https://docs.fabricmc.net/develop/networking) 可作为载荷注册与收发起点；不要使用 Emotecraft 的频道。

1. 客户端选文件，在明确授权与大小/时长限制内做编码准备。首版只接受限定的单声道 Opus，短片段优先，不做实时直播和任意远程 URL。
2. 服务器按连接身份校验授权、缓存配额与频率；限制每段长度、总字节、时长、并发和传输超时。格式解析不要阻塞服务端 tick，未完成/失败的上传不转发。
3. 听众侧能力协商后，由独立 `audioId`、`sessionId`、声源、开始/停止消息控制本地播放器。用受限缓存和受限分块或受控下载搬运音频，不把整首歌塞进游戏控制包；先做下发后播放，再考虑下载完成确认、同步和中途加入。无客户端 Mod 时应明确提示或不发送，不尝试伪装成 Emotecraft 音频包。
4. 验收时独立验证音频验证、未安装客户端的兼容、断线/切维度清理、重试与缓存上限，尤其确认播放和停止均不触碰表情状态。

未确认的实施条件：Minecraft 精确版本、服务端是 Fabric/NeoForge 还是 Paper、是否能安装服务端组件、是否需要玩家临时上传，以及听众能否装客户端 Mod。若不能修改目标服务器且它没有授权的相应功能，单装本地 Mod 不会让普通客户端凭空听到新音频。
