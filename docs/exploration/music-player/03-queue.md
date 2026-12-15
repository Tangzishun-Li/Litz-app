# 03　待播列表为什么顺手

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [波形与定位](02-seek.md) · 下一篇 [耳机与单曲设置](04-sound.md)

**一个容易忽略的差别**　用户在找第 80 项，此时第 3 项结束了。列表若自动把第 4 项送到眼前，即使动画流畅，用户也得重新找第 80 项。待播的第一条体验标准是分清“我在跟着播放看”和“我在自己翻”。

## 拆开顺滑的来源

| 环节 | 源码观察 | 设计解释 |
| --- | --- | --- |
| 当前项定位 | Namida [跟随判断][a-qf-19-65]先看是否处于跟随、是否在编辑，再在布局完成后检查当前项有没有离开舒适范围。自动跳项有单独处理 | 常规切歌时只要当前项仍好找，只改高亮。不会因为每首歌都换行而不停移动 |
| 手动离开 | [滚动状态和方向指示][a-qf-106-136]随当前位置更新。找不到目标时另有判断 | 给一个指向当前曲目的出口，用户决定何时回去 |
| 列表刷新 | [Namida 列表][a-mp-2510-2538]把当前索引的观察交给行，常规行有可用高度，混合项可按项计算。[列表构建][a-qs-395-433]把筛选态与原列表分开 | 切歌常见的变化只有旧行、新行和标题。播放进度不必驱动整张列表 |
| 拖动 | [代理行和边缘滚动][a-drag-746-824]给手指下的条目单独绘制位置，并给接近边缘的操作留缓冲。[插入空位][a-drag-914-983]由邻居让位 | 抓住的行始终贴手，空出来的位置提前说明松手结果 |
| 重排时的播放 | [NeriPlayer 的编辑状态][n-nowplayingqueuesheet-241-312]区分临时顺序、撤回和提交。[自动定位条件][n-nowplayingqueuesheet-152-225]避开多选和重排期间 | 等待松手再改播放顺序。用户长按时若恰好切歌，仍有机会确认实际在播哪一项 |
| 搜索 | [Namida 结果映射][a-qs-202-250]保留完整队列位置，匹配程度相同时重复项保留相对次序，[点选与定位][a-mc-290-338]把选中项放回原队列 | 搜索改变可见范围，原有的下一首不因筛选而被替换 |

## 先看 Litz 现状

[队列画面](../../screens/queue.png)与[队列实现][l-play-394-457]已有浅色当前行、序号长按、目标行变色、边缘滚动、移到下一首、移除、撤销、存歌单和交接。[顺序与随机映射][l-order-23-51]按每次加入的编号处理重复歌曲。[播放窗口][l-service-548-581]只把所需片段交给底层。保留这些基础。

**从截图能发现的改善点**　操作行里“当前曲目、撤销、存为歌单、续播交接、长按序号拖动”并排。第一排应优先回答“还要播几首、我离正在听的那首有多远”。建议把“存为歌单、续播交接、批量管理”放进更多，撤销只在可撤销时显出，首次拖动前在手柄附近提示。控制区收紧，颜色继续用 Litz 的海绿。

| 一行从左到右 | 平时 | 正在播放 | 正在拖动 |
| --- | --- | --- | --- |
| 序号与手柄 | 轻量序号，能点开移位菜单 | 播放标记和可朗读的序号 | 手指抓取点不变，按一次确认触感 |
| 封面与文字 | 固定图框、歌名、歌手，必要时显示现场版或来源 | 加强调色与可读状态，暂停时停动 | 提起整行，原位留下占位，周围行平移 |
| 行尾 | 下一首、更多，编辑态再露删除 | 防止把自己设成下一首 | 临时关闭播放和删除热区 |

### A　位置与当前项

- [ ] **Q01 · P0** 第一次进队列，让当前项上方留少量前文、下方多看几首。第一项和最后一项贴近边缘时不强行居中，不留大片空白。
- [ ] **Q02 · P0** 正常跟随时，当前项仍在易读区域只换标记。超出后只滚一次。可先比较上方约一成到下方七成的范围与“始终居中”，再用实机决定。
- [ ] **Q03 · P0** 用户拖动、快速滑动、拖滚动条、搜索或排序期间暂停自动跟随。手指离开仍保留浏览位置，露出“↑ 正在播放”或“↓ 正在播放”。
- [ ] **Q04 · P0** 点“正在播放”恢复跟随，连按不排队。离屏很远时直接定位后短动画，避免从第 9000 首逐行滚到第 3 首。
- [ ] **Q05 · P0** 用条目编号和可见偏移保留锚点。字体、队列高度、横竖屏变化或上方被插入一首歌后，原来的可见行仍在指下。
- [ ] **Q06 · P1** 正在播放、已暂停、切歌等待、当前项不可用四种行状态同时有文字或图形区别。读屏报出“第几项、共几项、曲名、版本、状态”，不每秒重复。

### B　抓取、让位、提交

- [ ] **Q07 · P0** 只在手柄长按启动重排，普通行上下滑仍滚动。抓起后形成单一浮动行，原图和文字不在列表里重影，手指按住行尾也不跳到中心。
- [ ] **Q08 · P0** 越过邻行中心才预览新落点，回划有小幅容差。先出现空位，再让邻居移动，保持被拖行高度。快速上下反复时不抖动、不写盘。
- [ ] **Q09 · P0** 边缘短暂停留才滚动，越靠边速度越快且有上限。手指停住仍能继续滚，离开边缘立刻停。首尾不可再滚时也能放下。
- [ ] **Q10 · P0** 松手只提交一次。返回、手势取消、原项已被另一端移除或列表被替换时撤销预览。提交失败还原，明确提示原因。
- [ ] **Q11 · P0** 拖动期间自然切到下一首，按提交时实际在播的条目计算新位置。不得跳回拖动前的一首，不重置位置，不自动恢复暂停。
- [ ] **Q12 · P0** 普通模式移动可见顺序，随机模式只改本次出场顺序。切回顺序、冷启动、存为歌单三步分别核对当前项和显示顺序。
- [ ] **Q13 · P0** 移除后给撤销，明确只改待播。撤销恢复原来那一次出现及其邻居，保留后续已开始播放的歌曲。删除当前项与清空全部需独立回归。
- [ ] **Q14 · P1** 提供“上移、下移、移到下一首、移到末尾”替代拖动。多选后批量移动保留原相对顺序，取消多选不改当前项。

### C　先找，再决定是否播放

- [ ] **Q15 · P1** 搜索只查本次队列。输入曲名、歌手、文件名或版本，匹配结果显示原序号，点定位回到原列表，点播放按钮才换歌。
- [ ] **Q16 · P1** 过滤时关闭跨行拖序，明确提示“退出搜索后排序”。清空搜索保持上一浏览位置，当前曲不在搜索结果也不中断播放。
- [ ] **Q17 · P1** 检验“下一首”和[接在上次插入之后](https://docs.namida.app/features/playback/#track-menu)的差别。连续点三首想按点选顺序听时，提供顺次追加，换队列后清除上次插入位置。
- [ ] **Q18 · P1** 允许在指定的某一次出现后停止。移动那一项时停止标记跟随，删除它时提示取消。与现有计时器同时开启时显示哪个条件先到先停。
- [ ] **Q19 · P2** 参考[历史队列页][a-ui-pages-queues-page-38-65]，先试“恢复上一份待播”与手动命名快照。清楚区分临时队列、保存歌单和个人听歌记录，记录关闭时不默默长期积累历史。
- [ ] **Q20 · P1** 在 20、1000、20000 项里各试一次搜索、快速甩动和边缘重排。检查[进度更新][l-service-841-854]不会触发整队重新计算顺序、重取封面或反复抢焦点。

## 可以照着走的反例

用 A₁、B、A₂、C、D 五项，其中 A₁ 和 A₂ 是同一录音的两次入队。正在播放 A₂ 的第 40 秒。单曲设置属于录音 A，播放位置和移动动作属于 A₂。

| 操作 | 应看到的顺序或结果 |
| --- | --- |
| 搜索 A | 两项，原序号为 1、3。定位第二项仍是 A₂，下一首仍为 C |
| 把 D 移到 A₂ 后 | A₁、B、A₂、D、C。音频不中断 |
| 删 A₁ | B、A₂、D、C。高亮移到第 2 项，时间连续 |
| 撤销后试拖 A₂ 到首位，再取消 | 恢复 A₁、B、A₂、D、C。没有第二次播放 A |
| 打开随机再冷启动 | 显示已保存的实际顺序，选中同一个 A₂，等待用户点继续 |
| 从队列回到原歌单 | 原歌单没有因为临时调序而被改写 |

这组用例同时检查[既有顺序洗牌来源](../../open-source.md)和旧提案要求的[重复项与续播回归](collection.md#两个容易漏掉的音乐回归场景)。

[回到总表](README.md) · 下一篇 [耳机与单曲设置](04-sound.md)

[a-qf-19-65]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/class/queue_scroll_follower.dart#L19-L65
[a-qf-106-136]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/class/queue_scroll_follower.dart#L106-L136
[a-mp-2510-2538]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L2510-L2538
[a-qs-395-433]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/base/queue_search.dart#L395-L433
[a-drag-746-824]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/custom_reorderable_list.dart#L746-L824
[a-drag-914-983]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/custom_reorderable_list.dart#L914-L983
[n-nowplayingqueuesheet-241-312]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/nowplaying/NowPlayingQueueSheet.kt#L241-L312
[n-nowplayingqueuesheet-152-225]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/nowplaying/NowPlayingQueueSheet.kt#L152-L225
[a-qs-202-250]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/base/queue_search.dart#L202-L250
[a-mc-290-338]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/miniplayer_controller.dart#L290-L338
[l-play-394-457]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt#L394-L457
[l-order-23-51]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/PlayerQueueOrder.kt#L23-L51
[l-service-548-581]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt#L548-L581
[a-ui-pages-queues-page-38-65]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/queues_page.dart#L38-L65
[l-service-841-854]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt#L841-L854
