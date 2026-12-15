# Litz 播放器体验清单

[探索提案](../README.md) · [现有音乐指南](../../music.md) · [收藏与音源原案](collection.md) · [验证计划](08-validation.md)

> **2026-12-16　设计探索**　比较 Namida、原提案采用的 NeriPlayer 与 Litz 5.2.3。只阅读公开实现和文档，不提取 Namida 代码、资源、样式参数或界面素材。以下为观察、设计判断与待验证建议。手感和性能尚未做真机对照。

**建议保留 Litz 的播放服务、歌单、歌词和飞牛连接。第一轮只改用户手指下面的反馈。** 从歌单点开一首歌，看到封面随手指展开。按在波形上，能预览、能反悔。翻到队列后方，切歌不会把列表抢回去。换到外网，还知道现在是哪条线路、能不能从刚才那一秒继续。

## Namida 的完整感从哪里来

1. **每个位置都有前因后果。** 底栏、完整播放和待播之间存在连续的空间关系。手指滑到一半，可以看见自己在往哪里去。返回时也能取消。
2. **反馈贴近动作。** 定位的波纹出现在落点，拖动歌曲时其他行先让出空位，离开当前歌才需要回到当前的提示。效果本身传达操作结果。
3. **把正在播放和正在浏览分开。** 播放时钟继续走，用户可以暂时读前一句歌词、找第 80 首歌、试拖到另一段。浏览不会立即改写播放状态。
4. **高级选项都有作用范围。** 调这首歌、校正这副耳机、改全部歌曲的默认值，应当能看出区别并单独恢复。设置搜索和“已修改”让人敢于尝试。
5. **耗时任务不主导整页。** 缩略图、波形、索引和队列各自按需要更新。源码能解释减少重复工作的机会，是否更快需要实测。

## 先试一条路线

拿一张有两次相同录音的歌单，播放第二次出现的 A。这里的编号可以在对应文档内直接搜索。

| 顺序 | 先试什么 | 最短验收 |
| --- | --- | --- |
| 1 | [L02、L10　底栏与返回](01-player.md) | 从原专辑拉开一半、反向放回，再完整展开。封面只有一个，下面的列表没跑 |
| 2 | [W01、W02、W08　真实波形与取消](02-seek.md) | 暂停后拖到副歌再上划取消。原位置不变，远程曲目无波形也能立即操作 |
| 3 | [Q03、Q08、Q11　跟随、空位和拖动](03-queue.md) | 先翻到后面等一次切歌，再把 D 拖到第二个 A 后。没有抢滚动，落点与实际下一首一致 |
| 4 | [N02、N11、N12　连接与续播](07-servers.md) | 已配对网络换线时点暂停。知道失败在哪一步，恢复后仍然暂停，不换错版本 |
| 5 | [E01、E03、E14　耳机与本曲](04-sound.md) | 先只做作用范围和回退试验。耳机换成扬声器后曲线回退，本曲速度仍在 |

## 组件清单

**152 项可勾选检查**。P0 共 57 项，涉及核心操作、数据或隐私，改到相应模块时先保证。P1 共 79 项，用于改善高频体验。P2 共 16 项，适合单独试验。未勾选表示本轮尚未按该场景验收，包含已有功能的回归检查。优先级只表示建议顺序，不预定版本。

| 专题 | 检查编号 | 核心问题 |
| --- | --- | --- |
| [01　播放布局与手势](01-player.md) | L01–L19 | 控制区放哪儿，怎样避免上滑歌词和上滑队列冲突，如何处理打断和取消 |
| [02　波形与定位](02-seek.md) | W01–W19 | 真实振幅、动画、拖动预览、触感、零点吸附、章节与 A–B 循环 |
| [03　待播与重排](03-queue.md) | Q01–Q20 | 高亮、自动跟随、行密度、拖动落点、搜索、撤销、重复项和随机 |
| [04　耳机与单曲设置](04-sound.md) | E01–E21 | 参数式均衡、AutoEQ、设备绑定、预设继承、声音路径和单曲详情 |
| [05　外观与设置](05-appearance.md) | V01–V21 | 模糊、发光、视差、圆角、字号、专辑、迷你播放器、波纹、搜索与复位 |
| [06　文件夹与索引](06-library.md) | F01–F09、I01–I15 | 层级、范围、同名目录、增量、去重、过滤解释、缺失修复 |
| [07　服务器与离线](07-servers.md) | N01–N20 | 登录、浏览、首播、定位、换线、失败处理与离线边界 |
| [08　验证计划和补充体验](08-validation.md) | X01–X08 | 锁屏、耳机中断、定时、记录、智能歌单、备份、测量与取舍 |

## 同一属性，三方怎么做

“未核定”表示这次阅读没有足够依据。表中按具体组件比较，不把某次修订里的一个页面当作整个项目的能力上限。各专题首段附实现位置与判断依据。

| 属性 | NeriPlayer · 原案参考 | Namida · 本轮观察 | Litz 现状与合并决定 |
| --- | --- | --- | --- |
| 播放会话 | 原生播放逻辑与媒体来源分层 | Flutter 界面连接播放控制，部分依赖不公开 | 已有 Media3 会话和播放窗口。保留底层，独立调整界面 |
| 首页与收藏 | [收藏入口][n-libraryscreen-114-177]、歌单、艺人 | [最近收录与喜欢][a-ui-pages-home-page-102-140]、[置顶][a-controller-pinned-controller-20-45] | 继续用现有分区与收藏，点封面浏览、点播放直接听 |
| 底栏展开 | 封面独立运动、空间不足收次控 | 收起、展开、队列沿同一方向衔接 | 补跟手展开，保留 Litz 唱片与返回路线 |
| 手势 | [页面滑动判定][n-nowplayingpageswipe-9-42]和自适应布局 | 位置、速度、取消与动画再接手 | 保留上滑歌词，队列另设明确入口，先消除斜滑误触 |
| 进度外形 | 所读滑块用相位生成波浪 | 整曲幅度概览，可按宽度绘制 | 现有直线保底，有真实数据再淡入波形 |
| 进度反馈 | 预测位置、等待状态与拖动强调 | 手指凹陷、回弹、起点吸附、向上取消 | 保留松手定位，补取消和落点反馈，不能拖慢首播 |
| 队列定位 | 编辑时限制自动定位 | 舒适范围与退出跟随 | 已有当前曲目按钮，补方向提示和主动浏览保护 |
| 队列编辑 | 暂存顺序，结束后再提交 | 抓取行、插入空位、边缘缓冲 | 已有长按、移位和撤销，补空位预览与并发切歌检查 |
| 队列搜索 | 本次主要核对选择与排序 | 结果映射回完整队列 | 补队内查找，筛选时不直接跨行调序 |
| 随机与重复 | [顺序洗牌][n-playerqueueorderpolicy-29-57]可独立核对 | 重复次数、指定项后停止、历史队列 | [现有洗牌适配][l-order-1-51]继续按入队编号恢复。把停止条件与历史快照另做选择 |
| 歌词可读性 | [封面、歌词与翻译字级][n-lyricfontscales-3-31]可分开 | 宽屏、全屏与手动浏览 | 保留逐字时序和版本校准，再试分场景字级、回到当前 |
| 均衡器 | 参数式、图示式导入和设备配置 | 可拖动响应曲线、前级、设备绑定 | 已有系统输出选择。先验证旁路和实际输出，再谈高级滤波 |
| 单曲偏好 | 本次核到设备档案及歌曲编辑，未核定等同的单曲音效继承 | 全局和当前项分别保存或清除 | 保留歌词和资料修订，新增声音偏好时逐字段继承 |
| 视觉效果 | 封面请求按效果与缓存条件区分 | 小图复用、投影、视差和暂停弱化 | 延续现有取色，先做轻量背景，单独提供减少动态 |
| 设置检索 | [别名与搜索排序][n-settingssearchindex-36-104] | 父级路径、已修改筛选和单项复位 | 一份设置在多个入口打开，状态只有一份 |
| 文件夹 | 授权目录扫描与预览 | 树形、平铺、递归范围和定位 | 已有目录分组，补父子关系和返回锚点 |
| 索引与修复 | 扫描前筛选候选 | 可解释的排除、缺失候选和重复判定 | 本机分批、飞牛确认后入库。统一结果说明，保留原文件 |
| 外部库 | Subsonic 账号与缓存按配置区分 | 多种协议统一进曲库，部分失败保护 | 双线路和同库验证优先，先把“可听”和“可续”分开报告 |
| 封面与离线 | 图像请求有离线策略 | 临时缓存与手动保留分开 | [离屏取消][l-nas-317-337]、[大图缩小][l-nas-439-471]已具备。增加状态与空间解释 |
| 睡眠与中断 | 当前曲后、列表后和定时 | 计时预设、队列指定项停止、通知状态 | 保留现有时钟，测试多种停止条件相遇时谁先结束 |

## 三条设计约定

- **同一首歌会有不同身份。** 音量和歌词校准跟录音，拖序和“这一次播完就停”跟入队项，耳机 EQ 跟实际输出，线路凭据跟账号。把这四者混在一起，待播再好看也容易播错。
- **先确定是谁在操作。** 播放自动推进、用户手动浏览、用户正在编辑，三种状态下自动滚动的权限不同。歌词跟随与队列跟随应有相同的退出和返回习惯。
- **分清内容与装饰。** 有音频数据才画真实轮廓，有时间标签才跟唱，有完整副本才标离线，输出路径能确认才显示生效。暂缺数据时，仍能看到有依据的时间、标题和操作。

## 阅读范围与资料

- **Namida** 以 [15ec366](https://github.com/namidaco/namida/tree/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5) 的[版本声明][a--pubspec-yaml-1-5]为准，标记为 8.8.0 beta。官方[播放](https://docs.namida.app/features/playback/)、[个性化](https://docs.namida.app/settings/4-customization-settings/)、[索引](https://docs.namida.app/settings/2-indexer-settings/)及[服务器](https://docs.namida.app/features/media-servers/)说明帮助理解入口，网站会更新。遵守[项目 EULA](https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/LICENSE)，涉及[私有依赖](https://github.com/namidaco/namida/issues/37)只描述可见调用与交互。
- **NeriPlayer** 固定在[原提案所用的 8cc96c1](https://github.com/cwuom/NeriPlayer/tree/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299)，方便复核旧选择。已进入 Litz 的代码归属见[开源组件记录](../../open-source.md)。本轮没有新增代码移植。
- **Litz** 以 [5.2.3 的 ccaeed3](https://github.com/Tangzishun-Li/Litz-app/tree/ccaeed32a200d4f9219462f12f2d61102aad16a1) 对照实现和[现有测试](../../testing.md)。[原音乐与兴趣馆合案](https://github.com/Tangzishun-Li/Litz-app/blob/a77df4a7df7e8f6e15054ffc68fedc13945479dd/docs/music-and-interests.md)保留作历史依据。两个参考产品都用于逐项比较，不改变当前客户端、服务端或发布配置。

[n-libraryscreen-114-177]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/tab/library/LibraryScreen.kt#L114-L177
[a-ui-pages-home-page-102-140]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/home_page.dart#L102-L140
[a-controller-pinned-controller-20-45]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/pinned_controller.dart#L20-L45
[n-nowplayingpageswipe-9-42]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/nowplaying/NowPlayingPageSwipe.kt#L9-L42
[n-playerqueueorderpolicy-29-57]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/main/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerQueueOrderPolicy.kt#L29-L57
[l-order-1-51]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/PlayerQueueOrder.kt#L1-L51
[n-lyricfontscales-3-31]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/model/src/main/java/moe/ouom/neriplayer/data/model/settings/lyrics/LyricFontScales.kt#L3-L31
[n-settingssearchindex-36-104]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/tab/settings/page/SettingsSearchIndex.kt#L36-L104
[l-nas-317-337]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/NasMusic.kt#L317-L337
[l-nas-439-471]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/NasMusic.kt#L439-L471
[a--pubspec-yaml-1-5]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/pubspec.yaml#L1-L5
