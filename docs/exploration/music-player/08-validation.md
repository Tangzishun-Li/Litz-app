# 08　怎样验证这些改动值得保留

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [服务器与离线](07-servers.md)

这里只定义后续对照和验收。**本轮没有运行两个参考播放器、测出帧率、试听设备或打通真实 NAS。** 既有测试链接说明可以从哪里扩展，不能当作新增项目的通过记录。

## 第一轮只比较一条路线

准备一张含重复录音的歌单，顺序为 A₁、B、A₂、C、D。在专辑页滚到 A₂，开始播放，暂停在 01:12，拉开播放器，试拖进度又取消，打开待播，把 D 插到 A₂ 后。下拉收起，回到专辑。再用已配对的远程版本走一遍。

| 轮次 | 只改变什么 | 观察什么 | 哪个结果要退回 |
| --- | --- | --- | --- |
| 基线 | Litz 现有界面 | 完成时间、动作数、误触、首屏完整行、浏览锚点及实际在播项 | 先记录原问题，不能用预期代替数据 |
| A | [布局](01-player.md) L01–L03、L09–L11 | 开合跟手、半途取消、歌词与队列的手势归属 | 多切一次歌、退错层、出现两份可点的封面 |
| B | [进度](02-seek.md) W01–W07 | 手指遮挡、取消成功率、预览期间请求数、暂停是否保持 | 未松手已跳转、旧回执错落到新曲、为绘制多拉远程音频 |
| C | [队列](03-queue.md) Q01–Q05、Q07–Q13 | 自然切歌时有无抢滚动、落点是否清楚、重复项能否精确撤销 | 选错 A、自动抢回视口、改写原歌单、续播位置丢失 |
| D | [连接](07-servers.md) N01–N05、N09–N13 | 登录、试听、定位分步结果，切换期间的暂停与恢复 | 绕过同库确认、凭据串用、版本不符仍播放、失败自动从头出声 |

完成一轮后再叠加下一项。基线和改版使用相同设备、相同曲库、相同网络与缓存条件，交替先后顺序。每次只比较一个变化，能说明旧版为何更好时就保留旧版。

## 可复用的回归入口

| 既有用例 | 已覆盖的场景线索 | 本轮应追加的反例 |
| --- | --- | --- |
| [播放器旅程][l-playerjourneytest-88-125]、[暂停定位][l-playerjourneytest-207-271] | 底栏、手势、回退、重复曲目 | 在手势中途切换系统输出、松手前切歌、队列已滚到中段时返回又取消 |
| [顺序单测][l-playbackordertest-15-67]、[长队列][l-musicshelfuitest-666-750] | 顺序映射、撤销、重复项、播放窗口 | 拖动过程中自动换曲，搜索到第二个 A，筛选状态不能跨项调序 |
| [歌词偏移与副本][l-playerjourneytest-126-179]、[逐字时间][l-wordlyricstest] | 录音相关的歌词、纯音乐和可撤销修订 | 预览歌词取消、读屏切行、跟唱旋转、同词不同版本 |
| [目录及中文定位][l-musiccatalogtest-39-68]、[扫描中断][l-musiccatalogtest-183-230] | 同名目录、分页保护与锁定资料 | 两个授权根有相同子目录、权限撤回、部分批次已入库、恢复后对账 |
| [配对与预览][l-musicsetuptest-66-112]、[只读重试][l-musiccatalogtest-127-182] | 原子配对、远程失败和账号边界 | “可登录但不能播”“可播但不能定位”，等待过程中换账号 |
| [FLAC 首播][l-musicfaststarttest-53-97]、[直连与中转][l-musicshelfuitest-785-868] | 大封面、分段与续播条件 | 同时打开波形、歌词和离线任务，对照首播字节与中断恢复 |
| [列表图片][l-musicsetuptest-113-162]、[小组件][l-musicshelfuitest-343-398] | 超大图缩小、离屏取消、紧凑卡片 | 下载完成晚于切歌，暗色主题和 2 倍字级下测试按钮可达性 |
| [系统焦点][l-playerjourneytest-308-325]、[离线管理][l-musicshelfuitest-617-665] | 失焦、熄屏、离线任务保留成功项 | 蓝牙断连重连、计时结束、暂停期间收到路由返回、离线副本不发网络请求 |
| [覆盖升级][l-musicupgradetest]、[原提案的双重回归](collection.md#两个容易漏掉的音乐回归场景) | 旧歌单、原有存档和队列 | 恢复本曲偏好或改主题不能覆盖书、笔记、其他账号和已保存的随机顺序 |

## 怎样测“顺滑、实用、好看”

**数据样本**　使用自制音频、合成封面和模拟服务。至少留一首真实静音间隔测试曲、一首无图歌曲、一首带章节的长音频、同一曲名的不同录音、同一录音的两个入队项、一个授权已失效的目录。任何测试结果都注明构建修订、机型、系统、刷新率、字号、网络和缓存冷热。

| 要回答的问题 | 如何取数 | 建议判断方式 |
| --- | --- | --- |
| 打开播放器会卡在哪一帧 | 固定路线重复开合、拖动和快速滚动，分别在 60 Hz 与可用高刷新率真机取 [FrameTimingMetric](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics) | 分场景看超时帧占比、P95、P99 和最慢帧。不要只报平均帧率。发现尖峰再对齐图片解码、列表重排或背景绘制 |
| 找副歌有没有变快 | 同一音频先给参考段，按随机次序分别用直线与波形回找 | 记录完成秒数、目标误差秒数和二次修正次数。视觉更喜欢与定位更准确分开记录 |
| 长队列是否听话 | 20、1000、20000 项。停在第 80 项等一次自然切歌，拖到屏幕边缘，再撤销 | 跟随关闭时被抢走的次数、错项次数、撤销前后顺序差异、连续拖动最差帧 |
| 歌曲能否马上响 | 分开记录点按至第一字节、至播放器就绪、至设备实际出声。冷启动和已缓存各测 | 不用“就绪”替代真实听到的时间。记录网络请求数、首播前字节和串行等待项，波形默认不额外请求整曲 |
| 听感是否可信 | 已知峰值与频率的自制样音，旁路与开启 EQ 使用相同初始响度。另做耳机 A、B、外放切换 | 核对实际路径、频响变化、削波、切换瞬态、是否串预设。模拟器不能证明蓝牙或 USB 真机路径 |
| 好看时还能看清吗 | 同一封面在浅色、深色、大字号、低亮度、关闭动效下完成一组操作 | 分别记录文字截断、找暂停键用时、误触和偏好理由。保留空白与层次，不能靠把字缩小来“通过” |
| 服务器失败能恢复吗 | 受控服务依次产生超时、认证失败、证书错误、同编号不同版本、拒绝定位，并在切线时按暂停 | 记录每条线路的请求次数、稳定落点、停顿时长、用户操作和可恢复性。账号、证书及写入错误不能自动跨线重发 |

**采样建议**　先各做 3 次熟悉动作，不纳入正式对照。相同条件下每组建议至少 10 次完整旅程，记录中位数和范围，帧指标另外统计每组采集到的帧。真机结果与模拟器结果分表，补充主观对比时注明人数及是否知道哪个版本。样本少时只报告观察，不能声称全部机型都更快。

## 接着验证的八个容易遗漏的细节

- [ ] **X01 · P1** [Namida 耳机与中断偏好][a-controller-settings-player-18-30]启发按中断原因区分处理。来电结束、耳机重连和用户主动暂停分别试，任何主动暂停都不能被延迟回调覆盖。
- [ ] **X02 · P1** 对照[定时器与通知状态][a-base-audio-handler-notification-buttons-98-119]和[NeriPlayer 的结束条件][n-sleeptimermanager-119-169]。试“本曲后、指定项后、列表结束、倒计时”，锁屏与应用内显示相同剩余条件。
- [ ] **X03 · P1** 从锁屏、通知、桌面卡、蓝牙控制进入正在播的歌。指向同一会话，外部入口不生成第二队列。开启隐藏后核对标题、封面和歌词三处是否一致。
- [ ] **X04 · P1** 把“已听时长、最近播放、继续播放、队列快照”分开。快进不算听完，关闭统计还能续播，有声书按章节恢复，切回普通音乐不继承书的倍速。
- [ ] **X05 · P2** 学习[规则歌单的排序与限制][a-controller-smart-playlists-smart-playlist-11-50]。用“已离线且未完成的有声书”试验条件、命中原因和空状态，刷新规则不改正在听的列表。
- [ ] **X06 · P2** 在旧队列、置顶歌单与[兴趣馆](../interests/README.md)间提供主动关联。移除专题不会删歌单。用户没有开启关联时，播放行为不用于生成跨模块兴趣。
- [ ] **X07 · P1** 对照[备份合并入口][a-controller-backup-controller-384-423]，给恢复界面加本地预览。先识别可还原、需重连、版本冲突和不可迁移的设备关联，再应用。失败后可重试而不重复追加。
- [ ] **X08 · P2** 评估是否需要“同一专辑、同一歌手、同一文件夹继续加歌”。先显示新增数量和将插入的位置，默认在当前队列结束后停下，不主动延长播放。

## 每次试验留一条记录

| 修订与设备 | 操作编号和样本 | 基线 | 改版 | 观察与证据 | 决定 |
| --- | --- | --- | --- | --- | --- |
| 待填 | 如 Q03 · 1000 首，第 80 项 | 待测 | 待测 | 记录第一个离开预期的位置和可重现步骤 | 保留 / 修改 / 退回 / 证据不足 |

面板、波形、自动跟随、声音处理和线路建议应当可分别关掉。出现串歌、丢失用户数据、未经确认的网络操作或错误自动复播，先退回已验证路径。核对完数据和行为再讨论是否默认开启。

[回到总表](README.md) · [现行测试说明](../../testing.md)

[l-playerjourneytest-88-125]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/PlayerJourneyTest.kt#L88-L125
[l-playerjourneytest-207-271]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/PlayerJourneyTest.kt#L207-L271
[l-playbackordertest-15-67]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/test/java/site/litzs/pulse/PlaybackOrderTest.kt#L15-L67
[l-musicshelfuitest-666-750]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt#L666-L750
[l-playerjourneytest-126-179]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/PlayerJourneyTest.kt#L126-L179
[l-wordlyricstest]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/test/java/site/litzs/pulse/WordLyricsTest.kt
[l-musiccatalogtest-39-68]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicCatalogTest.kt#L39-L68
[l-musiccatalogtest-183-230]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicCatalogTest.kt#L183-L230
[l-musicsetuptest-66-112]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicSetupTest.kt#L66-L112
[l-musiccatalogtest-127-182]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicCatalogTest.kt#L127-L182
[l-musicfaststarttest-53-97]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicFastStartTest.kt#L53-L97
[l-musicshelfuitest-785-868]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt#L785-L868
[l-musicsetuptest-113-162]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicSetupTest.kt#L113-L162
[l-musicshelfuitest-343-398]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt#L343-L398
[l-playerjourneytest-308-325]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/PlayerJourneyTest.kt#L308-L325
[l-musicshelfuitest-617-665]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt#L617-L665
[l-musicupgradetest]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/androidTest/java/site/litzs/pulse/MusicUpgradeTest.kt
[a-controller-settings-player-18-30]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/settings.player.dart#L18-L30
[a-base-audio-handler-notification-buttons-98-119]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/base/audio_handler.notification_buttons.dart#L98-L119
[n-sleeptimermanager-119-169]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/runtime/src/main/java/moe/ouom/neriplayer/core/player/timer/SleepTimerManager.kt#L119-L169
[a-controller-smart-playlists-smart-playlist-11-50]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/smart_playlists/smart_playlist.dart#L11-L50
[a-controller-backup-controller-384-423]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/backup_controller.dart#L384-L423
