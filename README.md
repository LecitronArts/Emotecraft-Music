# Emotecraft Music

**在 Minecraft 里打开音乐工作室，用 Emotecraft 播放音乐，也可以让音乐和表情动作一起开始。**

Emotecraft Music 是一个 Fabric 客户端 Mod，支持本地音频、音频直链、网易云音乐和洛雪自定义音源。界面跟随 Minecraft 的语言设置，支持简体中文和英文。

[快速开始](#快速开始) · [功能一览](#功能一览) · [联机播放](#联机播放) · [从源码构建](#从源码构建) · [完整使用指南](docs/guide.md)

## 快速开始

在 Minecraft 客户端实例中准备以下依赖：

| 依赖 | 版本 |
| --- | --- |
| Minecraft | `26.3` |
| Java | `25` 或更高 |
| Fabric Loader | `0.19.5` 或更高 |
| Fabric API | 适配 `26.3`（构建使用 `0.160.5+26.3`） |
| Player Animation Library | `1.3.0+mc.26.x`（最低 `1.3.0`） |
| Emotecraft | [`3.6.0-a.build.181`](https://modrinth.com/mod/emotecraft/version/jjfj4MtR)（Alpha） |

上游 Emotecraft JAR 支持 Minecraft 26.1–26.4；本音乐 Mod 仍只支持 **Minecraft 26.3 + Fabric**。从 3.5 升级时，请同时替换旧版 Emotecraft 和 Player Animation Library，不要保留两份。

1. [从源码构建](#从源码构建)，将 `build/libs/` 中生成的 Mod JAR 放进实例的 `mods/` 目录。升级时先移走旧版 Emotecraft Music JAR。
2. 进入世界，按 **`K`** 或输入 **`/emusic`** 打开音乐工作室。你可以在 Minecraft 的按键绑定页面修改快捷键。
3. 在工作室选择 **工具 → 播放测试音**，先确认本机能听到声音，再导入自己的音乐。

## 功能一览

| 功能 | 能做什么 |
| --- | --- |
| 本地音频与直链 | 浏览本地曲库，或粘贴直接指向音频文件的 HTTP(S) 链接；不解析歌曲分享页。 |
| 网易云音乐 | 搜索歌曲和公开歌单；扫码登录后可查看个人歌单。仅播放音源提供完整可播地址的曲目，不含解锁功能。 |
| 自定义音源 | 导入可信的洛雪协议 `.js` 脚本，搜索并播放曲目；支持导入 `.lxmc` 歌单和兼容的 JSON 备份。不附带第三方脚本。 |
| 播放队列、本地歌单与 HUD | 重启恢复队列，支持拖动排序和多种播放模式，可管理混合音源的本地歌单。播放器显示可用的封面、同步歌词和译词。 |
| 音频片段与动作预设 | 本地音频可裁剪、预听和设置淡入淡出；预设可保存曲目、表情动作、片段时长和动作偏移。 |
| 聊天朗读 | Windows 上可从「工具」开启，将自己发送的普通聊天在本机合成语音并通过 Emotecraft 播放。 |
| SSTV 图像传输 | 从工作室的「工具 → SSTV」通过 Emotecraft 音频发送图片。数字 OFDM 模式从上到下发送同一张图的条带，每条校验通过后立即显示。最长边 2048 像素，高清图单段预算 64 KiB，按图像复杂度自动压缩和缩放。也可切换到 Robot 36。 |

客户端启动时会后台检测本机可用的 Node.js 和 FFmpeg。两项都可用时不弹窗；首次发现缺少运行时时会在主菜单打开安装界面，确认后才会下载，并保存到当前 Minecraft 实例的 `emotecraft-music/runtime/`。下载优先使用清华大学 TUNA 镜像；镜像下载失败或整包校验未通过时，自动尝试对应上游。选择稍后不会反复弹窗；以后可从 **工作室 → 设置 → 运行时设置** 或 `/emusic runtime` 重新打开。音频转码需要 FFmpeg；自定义音源和 Windows x64 上的内置网易云音源还需要 Node.js。搜索和在线播放仍需联网。

## 联机播放

音乐通过 Emotecraft 表情包发送。听众端和服务器或代理链路都需要支持 Emotecraft 的 **Opus 音轨同步**；仅支持旧 `.nbs` 音轨的客户端不适用。建议先用两台客户端测试，确认双方都能听到测试音，再播放长曲。

工作室的 Ogg Opus 音频预算为 **1,000 KiB**，完整表情包按 **1 MiB** 上限校验。长曲可能自动降低编码码率；服务器或代理也可能有更严格的限制。联机排查、[示例表情与音轨](example/)的导入方式，以及[音源与账号使用说明](docs/guide.md)见完整指南。

## 从源码构建

构建需要 **JDK 25** 和 **npm**（建议 Node.js 24 LTS）。在仓库根目录运行：

```powershell
# Windows
.\gradlew.bat build
```

```bash
# macOS / Linux
./gradlew build
```

安装或分发时使用 `build/libs/` 中的 Mod JAR。Node.js 与 FFmpeg 不再打入 JAR；构建、离线运行和发布验证见[构建说明](docs/guide.md#构建与发布)。

## 更多资料

- [完整使用指南](docs/guide.md)：音源导入、歌词、队列、动作预设和联机限制。
- [音乐工具使用说明](tools/music-tools/使用说明.md)：音频工具和播放问题排查。
- [Emotecraft 音频技术笔记](Emotecraft-Audio-Research.md)：占位表情与音轨的技术背景。

提交 Issue 时，建议附上 Minecraft、Emotecraft 和本 Mod 的版本、操作系统、复现步骤与相关日志。请勿上传登录凭据或 `netease-session.dat`。

## 许可证

Emotecraft Music 的原创内容由 LecitronArts **保留所有权利（All Rights Reserved）**。详见 [LICENSE](LICENSE)。随项目分发的第三方组件仍适用各自的许可证。
