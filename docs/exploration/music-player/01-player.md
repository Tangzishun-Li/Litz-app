# 01　播放页怎样从一条底栏展开

[探索提案](../README.md) · [三方比较与清单](README.md) · 下一篇 [波形与定位](02-seek.md)

一首歌还在放，用户只是想看一眼下一首。最省心的结果是，在原来的位置看到当前歌曲，展开后不必重新找暂停键，返回还能接着看刚才的专辑。先用这个过程判断布局，再调动效。

## 看懂三个位置

**Namida**　[面板控制][a-mc-382-546]把收起、展开、队列放在连续的垂直行程上，手指移动先决定位置，松开再用距离和速度选最终位置。[同一面板][a-mp-1024-1252]按展开程度分开移动顶栏、封面、时间和控制区。[队列段][a-mp-1370-1435]接着这段布局出现。它的好处是能在中途看见目的地，不用等整页跳转结束。

**NeriPlayer**　[容器与封面的不同路径][n-nowplayingcontainermorph-88-159]说明，背景容器可以伸展，封面可以沿独立的位置变化保持清晰。[宽高与按键尺寸][n-nowplayingadaptivelayout-59-103]还把屏幕方向、平板和歌词区分开。可以学它怎样处理不同屏幕。

**Litz 5.2.3**　[封面](../../screens/player.png)、[歌词](../../screens/lyrics.png)和[队列](../../screens/queue.png)已共用下方控制区。[底栏][l-strip-60-119]松手达到距离后展开，[封面手势][l-motion-101-136]支持切歌与下拉，[预测性返回][l-motion-43-98]已处理取消。[主体内容][l-play-213-245]现在以淡入淡出切换。优先补上手指开始移动到松手之间的反馈，保留原有上滑看词。

## Litz 建议布局

下表从屏幕上缘读到下缘。每一行都应能回答一个问题。示例歌曲和设备名均为虚构。

| 区域 | 封面态 | 歌词态 | 待播态 |
| --- | --- | --- | --- |
| 顶栏 · 在哪里 | 收起、当前序号、输出、定时 | 返回、歌词、全屏、更多 | 返回、待播数量、搜索、更多 |
| 视觉中心 · 看什么 | 《潮汐》封面，缺图显示 Litz 唱片 | 主行与可选译文，手动浏览时有“回到当前” | 当前项和后续几首，拖动时留出插入位置 |
| 曲目信息 · 哪个版本 | 歌名、喜欢、歌手、现场版、来源 | 保留一行版本，跟唱全屏可折叠 | 一行当前歌曲和来源，避免重复大标题 |
| 时间 · 在哪一段 | 波形或直线、当前时间和总长 | 维持同一时间轴，点词能定位 | 紧凑进度条，给列表更多高度 |
| 主控 · 现在能做什么 | 上一首、播放或暂停、下一首 | 保持同一操作顺序 | 保持同一操作顺序 |
| 次操作 · 去哪儿 | 顺序、版本、歌词、队列 | “歌词”变为“封面” | “队列”变为“封面” |

**为什么先改队列态的高度**　[现有队列截图](../../screens/queue.png)中，列表下方又出现完整歌名、歌手、定位条和两排动作。用六首歌尚可，长列表时可先压缩重复信息和低频动作。[Namida 的高度计算][a-mp-1623-1682]会根据可用高度和安全区调节波形、按钮和封面空间。Litz 可以优先锁定暂停键与进度热区，把剩余空间让给当前内容，保留原来的深蓝与海绿色。

### 布局清单

- [ ] **L01 · P0** 从专辑列表中间展开播放器，再收回。同一专辑、滚动位置和已选版本都在，音频会话不重新创建。
- [ ] **L02 · P0** 迷你栏上拉时先移动封面和容器，再显出标题、进度与次操作。拖到一半反向，画面从手指所在处退回，不能同时出现两张清晰封面。
- [ ] **L03 · P0** 封面、歌词、待播三态轮换。主控横向位置稳定，模式切换不触发换歌或暂停。切到队列后首屏可见的完整行数要与改前对照。
- [ ] **L04 · P0** 真实专辑图未到时保留[现有唱片与唱臂][l-play-65-154]。连续从 A 切到 B 再切到 C，晚到的 A 图及其颜色不得覆盖 C。
- [ ] **L05 · P1** 迷你栏最窄时保留“展开”和播放键，其次队列，再有余量才放下一首和时间。长歌名允许截断，读屏仍能报出完整标题和版本。
- [ ] **L06 · P1** 320 dp 窄屏、分屏和系统大字下先收次操作，再缩封面。标题最多两行，不能把暂停键和定位区挤出屏幕。无障碍模式可用显式“更多”代替横滑找按钮。
- [ ] **L07 · P1** 横屏先试[宽屏双栏][a-ui-pages-wide-screen-player-page-30-64]的思路。左侧保留封面与主控，右侧在歌词和待播间切换。旋转后保持曲目、播放状态、歌词行和浏览位置。
- [ ] **L08 · P1** 顶栏只常驻输出和计时两项，正在计时才露剩余量。点歌名仍进资料，点耳机仍能到系统选路，声音面板另有带文字的入口。

## 同一根手指交给谁

[Namida 的抢占处理][a-mc-432-488]允许人在切歌动画未结束时重新接手。[过渡中的索引][a-mp-777-819]区分画面仍在移动的项和已经变化的真实索引。它给我们的启发是，动画被打断要有定义，遮挡中的按钮也要退出点击与朗读范围。

| 手势起点 | 横向 | 纵向 | 取消或返回 |
| --- | --- | --- | --- |
| 底栏信息区 | 可选横划切歌，默认保留按钮 | 上拉展开 | 未越过门槛回到底栏 |
| 封面主体 | 左下一首，右上一首 | 上滑看词，下拉收起 | 被系统中断回到原曲 |
| 专用队列把手或队列键 | 不切歌 | 试验上拉看队列 | 返回封面，底层专辑不动 |
| 进度热区 | 预览目标时间 | 已开始定位后上划取消 | 丢弃预览，不收播放器 |
| 歌词、待播正文 | 保留文字与行操作 | 优先滚动内容 | 当前面板先退回封面 |
| 序号或拖柄 | 不触发整行操作 | 长按后开始排序 | 回到原顺序，不换曲 |
| 系统返回边缘 | 交给系统 | 按内容滚动 | 跟唱全屏 → 歌词 → 封面 → 底栏 |

### 手感与无障碍清单

- [ ] **L09 · P0** 手指尚未表明方向时先不换歌。斜滑只交给一个动作，方向锁定后拖过别的区域也不转交。系统中断、来电或第二指介入都能取消。
- [ ] **L10 · P0** 预测性返回只退一层。在歌词滚到第二段、队列浏览第 80 项时各试一次半途取消，恢复原页面与滚动锚点。
- [ ] **L11 · P0** 切歌途中反向再拖，动画接续当前可见位置。过期封面回调和上一次结束事件都不能再次切歌。首尾无相邻曲时给出短回弹。
- [ ] **L12 · P1** 慢拖看距离，快甩兼看速度。分别记录短促轻扫、过半停住、反向放手三种结果，优先消除误切。不要硬套另一套框架的位移和速度常量。
- [ ] **L13 · P1** 迷你栏、封面、队列各留显式点击入口。若开放双击、长按自定义，先展示将替换的动作，提供单项恢复。避免单击长时间等待双击判定。
- [ ] **L14 · P1** 减少动态效果时，保留跟手位置和取消反馈，关闭过冲、额外视差与呼吸。读屏焦点随面板前进，关闭时回到原入口。
- [ ] **L15 · P1** 播放、暂停、加载、网络失败和播完分别显示真实状态。请求还在等待时允许取消，输出改变与歌曲切换不要共用一个“正在加载”。

## 歌词也要能暂时离开当前行

[官方手势说明](https://docs.namida.app/features/playback/#gestures)把点行定位、手动阅读和回到当前分开。Litz 已有[双语、纯音乐标记和按录音校准](../../music.md#歌词跟唱与双语)，可以优先补齐三态切换的连续性。

- [ ] **L16 · P0** 手动向前翻词时，下一句开始播放也不抢回位置。点“回到当前”重新跟随，点带真实时间的行才跳转。纯文本只滚动。
- [ ] **L17 · P1** 普通歌词、跟唱和横屏分别记住字级，切换后仍以同一句为锚。翻译或音译缺行时留在对应原句下，不能导致后面错行。
- [ ] **L18 · P1** 拖波形时可预览目标歌词或章节。取消后回到原来的浏览位置，定位成功才更新跟随。连切现场版与录音室版时校准和歌词分开。
- [ ] **L19 · P2** 评估双指缩放与字级按钮共存，先验证手势不触发翻页。对无时间戳的器乐显示封面、章节或个人书签，给出恢复查词入口。

**先做的对照**　原布局与“队列紧凑、主控保留”各走一次“看下一首 → 调序 → 暂停 → 回专辑”。记录是否误关、是否丢失浏览位置、是否需要重新找暂停键，再决定要不要引入第三段上拉。

[回到总表](README.md) · 下一篇 [波形与定位](02-seek.md)

[a-mc-382-546]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/miniplayer_controller.dart#L382-L546
[a-mp-1024-1252]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L1024-L1252
[a-mp-1370-1435]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L1370-L1435
[n-nowplayingcontainermorph-88-159]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/playback/visual/NowPlayingContainerMorph.kt#L88-L159
[n-nowplayingadaptivelayout-59-103]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/nowplaying/NowPlayingAdaptiveLayout.kt#L59-L103
[l-strip-60-119]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicWindow.kt#L60-L119
[l-motion-101-136]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/RecordMotion.kt#L101-L136
[l-motion-43-98]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/RecordMotion.kt#L43-L98
[l-play-213-245]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt#L213-L245
[a-mp-1623-1682]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L1623-L1682
[l-play-65-154]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt#L65-L154
[a-ui-pages-wide-screen-player-page-30-64]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/wide_screen_player_page.dart#L30-L64
[a-mc-432-488]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/miniplayer_controller.dart#L432-L488
[a-mp-777-819]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L777-L819
