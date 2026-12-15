# 07　外部服务器怎样连得明白、断了能续

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [文件夹与索引](06-library.md) · 下一篇 [验证计划](08-validation.md)

**把“能连接”拆成四个结果**　能登录、能列出曲库、能听到选中的版本、能从原来位置继续。这四件事可能只成功前三件。播放器要说清成功到哪里，下一步给谁处理。

“外部服务器用起来不够好”来自使用体验。本轮只读源码和公开说明，未连接用户的 NAS，也没有复现某个特定故障。下面把可能的摩擦写成可验证的场景，避免凭协议数量或代码推断实际稳定性。

## 三方各自做对了什么

| 参考 | 能确认的行为 | 建议取舍 |
| --- | --- | --- |
| Namida 的来源统一 | [媒体服务器说明](https://docs.namida.app/features/media-servers/)列出 Subsonic、Jellyfin、Plex、WebDAV、SMB、FTP、SFTP 和 Android 文档目录。[目录来源][a-dir-46-109]与[索引器][a-ix-1423-1492]将服务器内容纳入同一曲库 | 学它让歌曲出现在日常曲库和目录里。连接设置仍有独立入口，首次听歌无须先读完整库 |
| Namida 的局部失败保护 | [Subsonic 分页取专辑并获取曲目][a-sub-277-325]。某些专辑读取失败时保留未见曲目。[流与原文件][a-sub-33-59]分开，[缓存清理][a-cache-289-309]保护手动保存项 | 先保住旧内容。明确区分“能浏览、能在线播放、已完整离线”，清空间前列出影响 |
| NeriPlayer 的资料边界 | [目录缓存与配置变更检查][n-subsonicrepository-53-171]把账号配置和浏览请求联系起来 | 请求回来时再核对是否还属于当前账号、当前目录，避免切换后显示上一位用户的歌 |
| Litz 的远程路径 | [扫码资料][l-data-musicsetupcode-23-69]、[同库确认][l-routes-28-77]、[只读线路重试][l-nas-172-212]、[播放中断判断][l-service-729-799]已存在 | 保留两套独立凭据、手动配对、同录音核验和可定位才续播的约束。增强可见性，减少用户重复配一遍的次数 |

**特别值得合并的一点**　Litz 的[连接验证][l-ui-naslistening-59-82]调用[服务验证][l-nas-350-365]，成功代表服务响应。正式读取目录、按版本播放和断点定位需要另外的能力。Namida 会把服务器加入索引器。可以用它的统一浏览方式，同时让 Litz 先完成一次小范围试听，再把整库收录作为可选操作。

## 建议界面与最短路径

| 用户所在位置 | 第一眼能看到 | 可以继续做什么 |
| --- | --- | --- |
| 音乐库 → 添加来源 | 本机文件夹、连接家庭曲库、打开已有离线 | “连接家庭曲库”提供扫码及手填。下载接收端在入库任务里另列 |
| 连接详情 | 书房曲库 · 家庭直连 / 已配对中转。地址默认折叠。账号名称按需显示 | 分别验证两条线路、确认同库、改偏好、更新凭据、解除关联 |
| 验证结果 | 已登录、可读专辑、未试听、定位能力待确认 | 选一首试听，取消后继续浏览。未试的步骤不得标绿 |
| 曲库与搜索 | 上次更新、覆盖范围、来源、可离线和待重连 | 先查已收录资料、按需读远程专辑、预览增量、仅重试失败页 |
| 播放中 | “书房曲库 · 中转”，断线时换成“正从 01:12 恢复” | 打开连接详情、重试、选择已确认版本或回到离线 |
| 空间管理 | 手动保存、可清缓存、未完成任务分别计数 | 清缓存、重试、取消、只移除本机副本 |

### A　连接和浏览

- [ ] **N01 · P0** 首次连接分清播放器账号、手机直连、手机中转和 NAS 下载接收端。只听已有歌曲时无需设置下载任务服务。扫码后先核对将要保存的线路。
- [ ] **N02 · P0** 展示“地址可达、身份有效、可见曲库、可播放、可定位”每一步。未试、成功、为空、不支持、失败分别显示。没有曲目时不误报密码错误。
- [ ] **N03 · P0** 验证只请求必要信息，用户选择试听后才读音频。试听不会改写现有队列、开启听歌统计或触发下载。切换服务器先取消旧试听。
- [ ] **N04 · P0** 主页只显示用户起的曲库名和当前路线。完整地址、账号、路径、访问码、带签名的音频链接不出现在截图示例、播放器、日志和导出诊断里。
- [ ] **N05 · P0** 保留[现有同库确认](../../music.md#从直连续到中转)。同一具名账号更新密码后验证成功才保留关联。换服务器、换账号或更换无法确认身份的密钥时，旧配对失效。
- [ ] **N06 · P1** 曲库可以先按专辑、歌手、歌单浏览，再选择本页或全库收录。离线时列出上次成功时间与可播放数量，不给缓存页面贴“实时在线”。
- [ ] **N07 · P1** 进入慢目录后立即退回，再进入另一张专辑。先回来的结果不得覆盖当前页。空白区分别提供“尚未选择、加载中、确实为空、上次数据、部分失败”。
- [ ] **N08 · P1** [整库分页][l-nas-354-384]遇到重复页、缺页、超过容量、撤销授权或中途取消时，保留原索引，说明已读范围和可选重试。服务不给目录时回到专辑视图。

## 失败后的动作表

以下是建议的验收口径。部分保护已在 Litz 中实现。自动重试以用户启用、同库已配对、当前请求仍有效为前提。

| 遇到什么 | 屏幕上的一句话 | 自动行为 | 给用户的动作 |
| --- | --- | --- | --- |
| 换到酒店 Wi-Fi，家庭地址不可达 | 正尝试已配对的中转 | 只读列表可向另一条线路重试一次 | 留在中转、回到离线 |
| 明确拒绝、过期或权限不足 | 当前账号需要重新验证 | 停止自动切换，保留队列 | 更新凭据或检查曲库权限 |
| 证书无法验证 | 无法确认服务器身份 | 停止该请求，不转向不受信任连接 | 检查地址与证书，继续听本地 |
| 专辑能打开但音频不可读 | 曲目资料可见，音频暂不可用 | 不把登录状态删掉 | 重试该曲、换已确认的版本 |
| 同一编号返回另一版录音 | 两条线路的录音不一致 | 不自动替换或套用歌词校准 | 对照时长、专辑和版本后自选 |
| 不支持断点定位 | 进度已保留，当前来源无法续到这里 | 不从头突然出声 | 选择从头播、重试或换来源 |
| 手机设为仅 Wi-Fi，当前为移动网络 | 网络播放已暂停 | 不继续取音频或预取波形 | 播放已保存副本、修改网络偏好 |
| 播放正常，补图或歌词失败 | 封面或歌词暂不可用 | 仅局部回退，歌曲照常播放 | 单独重试，不重启整首 |
| 修改歌单时结果未知 | 尚未确认修改结果 | 不跨线路重发写请求 | 刷新歌单，确认是否已写入 |
| NAS 已落盘，曲库尚未索引 | 已保存，等待曲库收录 | 按原有任务状态检查 | 手动核对，避免重复下载 |

### B　首播、断点和离线

- [ ] **N09 · P0** 同一条曲目分别经本机、完整离线、直连和中转起播。记录点按、确定来源、首个音频字节、可播放、实际出声各时刻。资料列表返回快不能代表首播快。
- [ ] **N10 · P0** 单独测普通 MP3 与内嵌大图的 FLAC。沿用[现有中转首段处理][l-relay-41-103]，验证服务器不支持分段或内容版本变化时的回退，波形计算和封面加载不能挡住音频。
- [ ] **N11 · P0** 同库自动模式下切断主线，在切换前核对服务身份、曲目标识、[录音资料][l-routes-15-26]与可定位性。换线前后核对同一入队项、时间、暂停意图和歌词，记录真实停顿。
- [ ] **N12 · P0** 切换中按暂停、切歌、换账号或关闭音乐。后台补回的旧响应不得重新播放。恢复失败保留断点，给一个能继续的动作。
- [ ] **N13 · P0** 用临时网关错误、权限错误、证书错误、文件缺失和解码失败分别演练。核对尝试次数、提示和仍可用的内容。不得在两条线路之间来回循环。
- [ ] **N14 · P0** 修改歌单、星标或提交 NAS 任务时制造“服务已收到但响应丢失”。先查结果，不把只读重试策略用于写入。确保用户的操作只产生一次预期结果。
- [ ] **N15 · P1** 指定目录失联后保持旧资料与收藏。展示哪些有完整离线副本，哪些只有缩略图或临时缓存。点离线条目时不先等远程服务超时。
- [ ] **N16 · P1** 参考[缓存任务状态][a-cache-331-368]，区分等网络、排队、进行中、暂停、取消、校验失败和完成。中断后只重试缺项，残缺文件不能被列作可离线播放。
- [ ] **N17 · P1** 手动保留与临时缓存分开统计和清理。空间不足时先列可释放量，优先清可重建内容。已保存专辑只在用户明确移除后释放，服务器原件不变。
- [ ] **N18 · P1** 浏览、播放、整库收录和下载分别能停止。限制封面和波形并发，在线播放优先。退出连接或撤销权限后，不再调度该来源的新任务。
- [ ] **N19 · P1** [Namida 的服务器播放报告](https://docs.namida.app/features/media-servers/#playback-reports)和[报告发送][a-controller-music-web-server-server-playback-reporter-45-79]提示一个隐私问题。Litz 的本机听歌统计、向服务器报告、跨设备续播三个选择应独立，未经选择不补发历史。
- [ ] **N20 · P2** 后续新增协议先列能力表，覆盖目录、搜索、原文件、分段、歌词、离线、写入。完成一次只读浏览和稳定续播验证后再决定是否扩展。不为增加协议数量改掉现有直连与中转。

**第一轮建议**　先做一张能说清每步状态的连接详情，再测一次“家中播放 → 切到外网 → 按暂停 → 换回直连”。保留 Litz 已有的[扫码与两条线路](../../music.md#飞牛没有公网地址)、[入库核对](../../music.md#在手机点任务让-nas-入库)和[跨设备交接](../../music.md#换设备接着听)。

[回到总表](README.md) · 下一篇 [验证计划](08-validation.md)

[a-dir-46-109]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/directory_index.dart#L46-L109
[a-ix-1423-1492]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/indexer_controller.dart#L1423-L1492
[a-sub-277-325]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/music_web_server/subsonic_web_server.dart#L277-L325
[a-sub-33-59]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/music_web_server/subsonic_web_server.dart#L33-L59
[a-cache-289-309]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/music_web_server/server_cache_controller.dart#L289-L309
[n-subsonicrepository-53-171]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/platform/src/main/java/moe/ouom/neriplayer/platform/subsonic/repository/SubsonicRepository.kt#L53-L171
[l-data-musicsetupcode-23-69]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicSetupCode.kt#L23-L69
[l-routes-28-77]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicRoutes.kt#L28-L77
[l-nas-172-212]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/NasMusic.kt#L172-L212
[l-service-729-799]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt#L729-L799
[l-ui-naslistening-59-82]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/NasListening.kt#L59-L82
[l-nas-350-365]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/NasMusic.kt#L350-L365
[l-nas-354-384]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/NasMusic.kt#L354-L384
[l-relay-41-103]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/RelayAudioSource.kt#L41-L103
[l-routes-15-26]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicRoutes.kt#L15-L26
[a-cache-331-368]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/music_web_server/server_cache_controller.dart#L331-L368
[a-controller-music-web-server-server-playback-reporter-45-79]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/music_web_server/server_playback_reporter.dart#L45-L79
