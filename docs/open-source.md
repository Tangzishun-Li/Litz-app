# 代码来源与许可

Windows 和 Apple 芯片 Mac 的 Rust 桌面版随包提供[按目标平台汇总的许可与源码索引](../desktop/docs/open-source.md)。原生 Mac 菜单栏版和安卓应用继续保留各自的授权文件。

[回到首页](../README.md) · [构建说明](architecture.md#开发验证) · [APK 内的许可原文](../app/src/main/assets/licenses)

Litz 应用按 [GNU General Public License v3.0](../LICENSE) 发布。开发者为 [Tangzishun-Li](https://github.com/Tangzishun-Li)。每个公开版本附带指向对应 Git 标签下源码的链接，包含应用源文件、修改后的组件、Gradle Wrapper、依赖版本与构建说明。软件按许可证提供，不附带担保。再发布修改版本时请保留原有版权与许可声明，注明修改和日期，依照许可证向接收者提供相应源码。第三方独立作品保留各自条款。

## RSS 文章阅读

订阅树、文章列表和正文的分栏方式，以及来源摘要在文章中的位置，参考 [Tidings](https://github.com/fuxiaoai/tidings/tree/2d1a98f3e37a3f25ed815743e7abd5208bcf455f) 的[阅读界面](https://github.com/fuxiaoai/tidings/blob/2d1a98f3e37a3f25ed815743e7abd5208bcf455f/docs/screenshots/ai-summary-zh.webp)。该项目采用 [Apache-2.0](https://github.com/fuxiaoai/tidings/blob/2d1a98f3e37a3f25ed815743e7abd5208bcf455f/LICENSE)。Litz 使用现有的 Compose 和 egui 独立实现，未引入 Tidings 代码、图标、截图或服务。

2026-12-16，Litz 从 [Read You · Litz 0.16.2-litz.5](https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53) 移植阅读组件。上游为 [Read You](https://github.com/ReadYouApp/ReadYou)，版权归各自贡献者，按 [GPLv3](../app/src/main/assets/licenses/ReadYou-GPL-3.0.txt) 发布。核对发行源码归档的 SHA-256 为 `0a66256cda510336b3ab80460eb88f93c569be57296d97106fe6cc86608ad1af`。

独立 RSS 阅读继续对照上述修订的 ReadingPage、Metadata、PullToLoad、ReaderImagePage、TtsButton 和排版设置。在 Litz 中自行实现切篇、署名、原生插图、段落朗读控制与目录查找，沿用现有协议和组件，没有引入网页执行环境或新的第三方库。各项使用边界见[功能对照](rss-reader.md)。

在 [RSS 模块](../app/src/main/java/site/litzs/pulse/rss) 中，`ReadYouModel.kt` 从 `Timeline.kt` 和 `PersonalItem.kt` 适配分区、标记与喜好记录。`InterestEngine.kt` 沿用本机主题评分算法，改用 Litz 的账号和文章标识，限制候选范围。`ArticleMarkdown.kt` 使用应用现有的 CommonMark 与 jsoup，Markdown 转换不加载外部资源。[ArticleSwipe.kt](../app/src/main/java/site/litzs/pulse/ui/ArticleSwipe.kt) 移植松手触发与取消手势，适配 Litz 图标和账号偏好。`ReaderStyle.kt` 按原版导出格式单独实现白名单导入。修改记录见文件头。没有打包原应用、签名、更新器或个人配置。

同日从 `ReaderCompanion.kt`、`Timeline.kt` 和 `BriefRanking.kt` 适配[阅读助手](../app/src/main/java/site/litzs/pulse/rss/ReaderCompanion.kt)，改为使用当前 FreshRSS 登录和按次确认的公开候选评分。四个公开发现示例参考 `DiscoveryPage.kt`。最新文章、来源管理、正文、发现和设置沿用原版交互目标，按 Litz 设计规范重新实现。OPML、设置文件、Fever 及 Google Reader 兼容接口按数据格式独立实现。参见 [RSS 阅读指南](rss-reader.md)。

2026-12-17，图文列表和正文工具参考上述修订中的 ReaderLists、FeedIcon、TopBar、BottomBar 与 ReaderState。列表布局、来源头像回退、图片缓存和短文自动补全由 Litz 自行实现，未复制图标或插画，未引入新的运行依赖。

## 中文排版与交互

来源为 [HapeLee/legado-with-MD3 的 comic 分支固定修订](https://github.com/HapeLee/legado-with-MD3/tree/c42f954830ab2c36ca411dc75d88ccf590ab8ce1/app/src/main/java/io/legado/app/feature/reader/core)，感谢「阅读」及衍生项目的开发者。授权原文见 [Legado GPLv3](../app/src/main/assets/licenses/Legado-GPL-3.0.txt)。

2026-12-13 引入的文件保留原包路径 [io/legado/app/feature/reader/core](../app/src/main/java/io/legado/app/feature/reader/core)。以下 11 个文件在原内容前加了 3 行来源、许可与日期注释，算法实现未改动。

| 模块 | 上游文件 |
| --- | --- |
| 分页与断行 | `ReaderPaginator.kt`、`ChineseLineBreaker.kt`、`ReaderLayoutMath.kt` |
| 页面模型 | `ReaderPage.kt`、`ReaderBookmarkBadge.kt`、`ReaderEmphasisUnderlineRun.kt`、`ReaderTextBackgroundRun.kt`、`ReaderUnderlineRun.kt` |
| 样式 | `ReaderCharacterStyle.kt` |
| 交互 | `ReaderTapAction.kt`、`PullBookmarkGesture.kt` |

`ReaderParagraphDecoration.kt` 中的两个声明从上游 `ReaderChapterBlockMeasurer.kt` 提取。Litz 的 [排版适配](../app/src/main/java/site/litzs/pulse/reader/LegadoText.kt) 和 [原生页面](../app/src/main/java/site/litzs/pulse/ui/NativePaper.kt) 连接书库、章节缓存、手势和绘制。

## 规则订阅与搜索

2026-12-14 从[同一修订](https://github.com/HapeLee/legado-with-MD3/tree/c42f954830ab2c36ca411dc75d88ccf590ab8ce1/app/src/main/java/io/legado/app) 引入和适配以下 GPLv3 组件。具体修改见[应用中的原包目录](../app/src/main/java/io/legado/app)与各文件头。

| 上游 | Litz 中的用途与调整 |
| --- | --- |
| `RuleSub`、`RuleSubDao`、`RuleSubscriptionRepository`、`RuleSubViewModel`、`ListUiState`、`RuleSubScreen` | 保留订阅类型、搜索、多选、排序、编辑、地址查重和打开预览的操作。用加密的 [RuleStore](../app/src/main/java/site/litzs/pulse/reader/RuleStore.kt) 实现存储，接入 Litz 的导航、批量提交与卡片样式 |
| `BookSourceViewModel`、`RuleAnalyzer`、`AnalyzeByJSoup.ElementsSingle`、`AnalyzeUrl` | [清单导入与合并](../app/src/main/java/site/litzs/pulse/reader/RuleLinks.kt)、平衡括号分割、元素索引与范围、分页模板。调整了集合上限、异常和 DOM 处理，省略脚本执行 |
| `ReaderSearchMatcher`、`ReaderSemanticLocation`、`RegexDeadlineSequence`、`RegexTimeoutException`、`NoStackTraceException` | 复核搜索命中的正文位置，保留定位与超时工具。新正则检索和替换通过 RE2/J 执行 |

## EPUB 与其他格式

桌面 PDF 入口使用系统自带的 Windows.Data.Pdf 和 Core Graphics。绑定版本、来源与许可见[桌面组件清单](../desktop/docs/open-source.md)。

| 组件 | 使用与修改 | 许可 |
| --- | --- | --- |
| [Readium Kotlin Toolkit 3.3.0](https://github.com/readium/kotlin-toolkit/releases/tag/3.3.0) | 直接依赖 shared 和 streamer，以离线 HTTP 实现解析 EPUB 的出版物结构、元数据、目录、封面引用和阅读顺序。接入点为 [EpubLibrary.kt](../app/src/main/java/site/litzs/pulse/reader/EpubLibrary.kt) | [BSD 3-Clause](../app/src/main/assets/licenses/Readium-BSD-3-Clause.txt) |
| [foliate-js 固定修订](https://github.com/johnfactotum/foliate-js/tree/78914aef4466eb960965702401634c2cb348e9b1) | 内置[本机显示模块](../app/src/main/assets/reader/foliate)，保留 CFI、固定布局、检索、批注、FB2 与 MOBI 支持。适配本机资源、Readium 导航数据、章内页码及翻页时序，整合代码见 [paper.js](../app/src/main/assets/reader/paper.js)。[桌面书房](../desktop/src/pages/books/kindle.rs)参考同一修订的 mobi.js，以 Rust 实现未加密文档的定长记录、压缩文本和分段重排。新增长度校验与资源限制，只保留可见文字，不执行浏览器脚本。桌面许可清单随包附带原 MIT 声明 | [MIT](../app/src/main/assets/licenses/Foliate-js-MIT.txt) |
| [fflate](https://github.com/101arrowz/fflate) | 书籍压缩数据 | [MIT](../app/src/main/assets/licenses/fflate-MIT.txt) |
| [霞鹜文楷 v1.530](https://github.com/lxgw/LxgwWenKai/releases/tag/v1.530) | Regular、Medium 原始字库，资源文件名适配 Android | [SIL OFL 1.1](../app/src/main/assets/licenses/LXGWWenKai-OFL.txt) |
| [OpenCC-JS 1.4.2](https://www.npmjs.com/package/opencc-js/v/1.4.2) 与 [OpenCC](https://github.com/BYVoid/OpenCC) | 离线简繁转换 | [MIT](../app/src/main/assets/licenses/OpenCC-JS-MIT.txt)、[Apache 2.0](../app/src/main/assets/licenses/OpenCC-Apache.txt)、[其他声明](../app/src/main/assets/licenses/OpenCC-notices.txt) |
| [jsoup](https://jsoup.org/)、[RE2/J](https://github.com/google/re2j)、[CommonMark Java](https://github.com/commonmark/commonmark-java) | HTML、文本规则与 Markdown | [jsoup](../app/src/main/assets/licenses/Jsoup.txt) · [RE2/J](../app/src/main/assets/licenses/RE2J.txt) · [CommonMark](../app/src/main/assets/licenses/CommonMark.txt) |

AndroidX、Jetpack Compose、Kotlin、kotlinx、OkHttp、Okio、Coil 等依赖参见 [版本目录](../gradle/libs.versions.toml)、[模块构建文件](../app/build.gradle.kts) 和 [NOTICE](../app/src/main/assets/licenses/Litz-NOTICE.txt)。关于页提供离线许可原文和项目链接。应用图标的[设计与资源](brand/图标说明.md)和内置试读书的[生成材料](../tools/reading/north)在仓库中提供。

- [Media3 / ExoPlayer 与 MediaSession](https://developer.android.com/media/media3/session/background-playback) 负责播放、音频焦点和系统媒体控制。AndroidX 库按 Apache 2.0 许可提供。
- [AndroidX JavaScriptEngine](https://developer.android.com/develop/ui/views/layout/webapps/jsengine) 在支持的设备上隔离执行已授权的规则片段。AndroidX 运行库版本见模块构建文件。

## 音乐队列

2026-12-15，Litz 从 NeriPlayer 贡献者的 [PlayerQueueOrderPolicy.kt](https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/main/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerQueueOrderPolicy.kt) 移植顺序洗牌，并改编了[对应测试](https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/test/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerManagerShuffleQueueRemapTest.kt)。两者采用 [GPLv3](../LICENSE)。本地的 [PlayerQueueOrder.kt](../app/src/main/java/site/litzs/pulse/data/PlayerQueueOrder.kt) 按每次入队的独立编号恢复播放次序，把歌单与播放顺序分开，允许出现重复曲目。回归用例见 [PlaybackOrderTest.kt](../app/src/test/java/site/litzs/pulse/PlaybackOrderTest.kt)。

音乐首页、曲库和播放栏参考同一修订的资源库与播放交互。Litz 使用自己的 Compose 组件、Media3 服务、资料库与飞牛连接。没有引入第三方平台账号或认证数据。

## 外部程序

[蜜蜂记账](beecount.md)的 [Android 客户端](../app/src/main/java/site/litzs/pulse/beecount/)和 [Rust 桌面客户端](../desktop/src/pages/ledger/)独立实现本机多账本、周期记账、文件交换与小组件。云端接入依据 BeeCount Cloud [1.11.0 的 MCP 协议](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/docs/MCP.md)及该版本的[工具与资源定义](https://github.com/TNT-Likely/BeeCount-Cloud/tree/7335486757c5f30cfbe3eb6d3c640e39cb24800e/src/mcp)。具体权限与调用范围见[协议说明](beecount.md#协议与验收)。原版 App 和云端服务由用户单独取得。Litz 未复制或分发上游实现、图标或程序。服务使用条件见 [BeeCount Cloud 许可](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/LICENSE)。

原版资料迁移、账单 CSV、独立附件包及 Android 应用跳转参考 [BeeCount 4.2.0](https://github.com/TNT-Likely/BeeCount/tree/636cc7229b28f808da51fdeb6fe602cc9d1dc9e7) 的文件格式和入口，利用 Litz 原生组件独立实现。原版程序使用条件见 [BeeCount 许可](https://github.com/TNT-Likely/BeeCount/blob/636cc7229b28f808da51fdeb6fe602cc9d1dc9e7/LICENSE)。桌面端读取 gzip 附件用到的 flate2 随 Cargo 依赖一并登记。参考汇率可按需读取 [Frankfurter v2](https://frankfurter.dev/) 的公开数据，实际提供方和数据日期以应用内预览为准。

本机账本的[跨端加密流水同步](beecount.md#跨端加密流水同步)可选用用户自行配置的 HTTPS WebDAV 文件或 S3 兼容对象。该文件采用 Litz 自己的交换格式，不依赖 BeeCount Cloud。存储服务及对应账号由用户自行提供。

服务端镜像的 Python 依赖列在 [requirements.txt](../selfhost/requirements.txt)。可选的 [go-music-dl](https://github.com/guohuiyuan/go-music-dl) 通过单独的容器运行。RustDesk、FreshRSS、RSSHub、Codex 客户端与各用量服务由用户自行配置。请遵守其许可、账号条件和内容授权范围。

[Navidrome](https://www.navidrome.org/docs/installation/docker/)、[frp](https://gofrp.org/en/docs/features/common/network/network-tls/) 和 [Caddy](https://caddyserver.com/) 由部署者自行从各自项目取得并单独运行。飞牛配置包只包含接入脚本、配置模板和文档。应用通过 [Subsonic 协议](https://www.subsonic.org/pages/api.jsp)及其[歌词扩展](https://opensubsonic.netlify.app/docs/endpoints/getlyricsbysongid/)访问兼容服务。

### 5.2 书源与扫码

2026-12-15 从 [Legado MD3 同一修订的规则目录](https://github.com/HapeLee/legado-with-MD3/tree/c42f954830ab2c36ca411dc75d88ccf590ab8ce1/app/src/main/java/io/legado/app/model/analyzeRule) 适配 AnalyzeByRegex 的列表分组、AnalyzeUrl 的请求选项与页码行为。见 [RuleRequests.kt](../app/src/main/java/site/litzs/pulse/reader/RuleRequests.kt)。匹配改用 RE2/J，网络和脚本由 Litz 单独控制。

[AndroidX CameraX 1.6.1](https://developer.android.com/jetpack/androidx/releases/camera#1.6.1) 提供前台扫码预览与图像分析，采用 [Apache 2.0](../app/src/main/assets/licenses/OpenCC-Apache.txt)。飞牛模板可选用电脑上另装的 [python-qrcode](https://github.com/lincolnloop/python-qrcode) 生成配置码。

[ZXing Core 3.5.3](https://github.com/zxing/zxing/tree/zxing-3.5.3/core) 只在手机识别用户选择的二维码。[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit) 用于独立的网站会话。两者使用 [Apache 2.0](../app/src/main/assets/licenses/OpenCC-Apache.txt)。

5.2 的 [RuleFields.kt](../app/src/main/java/site/litzs/pulse/reader/RuleFields.kt) 与 [JsonSelectors.kt](../app/src/main/java/site/litzs/pulse/reader/JsonSelectors.kt) 适配 [AnalyzeRule.kt](https://github.com/HapeLee/legado-with-MD3/blob/c42f954830ab2c36ca411dc75d88ccf590ab8ce1/app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeRule.kt) 与同目录的 AnalyzeByJSonPath。模板中的选择器和变量按行求值，从网页取出的值不会当成下一段脚本解释。复合查询使用 [Jayway JsonPath 3.0.0](https://github.com/json-path/JsonPath)，相关 JSON Smart、Accessors Smart 与 SLF4J 许可见 [JsonPath-notices.txt](../app/src/main/assets/licenses/JsonPath-notices.txt)。

[TxtRules.kt](../app/src/main/java/site/litzs/pulse/reader/TxtRules.kt) 在同一上游修订的 [TxtTocRule.kt](https://github.com/HapeLee/legado-with-MD3/blob/c42f954830ab2c36ca411dc75d88ccf590ab8ce1/app/src/main/java/io/legado/app/data/entities/TxtTocRule.kt) 和 [TxtTocRuleSelector.kt](https://github.com/HapeLee/legado-with-MD3/blob/c42f954830ab2c36ca411dc75d88ccf590ab8ce1/app/src/main/java/io/legado/app/model/localBook/TxtTocRuleSelector.kt) 基础上，适配逐行 RE2/J 匹配、分卷、移动顺序和本机存储。[ChapterPace.kt](../app/src/main/java/site/litzs/pulse/reader/ChapterPace.kt) 取自较早修订的 [BookExtensions.kt](https://github.com/HapeLee/legado-with-MD3/blob/28b77d58c396a6c8fcb80184aef49211185dab04/app/src/main/java/io/legado/app/help/book/BookExtensions.kt) 中的模拟阅读逻辑，以相隔的完整自然日计算开放范围，保留原始目录和已读位置。以上适配于 2026-12-15 完成，沿用 GPLv3。

### 逐字歌词

[YrcWords.kt](../app/src/main/java/site/litzs/pulse/data/YrcWords.kt) 改编自 NeriPlayer 引用的 [Accompanist Lyrics Core · NeteaseYrcParser.kt](https://github.com/cwuom/accompanist-lyrics-core/blob/825661a10101b6b17cdcf8f39e0d5a12ff8d21fd/src/commonMain/kotlin/com/mocharealm/accompanist/lyrics/core/parser/NeteaseYrcParser.kt)，Copyright 2025 6xingyv 及贡献者，使用 [Apache 2.0](../app/src/main/assets/licenses/Accompanist-Lyrics-Apache.txt)。保留相对时间归一和英文单词间距处理，改为有上限的输入、时间检查与 Compose 字符范围。增强 LRC、TTML、双行对齐和绘制在 Litz 内实现。测试使用合成文本。
