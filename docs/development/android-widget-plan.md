# Android 桌面小组件设计与验收清单

[开发指南](README.md) · [界面规范](../design-system/README.md) · [刷新与提醒](../refresh.md) · [回归测试](../testing.md) · [隐私与备份](../privacy.md)

**本清单以 5.3.14（`ad8ff23e`）为对照。** 记账卡的扩展行为另列在第 4 节，升级测试需同时核对原版与扩展版。 最初 13 种小组件的适配改动已随 5.3.11 交付。此后加入了蜜蜂记账，当前应用共注册 14 个小组件。下面保留原 13 项的编号、布局意图和 D1–D11 问题索引，另列记账的兼容边界。

改一张卡时，先从第 2 节定位实现，按第 4 节选择场景，再对照第 7 节已有用例补证据。第 9 节留给系统桌面实测。这里的「已实现」指基线代码已有对应路径，「待验」指仍缺指定环境的证据，「待评估」指需要复现、确认需求后才能安排开发。清单本身不启动新一轮开发或发布。

## 1. 从旧方案到当前版本

| 时间点 | 能确认的变化 |
| --- | --- |
| 5.3.9 → 5.3.10 | 首次盘点来自 [`2dd69de`](https://github.com/Tangzishun-Li/Litz-app/commit/2dd69de427686991eac05d8676cc7122f87feb1d)。随后以 [`308ce74`](https://github.com/Tangzishun-Li/Litz-app/commit/308ce74fe2a5336ef5bbe158bf9034f170ce9401) 为开发起点，需保护新增的额度及 RSS 提醒。 |
| [小组件 #76](https://github.com/Tangzishun-Li/Litz-app/pull/76) | 分支提交 `de6942ac` 完成 13 种卡的尺寸适配、刷新反馈、配置与合成图册。[分支检查](https://github.com/Tangzishun-Li/Litz-app/actions/runs/51439862245) 记录当时的托管结果。 |
| [5.3.11 集成 #80](https://github.com/Tangzishun-Li/Litz-app/pull/80) | 集成了 #76 和设备、额度等改动，补充旧请求拒收、RSS 行点击、局部刷新和工作合并测试。[候选检查](https://github.com/Tangzishun-Li/Litz-app/actions/runs/51576905518) 对应 `20e01f81`，合并提交为 `8ca0e024`。详见 [5.3.11 说明](../releases/5.3.11.md)。 |
| 5.3.12 → 5.3.14 | [图标切换](../releases/5.3.12.md) 保留统一主界面入口。[提醒记录](../releases/5.3.13.md) 补充通知回看。[#96](https://github.com/Tangzishun-Li/Litz-app/pull/96) 引入蜜蜂记账卡。[5.3.14 说明](../releases/5.3.14.md) 和[主线检查](https://github.com/Tangzishun-Li/Litz-app/actions/runs/51935825871) 对应现行基线。 |

这些记录可以复用。后续改动按实际差异复测，记录对应提交和设备。不能从托管检查成功推断厂商桌面或真实账号也通过。

## 2. 现有组件与入口

### 2.1 从系统登记定位实现

[Manifest](../../app/src/main/AndroidManifest.xml) 中同时声明 `APPWIDGET_UPDATE` 和 `android.appwidget.provider` 的接收器各算一项。下表先写 `minWidth × minHeight`，再写 `minResizeWidth × minResizeHeight`，单位为 dp。「—」表示 XML 未单列缩放下限。所有卡均支持横向和纵向调整，实际可拖到的尺寸由桌面决定。

| 原编号 | 功能与接收器 | 规格文件 | 标称最小 / 缩放下限 | 目标网格 |
| --- | --- | --- | --- | --- |
| 1 | 设备监控 [`RemoteWidgetReceiver`](../../app/src/main/java/site/litzs/pulse/widget/RemoteWidgetReceiver.kt) | [widget_remote_info](../../app/src/main/res/xml/widget_remote_info.xml) | 250×110 / — | 4×2 |
| 2 | AI 订阅仪表 [`QuotaWidgetProvider`](../../app/src/main/java/site/litzs/pulse/widget/QuotaWidgetProvider.kt) | [widget_quota_info](../../app/src/main/res/xml/widget_quota_info.xml) | 180×90 / — | 4×2 |
| 3 | 节点流量 [`TrafficCard`](../../app/src/main/java/site/litzs/pulse/widget/ShelfCards.kt) | [widget_traffic](../../app/src/main/res/xml/widget_traffic.xml) | 120×72 / — | 4×2 |
| 4 | 套餐余量 · 多订阅 [`TrafficGroupCard`](../../app/src/main/java/site/litzs/pulse/widget/ShelfCards.kt) | [widget_traffic_group](../../app/src/main/res/xml/widget_traffic_group.xml) | 160×105 / — | 4×2 |
| 5 | 订阅动态 [`RssCard`](../../app/src/main/java/site/litzs/pulse/widget/ShelfCards.kt) | [widget_rss](../../app/src/main/res/xml/widget_rss.xml) | 120×72 / — | 4×2 |
| 6 | 音乐入库 [`MusicCard`](../../app/src/main/java/site/litzs/pulse/widget/ShelfCards.kt) | [widget_music](../../app/src/main/res/xml/widget_music.xml) | 120×72 / — | 4×2 |
| 7 | 继续阅读 [`ReadingCard`](../../app/src/main/java/site/litzs/pulse/widget/ShelfCards.kt) | [widget_reading](../../app/src/main/res/xml/widget_reading.xml) | 120×72 / — | 4×2 |
| 8 | 最新文章 [`ReaderCardProvider`](../../app/src/main/java/site/litzs/pulse/rss/ReaderCards.kt) | [widget_rss_articles](../../app/src/main/res/xml/widget_rss_articles.xml) | 132×72 / 110×60 | 4×2 |
| 9 | 唱片封面 [`AlbumCard`](../../app/src/main/java/site/litzs/pulse/widget/RecordCards.kt) | [card_sleeve](../../app/src/main/res/xml/card_sleeve.xml) | 240×112 / 208×102 | 4×2 |
| 10 | 同步歌词 [`LyricCard`](../../app/src/main/java/site/litzs/pulse/widget/RecordCards.kt) | [card_words](../../app/src/main/res/xml/card_words.xml) | 240×112 / 208×102 | 4×2 |
| 11 | 随身听 [`PlaybackCard`](../../app/src/main/java/site/litzs/pulse/widget/PlaybackCard.kt) | [widget_player](../../app/src/main/res/xml/widget_player.xml) | 214×52 / 185×48 | 4×1 |
| 12 | 自有节点 · 双行流量 [`OwnedTrafficCard`](../../app/src/main/java/site/litzs/pulse/widget/OwnedCards.kt) | [widget_owned_traffic](../../app/src/main/res/xml/widget_owned_traffic.xml) | 242×110 / 176×88 | 4×2 |
| 13 | 巡检与备份 [`OpsWidget`](../../app/src/main/java/site/litzs/pulse/ops/OpsWidget.kt) | [widget_ops](../../app/src/main/res/xml/widget_ops.xml) | 180×90 / 140×70 | 4×2 |
| 后增 | 蜜蜂记账 · 快速记一笔 [`BeeWidget`](../../app/src/main/java/site/litzs/pulse/widget/BeeWidget.kt) | [widget_bee](../../app/src/main/res/xml/widget_bee.xml) | 180×100 / 160×98 | 3×2 |

设备卡在清单里使用应用名 Litz。设备的六个样式、阅读的四个样式均共用各自的接收器。`ShelfTouch`、`QuotaRefreshReceiver`、`ClockChanged`、`ReadingPin`、`PinnedFaceReceiver` 是辅助入口。快捷设置磁贴和应用内的时间卡也不计入上表。

### 2.2 配置保存在什么范围

[小组件库](../../app/src/main/java/site/litzs/pulse/widget/WidgetLibrary.kt) 有「样式库」「已在桌面」「刷新计划」三个入口。先分清配置跟随卡片、账号还是模块，再用第二张卡检查作用范围。

- **设备卡**是当前唯一在规格 XML 声明 `android:configure` 的卡。系统通过 [`WidgetOptions`](../../app/src/main/java/site/litzs/pulse/widget/WidgetOptions.kt) 配置，库内通过 `CardEditor` 编辑。按实例保存样式、设备、标题和装饰。保留 `face_confirmed` 及 [`PinnedFaceReceiver` 的添加回执](../../app/src/main/java/site/litzs/pulse/widget/WidgetGallerySupport.kt)。
- **阅读卡**通过 [`EditReadingWidget` 和 `ReadingPin`](../../app/src/main/java/site/litzs/pulse/widget/ReadingEditor.kt) 保存 `reading-cards` 里的书目、批注、展示方式与明细。删除一个实例只清它自己的设置。
- **文章卡**从小组件库进入 [RSS 阅读的卡片设置](../../app/src/main/java/site/litzs/pulse/ui/ReaderControls.kt)。筛选、标题开关和数量上限按账号保存。验收要检查同一账号下的多张卡一起更新，以及切换账号后旧内容和旧点击目标失效。
- **音乐卡**共用 `hide-song`。唱片和歌词可另存 `hide-record-$id`、`detail-record-$id`，随身听可另存 `detail-playback-$id`。旧实例缺少明细键时沿用原版。
- **流量卡**在库内按实例选择单个套餐或套餐组。自有节点在 [`OwnedEditor`](../../app/src/main/java/site/litzs/pulse/widget/OwnedEditor.kt) 选择顺序，同时校验归属。巡检开关跟随巡检设置，AI 额度和提醒跟随订阅与刷新设置。
- **记账卡**在 5.3.14 可逐张选隐藏、收支、预算或净值。扩展版保留这四项的编号，追加今日、打卡、消费、常用、最近和计划，仍共用同一接收器。切换本机账本时检查各卡同步切换。停用模块会重置显示授权，重新启用后默认隐藏金额。

## 3. 旧方案问题索引

下表沿用原编号，方便复查旧报告。每行把已经落地的修改与仍应观察的现象分开。没有复现证据时，不把历史风险登记为当前缺陷。

| 编号 | 5.3.14 已有实现 | 待验或待评估 |
| --- | --- | --- |
| D1 停用后找不到卡 | `widgetModuleHealth`、`DisabledCardRow` 和停用预览保留管理入口，提供设置和系统桌面移除说明。 | 停用、重启、重新启用后核对原位、实例 ID 和配置。实际移除在系统桌面执行。 |
| D2 巡检窄卡 | `opsWidgetLayoutKind` 按宽、高、字号选择紧凑、常规、大卡三种布局。 | 140×70 大字下同时核对失败、待更新、备份异常与按钮，观察厂商内边距。 |
| D3 文章卡固定行高 | `readerCardPlan` 计算可用行数，区分紧凑布局、静态行和可滚动集合。已有缩放下限、说明及预览。 | 110×60 是现行声明的缩放下限。与原 132×72 样例分开验，补旧系统静态行和实际桌面滚动。 |
| D4 随身听挤压 | `playbackCardLayout` 按宽高和字号计算文本，窄卡改用紧凑布局，仍保留三键。 | 在 185×48 检查长歌名、加载、错误和三个键的可用性，避免按旧设想直接删上一首。 |
| D5 编辑与刷新触区 | 设备卡绘制可见按钮，Glance 叠加带文字的动作区。[共享布局](../../app/src/main/res/layout/shelf_widget.xml) 给编辑与刷新区设置说明，均高 48dp。 | 按实际屏幕核对图标、触区、朗读顺序和误触，单测不能证明所有卡都满足 48dp 目标。 |
| D6 多尺寸不一致 | 多个 `RemoteViews` 接收器共用 `sizedLayouts`，设备卡使用 Glance 的 `SizeMode.Exact`。 | 重放空尺寸、异常值、折叠旋转和多实例，记录桌面回传值及实际显示值。记账卡另查。 |
| D7 配置页固定比例 | 设备卡编辑和已装卡预览可读取实例尺寸。`FeatureCard` 等样例仍有固定比例。 | 先比较样例与实际卡。若差异导致误选，再评估按实例补预览的范围。 |
| D8 对比度 | 保留既有配色及状态文字，部分样式使用固定底色。 | 补浅、深、复杂壁纸及高对比度下的可读性记录。增加底色或夜间配色需明确受影响样式。 |
| D9 手动刷新无反馈 | `WidgetRefresh` 区分更新中、失败、陈旧等情况，文章卡使用自己的后台刷新与成功时间。 | 分别查慢响应、重复点击、无变化与部分失败。确认旧值不会被标成刚刚成功。 |
| D10 规格缺项 | 第 2 节列出当前声明。部分卡仍只提供预览图或未单列缩放下限。 | 先记录系统列表里的标签、说明、默认跨度与实际可缩尺寸。仅对有问题的规格评估修改。 |
| D11 验收不足 | 已有 JVM 几何和状态测试、合成图册、部分真实 `AppWidgetHost` 绑定与点击用例。 | 仍缺全体接收器在不同系统桌面上的完整生命周期证据，按第 7、9 节补测。 |

## 4. 逐卡设计与验收场景

先核对原有信息、配色和操作。窄卡重排关键内容，常规卡保留原有层次，宽高有余量才增加明细。以下描述是验收目标，实际可见项要用对应状态、字号和尺寸的证据确认。

### 1　设备监控

- 逐一覆盖 [`WidgetPlate`](../../app/src/main/java/site/litzs/pulse/widget/WidgetPlate.kt) 的 `ORBIT` 双环、`PAPER` 纸面、`TERMINAL` 刻度、`GRAPH` 曲线、`BLOCKS` 拼块、`TABLE` 表格。分别选择 1、3、6 台设备，保留标题、装饰和选择顺序。
- 窄卡优先设备名、CPU、内存和采样状态，空间不足时保留设备数提示。普通卡保持多台可比较，宽卡再核对磁盘、曲线和电脑状态。缺失指标显示不可用，真实 0 保留。
- 点击主体进设备或设置。单台电脑在工具可用时核对「采样」，其他配置核对「刷新」。检查编辑入口与读数互不遮挡，拒收较旧数据时快照和成功时间均不前移。

### 2　AI 订阅仪表

- [`QuotaPlate`](../../app/src/main/java/site/litzs/pulse/widget/QuotaPlate.kt) 的窄卡要能分清额度周期、百分比或余额。常规卡看单服务多周期与多服务布局，宽卡用 7 项和超过 7 项的合成样本验证容量与数量提示。
- 核对 0%、未知、未来时间、已重置、失败、陈旧和没有可见订阅。Codex 读数超过 2 小时、其他供应商超过 24 小时按过期处理。不能把「上次余额」显示为当前余额。
- 主体进入 AI 或设置。有可更新的数据源时才显示手动刷新入口。另按第 6 节核对低余量提醒。

### 3　节点流量

- [`TrafficPlate`](../../app/src/main/java/site/litzs/pulse/widget/TrafficPlate.kt) 先保留选定套餐的名称、剩余量和到期状态。常规卡检查百分比、进度条、采样时刻，宽高足够时最多再显示 3 个节点摘要。
- 宽度在 166dp 两侧各测一次，检查编辑入口出现与隐藏后主点击和右侧刷新仍可达。失败、过期和真正用尽要能分辨。

### 4　套餐余量 · 多订阅

- 按不同顺序勾选 1、2、4、6 项。未勾选时跟随列表。窄卡保留可读项目和剩余数量提示。常规卡按空间排一列或两列。宽卡核对到期、进度及顺序。
- 分别更换单套餐卡和组合卡的选择，确保实例不串。空列表提示添加，删除某个套餐后核对失效选择与其他实例。

### 5　订阅动态

- 这是 RSS 维护卡。窄卡优先未读总数、异常源与同步状态，常规卡核对服务就绪数和分类未读，宽卡再检查分类条、视频来源和时间。
- 打开维护页或刷新统计不应隐式标记文章已读。服务不可用、同步失败和从未采样要与零未读分开。与第 8 项分别停用、启用。

### 6　音乐入库

- 窄卡先看排队、入库中或已完成数。常规卡查失败数与飞牛连接状态，宽卡再看当前任务及更新时间。
- 点击打开音乐，刷新读取队列。用「已排队但尚未完成」和「失败后重试」区分状态。开启隐藏歌曲后检查位图及无障碍描述均不出现曲名。

### 7　继续阅读

- [`BookWidgets`](../../app/src/main/java/site/litzs/pulse/widget/BookWidgets.kt) 的四种样式分别建立实例。续读保留标题与进度，摘录保留原文节选和出处，七日足迹保留时长及七天分布，追更显示已有新章的公开书目和最新章节。点击追更卡进入追更书架，检查无更新、查更失败和隐私切换，不新增联网任务。放大后核对封面、更多正文、日期与可选明细。
- 分别点击两本不同的书、书内摘录与七日足迹，核对续读位置、批注定位或书房入口。删除批注、书目不存在、文件夹隐藏时不能误开其他书或展示私密内容。阅读卡不提供网络刷新按钮。

### 8　最新文章

- 默认仅统计，旧版只开启标题时不显示摘要。切换到标题和摘要，核对摘要、正文、缓存全文的顺序，以及开头只有社区标签的条目。旧账号切换、撤销摘要、停用后不能保留旧节选。
- 按来源、分类、文件夹、未读、星标分别筛选。对 320×140、365×180 和 1.7 倍系统字号，检查长标题换行、摘要分配、行完整性与紧凑卡点击。API 31 及以上的非紧凑实时列表用集合滚动。旧系统和静态预览按可用空间展示。5 或 15 条是列表上限。
- 在实际宿主点击第 6、15 条，再重排同名文章、切号、撤权或停用。无效旧行只能回普通入口，不能打开错误文章。无变化的成功同步保持滚动位置。变更已读或星标后核对对应行与目标。
- 已配置且启用的常规卡有「刷新」入口。检查 3 秒内重复点击、较慢任务在途时再次点击、超时后重试和部分来源失败。失败不能推进上次成功时间，不能覆盖并行的较新成功结果。

### 9　唱片封面

- 用真实布局及 [紧凑布局](../../app/src/main/res/layout/card_sleeve_compact.xml) 核对 208×102、240×112 和 340×150。窄卡重排封面、曲名、歌手、徽标与控制区，宽卡核对专辑或附加明细。
- 保留上一首、播放或暂停、下一首。分别检查有封面、无封面、加载、空队列、暂停、错误和隐藏歌曲。禁止因刷新或拖动而开始播放。

### 10　同步歌词

- 在 [歌词布局](../../app/src/main/res/layout/card_words.xml) 放入长短不一的合成文本。窄卡先保证当前行、歌曲标识和三键。放大后核对下一行及可选明细。无歌词时回退到允许展示的曲目信息。
- 切换歌曲与行号时不显示前一首内容。单卡隐藏和全局隐藏分别核验，检查歌词、封面及无障碍描述。只重绘时沿用已有会话和缓存。

### 11　随身听

- 宽度小于 236dp 使用 [紧凑布局](../../app/src/main/res/layout/now_listening_compact.xml)。185×48 和 214×52 下保留曲名及三个 48dp 宽的按键。加宽后核对歌手、队列序号、唱片图与可选明细。
- 主体打开音乐，按键沿用 `TRANSPORT_PREVIOUS`、`TRANSPORT_TOGGLE`、`TRANSPORT_NEXT`。检查长标题、缓冲、失败、无歌曲和停用时的文案。重绘不建立新播放会话。

### 12　自有节点 · 双行流量

- [`OwnedArtwork`](../../app/src/main/java/site/litzs/pulse/widget/OwnedArtwork.kt) 在 176×88 保留名称、合计与过期提示，242×110 及更大尺寸再核对上下行和采样时间。最多两行。
- 区分尚未配置、明确保存空选择（跟随前两台）与手选顺序。测试节点缺失、无采样、归属不符和失败。`OwnedExpiry` 只按缓存重绘，不能触发网络请求。

### 13　巡检与备份

- [紧凑卡](../../app/src/main/res/layout/ops_widget_compact.xml) 在 140×70 保留状态和最关键的提示。常规卡检查主机状态、失败原因或事件。[大卡](../../app/src/main/res/layout/ops_widget_large.xml) 核对 NAS 容量、备份失败、待传和空书库。
- 分开构造正常、过期、未授权、刷新失败、备份异常和已关闭。核对主体与刷新按钮的目标。刷新中保留上次结果，状态未知时不能显示正常。

### 后增　蜜蜂记账

原 13 项图册不含此卡。另以 [`widget_bee`](../../app/src/main/res/layout/widget_bee.xml) 核验 160×98、180×100 和 3×2。在两本合成账本中放入不同的分类和金额，分别添加两张卡。用一张保持默认隐藏，另一张逐项切换，核对[卡片配置与绘制](../../app/src/main/java/site/litzs/pulse/widget/BeeWidget.kt)、[打开目标](../../app/src/main/java/site/litzs/pulse/beecount/BeeLocalDesk.kt)和[记账说明](../beecount.md)。所有模式都从本机读取。桌面不应获得账本名、备注、内部标识或完整流水，也不应为显示卡片访问云端。

| 显示方式 | 桌面可见范围 | 点卡片主体后核对 |
|---|---|---|
| 隐藏 | 遮罩或验证提示 | 本机记账入口，锁开启时先验证身份 |
| 收支 | 本期结余、收入与支出 | 本期统计流水 |
| 预算 | 预算剩余和已用，或未设置提示 | 当前账期预算 |
| 净值 | 净资产、资产和负债 | 资产页 |
| 今日 | 当天计入统计的收支金额与当天全部流水笔数 | 今日流水 |
| 打卡 | 连续天数、近 28 天记录天数和当天状态 | 当天日历 |
| 消费 | 近 30 天支出，另比较最近 7 天与前 7 天 | 近 30 天支出统计 |
| 常用 | 近 90 天常用支出分类名，最多 3 项 | 打开录入页，不自动记账 |
| 最近 | 最近一笔计入统计的收支类型、金额和时间，或空状态 | 按最近顺序打开统计流水 |
| 计划 | 下次日期和启用计划数，或空状态 | 周期计划 |

- 从 5.3.14 直接升级，保存原 4 项的实例与选择。对照「常用」和「最近」明确允许展示的分类名或交易摘要。未授权卡片不能沿用另一张卡的内容。
- 单独点快捷按钮，核对当前账本和分类后再保存。「常用」可预填当前账本的首个常用支出分类。清空数据或隐藏金额后，旧点击不得带出原分类。
- 开启隐藏金额时检查两张卡都不再展示选定的摘要。另测刷新途中开启记账锁、退出模块和停用后再启用。开启锁后清除已选摘要，迟到的刷新不能重新显示金额。关闭锁后须重新选择。核对桌面文字和无障碍朗读。

## 5. 跨组件设计约束

### 5.1 尺寸和字体

- [`sizedLayouts`](../../app/src/main/java/site/litzs/pulse/widget/ShelfCards.kt) 在 API 31 及以上优先读 `OPTION_APPWIDGET_SIZES`。没有有效集合时，使用最小、最大宽高组合回退。旧系统保留横竖布局。
- [`WidgetSizing`](../../app/src/main/java/site/litzs/pulse/widget/Board.kt) 去除无效、重复尺寸，最多保留 4 个变体并分摊位图预算。[Glance 设备卡](../../app/src/main/java/site/litzs/pulse/widget/RemoteWidget.kt) 另用实际尺寸绘制。不要把整张截图缩成小字，也不要仅按字号删除主要信息或操作。
- 除规格表中的各自边界，再用 132×72、154×88、250×110、320×140、340×150、365×180、365×220、411×270 等样本覆盖断点。桌面支持时对应检查 1×2、2×1、2×2、4×1、4×2、4×3、5×2。不能放置的尺寸记为宿主限制。
- 字体倍率按 1.0、1.3、1.7、2.0 分组。样本至少含 18 字中文标题、长歌手名或来源、0%、100%、999.9、大余额、缺失值和长时间戳。优先检查字号变化前后相邻状态之间的重叠与截断。

### 5.2 外观与无障碍

沿用原有字体、配色、圆角与各面特征。浅色、深色及复杂壁纸分别配合系统明暗模式检查，记录最难辨认的文字、背景及实测对比度。错误、陈旧和过期要有文字。必要时评估增加底色，保留用户原有选择。检查 TalkBack 顺序、图标朗读、RTL、圆角安全区与相邻误触。独立操作区以 48×48dp 为验收目标。记录实际可点范围和宿主限制，不能只看图标大小。

### 5.3 状态与隐私

| 输入或操作 | 观察点 |
| --- | --- |
| 新鲜数据、真实零、空结果 | 显示来源允许的时间和数值。缺失用占位，空列表给出选设备、添加套餐、选书或开启订阅的入口。 |
| 更新中、连续点击 | 保留合法旧值并给出状态反馈。相同请求避免重复工作，不改变用户设定的频率。 |
| 超时、失败、断网、陈旧 | 显示上次记录、时间或原因，确认可重试。失败不得制造新鲜时间或虚假恢复。 |
| 未绑定、切换账号、撤权 | 隐藏旧账号内容。旧点击和迟到回执不能跨账号生效。 |
| 停用、重启、重新启用 | 保留实例与允许保留的配置，停止相关工作并安全清理敏感缓存。重启后禁止复活旧请求、旧文章或记账显示授权。 |
| 隐藏歌曲、标题或私有书目 | 位图、文字、朗读、点击目标与配置预览都要检查。线上数据和真实账号不得进入公开截图或日志。 |

### 5.4 点击、重绘与后台刷新

把「仅改变尺寸」「系统请求更新」「用户手动刷新」分开测试。三者的网络行为不同。

| 触发 | 应保留的路径 |
| --- | --- |
| 改尺寸、字体、显示偏好 | 读取当前账号允许查看的缓存重排。禁止新增远程请求、轮询或播放。保留到期时的本地重绘机制。 |
| 系统更新设备卡或通用卡 | 设备、通用和额度卡按已有路径核对刷新计划。不能因为重绘改变用户频率或额外创建并行周期任务。 |
| 通用卡点刷新 | `ShelfTouch` 检查模块和已安装实例，按模块交给 `ShelfWorker`。流量卡至少宽 166dp 时另有编辑入口。阅读卡没有此按钮。 |
| 设备卡点刷新或采样 | [`RemoteWidgetActions`](../../app/src/main/java/site/litzs/pulse/widget/RemoteWidgetActions.kt) 分开处理 `fleet` 和 `sample`。电脑采样与 [`PcSampleWorker`](../../app/src/main/java/site/litzs/pulse/widget/PcSampleWorker.kt) 协调，核对设备归属、在途任务和迟到结果。 |
| 文章卡点刷新 | `REFRESH_ARTICLES` 由 [`ReaderSchedule`](../../app/src/main/java/site/litzs/pulse/rss/ReaderSchedule.kt) 交给 `ReaderWidgetRefreshWorker`。广播不等待网络，不改原有周期和单源计划。 |
| 巡检更新 | `OPS_REDRAW` 与尺寸变化只重绘。`onUpdate` 和 `OPS_REFRESH` 在模块、巡检已启用时可进入一次有超时限制的刷新。不能让重绘广播触发下一轮请求。 |
| 到期与时钟变化 | `OwnedExpiry` 和额度的 `redraw` 分支只更新显示。[`ClockChanged`](../../app/src/main/java/site/litzs/pulse/widget/SourceSchedule.kt) 处理校时与时区变化，另核对单源计划和提醒时刻。 |

## 6. 跨版本兼容

### 6.1 保住旧实例和点击目标

1. 保持 `site.litzs.pulse`、接收器类名、导出与权限边界、配置入口和旧偏好键。对已固定的卡直接覆盖升级，禁止用卸载、清数据或重新配对规避迁移。更换图标后仍要能从旧卡打开应用。
2. 检查旧 `PendingIntent`、`ReadingPin`、`PinnedFaceReceiver`、`ShelfTouch` 和播放动作。设备的旧动作仍要通过模块、绑定和 `legacyEnabled` 等适用检查。禁用的动作不能因接受旧格式而重新获权。
3. 兼容 `ReaderCards.consume` 接收的旧 `RSS_INBOX` 入口及 `rss-reader-glance` 偏好。当前集合行通过宿主模板与行目标配合。用已失效目标重复点按，确认不会打开另一个账号的内容。
4. 用两张卡分别更改配置、取消、移除、重新添加。面对已删除实例的延迟回执，核对接收器归属与当前 ID，不能把旧选择写到另一张卡。

### 6.2 5.3.10 以来的提醒与调度

- [`PlanEditor.kt` 的 `QuotaAlertEntry`](../../app/src/main/java/site/litzs/pulse/widget/PlanEditor.kt) 保留通知权限检查、1–100 的阈值校验与提醒记录。保存后重新核对计划。启用提醒且非「仅手动」时才从此处请求立即刷新。
- [`RefreshPlan.QUOTA.installed`](../../app/src/main/java/site/litzs/pulse/widget/RefreshPlan.kt) 把已启用低余量提醒视为刷新需求。删掉最后一张 AI 卡后仍应遵守现有提醒计划。仅手动、停用、无提醒时另核对是否应撤销工作。
- [`QuotaRefreshReceiver` 与 `QuotaRefreshWorker`](../../app/src/main/java/site/litzs/pulse/widget/QuotaRefreshWorker.kt) 处理手动请求及反馈。`redraw` 不调用 [`QuotaAlerts.evaluate`](../../app/src/main/java/site/litzs/pulse/data/QuotaAlerts.kt)，不能仅凭重置重绘发提醒。真正刷新后核查同账号、同窗口的有效读数与恢复去重。
- 开机、改时区、修改精确闹钟权限后核对 [`ReaderAlarm`](../../app/src/main/java/site/litzs/pulse/rss/ReaderReminders.kt)。保留 `RECEIVE_BOOT_COMPLETED`、`SCHEDULE_EXACT_ALARM` 与接收器声明。检查 RSS 定时提醒、巡检故障与恢复、渠道关闭、拒绝通知和模块停用。
- 修改共用调度时，记录涉及的模块和调用方，分别核对刷新任务、提醒记录与系统实际通知。不能仅靠收到一条通知判定所有路径正常。

## 7. 已有验证与证据缺口

### 7.1 按风险选用例

| 验证对象 | 已有证据入口 | 仍需另验 |
| --- | --- | --- |
| 布局与配置 | [`WidgetChoicesTest`](../../app/src/test/java/site/litzs/pulse/WidgetChoicesTest.kt) 覆盖旧配置、阅读三面、音乐、文章、预览比例与停用实例。[`WidgetDataCardsTest`](../../app/src/test/java/site/litzs/pulse/WidgetDataCardsTest.kt) 覆盖尺寸变体、预算、缺失值、反馈与重复点击。 | 宿主实际分配尺寸、系统大字、配置页可滚动性。 |
| 设备、额度与巡检 | [`FeedAndWidgetTest`](../../app/src/androidTest/java/site/litzs/pulse/FeedAndWidgetTest.kt) 检查设备六面与绘图预算。[`QuotaStorageTest`](../../app/src/androidTest/java/site/litzs/pulse/QuotaStorageTest.kt) 涵盖拒收、采样合并、巡检布局和大字文本。[`QuotaFormatTest`](../../app/src/test/java/site/litzs/pulse/QuotaFormatTest.kt) 检查过期边界。 | 真实桌面回调、最后一张卡删除、时钟和提醒权限变化。 |
| 自有节点和阅读 | [`VisualChecks`](../../app/src/androidTest/java/site/litzs/pulse/VisualChecks.kt) 绑定两张自有节点卡独立配置。[`ReadingWidgetTest`](../../app/src/androidTest/java/site/litzs/pulse/ReadingWidgetTest.kt) 覆盖多本书与独立点击。 | 厂商桌面的添加、取消、移除和旧实例直升。 |
| 三张播放卡 | [`MusicShelfUiTest`](../../app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt) 检查最小尺寸、大字、三键可点击、隐私与缓存重绘。 | 实际桌面点击边界、播放会话恢复及系统控件并用。 |
| 文章卡 | [`RssWorkflowTest`](../../app/src/androidTest/java/site/litzs/pulse/RssWorkflowTest.kt) 覆盖滚动宿主行点击、重排和旧目标、部分失败、后台工作合并与撤权。 | 旧 API 静态行、厂商桌面的滚动、刷新后位置和切号。 |
| 巡检文案与页面 | [`OpsPresentationTest`](../../app/src/test/java/site/litzs/pulse/ops/OpsPresentationTest.kt) 和 [`OpsUiTest`](../../app/src/androidTest/java/site/litzs/pulse/ops/OpsUiTest.kt) 覆盖文案与应用内交互。 | 桌面卡布局另查 `QuotaStorageTest` 与合成图册，通知到达另查设备。 |

### 7.2 如何读图册和测试记录

- 在 [`test-plan.py`](../../.github/scripts/test-plan.py) 确认类和方法注册，再看 [`android-launch.sh`](../../.github/scripts/android-launch.sh) 的实际调用、参数和宿主授权。`workspace` 的 `tools`、`widgets` 和 `screens` 各有职责，`widgets` 只包含 `ReadingWidgetTest` 和 `VisualChecks`。阅读及音乐环境还会单独运行 RSS 用例。
- `bookWidgets=1` 用于相关绑定场景，`gallery=1` 用于合成图册。检查目标提交中的 [`GalleryTest.renderWidgetGallery`](../../app/src/androidTest/java/site/litzs/pulse/GalleryTest.kt) 是否执行。与 [`WidgetGalleryRenderer`](../../app/src/androidTest/java/site/litzs/pulse/WidgetGalleryRenderer.kt) 对照 `report-workspace` 附件下的 `gallery/widget-gallery-manifest.txt` 与 `widget-card-*.png`。
- 图册按 `Canvas` 或 `RemoteViews` 渲染原 13 类，包含设备六面、阅读三面、音乐三卡、字号 1.7 和若干刷新、失败、隐私与停用画面。图册只能证明对应样本。它不覆盖记账卡，也不能单独证明实际挂载、点击和宿主缩放成功。
- 界面快速预览仅用于查看所选页面。验收小组件时需要对应卡片的实测图和用例日志。跳过、无输出、附件过期或不同提交的图都要明确说明。

### 7.3 待补覆盖

- [ ] 对有改动的接收器，补齐 `onUpdate`、选项变化、删除一个实例、最后一个实例移除、停用与切号的真实宿主路径。按差异优先检查通用卡、额度、巡检和后增的记账卡。
- [ ] 在相同提交对照最小、常规、宽高三档和 1.0、1.7 字号，补全重点状态的合成图。记录使用的绘制器、系统版本和当时的宿主尺寸。
- [ ] 对未覆盖的权限撤回、旧动作、失败时序与配置恢复场景补最小回归。新增仪器测试类要登记并确认实际执行。新依赖按[开发约定](../../AGENTS.md)核对来源与许可。

## 8. 旧实施顺序如何使用

原先的 P0–P4 现在用来定位回归和安排复核，不代表五个待发布批次。只改一张卡时按受影响的部分选择。

**待开发候选（未排期）** 包括第 7 节缺少的宿主回归用例和记账卡图册样本。配置预览、对比度及尺寸规格是否需要进一步调整，取决于实际桌面复现结果。原 13 项按组件留档，不逐项立项。

| 原阶段 | 优先核对 | 判定依据 |
| --- | --- | --- |
| P0 共用行为 | D1、D5、D6，旧实例、尺寸、动作与刷新 | 旧配置保留，模块停用可管理，尺寸变化不意外发请求。 |
| P1 紧凑布局 | D2、D3、D4，兼看 D8、D9 | 巡检、文章、随身听在最小尺寸与大字下可辨认、可操作。 |
| P2 数据卡 | 设备、额度、两个流量套餐卡、订阅动态、音乐入库、自有节点 | 关键数据能区分新鲜、失败、过期、缺失和真实零。 |
| P3 富交互与配置 | D7，阅读、唱片、歌词、编辑页和每实例隐私 | 选书、编辑、返回和播放落到正确目标，其他实例不受意外影响。 |
| P4 交付证据 | D10、D11，规格、图册、系统桌面和升级 | 按候选提交完成适用检查，记录实测范围与未测项，保留历史失败。 |

## 9. 真机与系统桌面待验清单

以下项目用于填补合成场景以外的证据。优先复用同一提交已有的验证。每一项只在对应设备上核实后才标为完成。

- [ ] **添加与直升**。在系统列表和应用支持的添加入口分别操作，桌面允许时每类保留两张不同配置的卡。记录旧版本位置、实例和偏好，直接覆盖升级后逐一对照。
- [ ] **编辑与取消**。在 320dp 宽、小屏横向和大字下打开配置页，测试滚动、临时返回、确认、取消和回执。停用后核对设置入口和系统移除指引。
- [ ] **调整尺寸**。逐卡拖到可达下限，再调至常规、加宽、加高和横条。测试横竖切换、折叠和分屏，记录重排时的请求数及任务变化。
- [ ] **朗读与外观**。重复第 5 节的字级和壁纸组合，检查各点击区与朗读名称、圆角、背景对比、过长文本及关键数字。
- [ ] **断网与隐私**。回放断网、超时、部分失败、旧请求迟到、撤权和模块关闭再打开。检查缓存时间、后台工作和可见内容，没有旧账号或隐藏内容残留。
- [ ] **点击与反馈**。按类型检查主体、编辑、刷新、播放、续读、旧文章目标和记账入口。反复点按不重复发起相同工作，失败可重试。
- [ ] **跨模块回归**。测试提醒开关、删除最后一张额度卡、时间或时区改变、权限拒绝、通知渠道关闭、巡检恢复与 RSS 计划。核对提醒记录和实际通知。
- [ ] **环境说明**。分别标明 Android 15、Android 17 模拟器已跑的用例，以及 ColorOS 等真实桌面已测的部分。建议记录「提交与版本 · 卡片与样式 · 系统与桌面版本 · 尺寸与字号 · 合成输入 · 操作与预期 · 实际结果 · 证据与缺口」。

## 10. 后续修改时的取舍

保留用户已经选定的样式、主要信息和可达操作。先按实际尺寸重新排版，再考虑收起次要信息。颜色和字号调整要与原版并排核对。调整刷新反馈时，先在卡片内解决，涉及共享计划、授权或通知的变化再扩大验证范围。遇到未知数据、失效授权或旧点击目标时，优先保证隐私与正确跳转。

确认问题后用合成样例复现，注明关联编号和受影响的卡片。把开发变更、验收结果与发布决定分开记录。
