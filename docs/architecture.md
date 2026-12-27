# Litz 的模块与存档

[回到首页](../README.md) · [部署](server.md) · [备份范围](privacy.md) · [组件来源](open-source.md)

Litz 是一个独立的 Android 安装包。移动端的模块在同一进程内按需启用。网关、主机上报程序和 NAS 接收端可以分别部署。没有服务器也可以使用本地书房。

## 模块怎样接入

| 位置 | 职责 |
| --- | --- |
| [Sections.kt](../app/src/main/java/site/litzs/pulse/data/Sections.kt) | 稳定的模块名称、启停状态、后台任务与卡片生命周期 |
| [Modules.kt](../app/src/main/java/site/litzs/pulse/ui/Modules.kt) · [MainActivity.kt](../app/src/main/java/site/litzs/pulse/MainActivity.kt) | 入口、底栏、横滑交互与预测性返回。首页和设置常驻，[环形底栏](navigation.md)同时显示至多五项 |
| [PreferencesDesk.kt](../app/src/main/java/site/litzs/pulse/ui/PreferencesDesk.kt) | 连接与独立检测、设备、桌面小组件、底栏及模块管理、刷新、恢复和更新 |
| [兴趣馆](../app/src/main/java/site/litzs/pulse/interests) | 公开来源和分享导入先预览再保存。单独的加密档案按空间存放，回顾由原始日期按需计算 |
| [ReleaseVersions.kt](../app/src/main/java/site/litzs/pulse/data/ReleaseVersions.kt) · [PreviewDesk.kt](../app/src/main/java/site/litzs/pulse/ui/PreviewDesk.kt) | 自动检查只读正式版。同批预览由用户选择，下载和安装校验仍由更新模块统一执行 |
| [ActivityTime.kt](../app/src/main/java/site/litzs/pulse/data/ActivityTime.kt) | 工作台复用本机阅读时长，听歌按实际播放进度累计，暂停和拖动进度条不计入 |
| [TimeSlices.kt](../app/src/main/java/site/litzs/pulse/data/TimeSlices.kt) | 将当次有效时长拆到本地日期和整点，按日历、小时和星期聚合。只存日总数的旧记录独立显示 |
| [SourceSchedule.kt](../app/src/main/java/site/litzs/pulse/widget/SourceSchedule.kt) | 单源计划按服务器隔离，同类到期的订阅共用一次状态读取。文章 API、AI 路由和桌面内容边界见[后续接入设计](exploration/reading/reader-integration.md) |
| [MusicPlayback.kt](../app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt) | 手机发起播放，Media3 会话维护队列。与服务器入库队列、飞牛下载进程分离 |
| [云端书库](library.md) | 加密原件按内容复用，索引保存订阅、文件夹与进度，按版本合并。独立副本只取密文 |
| [进程摘要](../selfhost/process_stats.py) | 手动请求、短期缓存。远端主机利用常规采样回执领取一次性任务 |
| [ConnectionRecovery.kt](../app/src/main/java/site/litzs/pulse/data/ConnectionRecovery.kt) | 缺少原服务配置时，依次向原监控端和服务端发送独立签名请求。仅在两个方向相符后写入本机 |
| [RuleImport.kt](../app/src/main/java/site/litzs/pulse/reader/RuleImport.kt) · [RuleStore.kt](../app/src/main/java/site/litzs/pulse/reader/RuleStore.kt) | [书源订阅](reading.md)的预览、本地修改检测、选择合并与加密保存。独立的可选每日任务随阅读模块停用而取消 |
| [RefreshPlan.kt](../app/src/main/java/site/litzs/pulse/widget/RefreshPlan.kt) | 各模块的间隔、工作名称、WorkManager 调度与取消 |
| [widget](../app/src/main/java/site/litzs/pulse/widget) | 卡片绘制、选择器、预览和独立的桌面实例设置 |
| [ServiceProfile.kt](../app/src/main/java/site/litzs/pulse/data/ServiceProfile.kt) · [PhoneIdentity.kt](../app/src/main/java/site/litzs/pulse/data/PhoneIdentity.kt) | 本机服务地址、设备密钥与已签名请求 |
| [RssReaderPort.kt](../app/src/main/java/site/litzs/pulse/data/RssReaderPort.kt) | 维护预览只读。「最新文章」使用 [ReaderSession](../app/src/main/java/site/litzs/pulse/rss/ReaderSession.kt)，按账号同步文章与标记。外部阅读器继续独立使用 |
| [RSS 阅读](rss-reader.md) · [ReaderStore](../app/src/main/java/site/litzs/pulse/rss/ReaderStore.kt) · [ReaderSchedule](../app/src/main/java/site/litzs/pulse/rss/ReaderSchedule.kt) | 网关、直连与本地账号各有离线库。阅读任务按当前账号调度，和维护抓取分开。停用模块取消定时读取并隐藏文章卡内容，已下载资料留在手机 |
| [BlogStudio.kt](../app/src/main/java/site/litzs/pulse/data/BlogStudio.kt) | 本机草稿、兼容 `/api/studio` 的站点会话、文章、版本记录与提交。遇到写入冲突要求重新核对。可选的设备写入方式要求站点另行授权，并为每个请求核对设备签名。通用网关不授予站点权限 |
| [gateway.py](../selfhost/gateway.py) | 可选 HTTPS 反代后的单用户 WSGI 服务，分开处理手机、采集器、NAS 和备份访问 |
| [ops.py](../selfhost/ops.py) | 默认关闭的独立服务器巡检/备份模块，独立 SQLite、写入凭据、事件回放、30 天历史与在线检查线程；不改原网关协议 |

新增模块时，在 `Part` 注册固定 ID，给出入口与设置项，并为停用、已固定但不可用、重新启用三种场景写测试。保留原 ID 可避免升级后丢失底栏选择。周期工作使用独立名称，写入缓存前复核启用状态和服务身份。涉及新敏感字段时，应先更新[备份清单](privacy.md)，只导出明确允许的字段。

## 阅读路径

```mermaid
flowchart LR
    F["系统文件选择器或分享"] --> S["书库保存原件与书籍 ID"]
    S -->|EPUB| P["压缩包检查与 Readium"]
    P --> I["本地出版物索引"]
    I --> V["本地书页 · foliate-js"]
    S -->|纯文本| T["分章和中文分页"]
    T --> C["原生画布 · 相邻章节缓存"]
    S -->|PDF 或漫画| G["PDF 渲染与图片页"]
    V --> B["进度 · 批注 · 书签"]
    C --> B
    G --> B
    B --> W["书房与桌面续读"]
```

- [EpubLibrary.kt](../app/src/main/java/site/litzs/pulse/reader/EpubLibrary.kt) 先检查条目与展开上限，再用 Readium 的 `AssetRetriever`、`EpubParser` 和 `PublicationOpener` 读取 EPUB。书籍解析器没有网络请求能力。阅读顺序、目录与资源引用写入可重建索引。
- [EpubOutline.kt](../app/src/main/java/site/litzs/pulse/reader/EpubOutline.kt) 仅在原目录为空或只有一个无子项的条目时尝试补充正文标题。优先使用带章回编号的短标题，其次使用原文的标题标签，至少需要两个不同的标题。保留原目录项，不改动书籍文件。对超过 512 份正文、合计 24 MiB、单份 4 MiB 或 4000 个候选标题的内容跳过补充，保持原书可读。缺少 ID 的标题按标签和序号在当前文档定位。
- 在常规分页中，补出的标题从新页开始，同一正文文件内的相邻标题决定本节页数。跨文件时页码按当前文件内的部分计算。滚动或保留原始样式时不强制换页。目录序号与文件索引分开，阅读进度和批注仍以原始 EPUB CFI 保存。
- [显示层](../app/src/main/assets/reader) 使用本地资源，保留原书中的 spine 标识和 EPUB CFI。旧记录可以按原文位置恢复。个别结构不规范的书保留兼容路径。复杂版式仍依赖 Android System WebView。
- [LegadoText.kt](../app/src/main/java/site/litzs/pulse/reader/LegadoText.kt) 在后台分页，原生模式按可见区域绘制，按需准备相邻章节。简繁转换、特殊书写方向等模式根据实际能力选用兼容显示。具体来源与修改见[开源组件](open-source.md)。
- 阅读进度和批注属于书籍 ID。目录缓存、排版结果和桌面缩略图均可重新生成。示例书的元数据改变时保留旧书库的原始 ID，避免重复入架。

底栏横滑只接管主页面的横向切换，边缘滑动留给系统。打开二级页面或弹窗后，返回手势先交还当前层。默认把设备和桌面卡片维护放到设置中，原有的自选底栏保留。OPPO 小布胶囊仍是待研究项，当前没有相关 SDK 或额外权限。

## 跨设备时谁保存什么

| 功能 | 手机 | 服务器或浏览器 |
| --- | --- | --- |
| [网页书架](web-library.md) | 前台服务只开放普通书架中已有的可读内容，校验会话和阅读位置。停用或网络变化后撤销连接 | 同一局域网的浏览器保存自己的排版选项，接续时旧会话失效。书页不经远端网关 |
| [个人歌单](music-account.md) | 显示目标服务，确认后签名提交所需字段。播放队列、离线副本和飞牛录音关联仍在本机 | 自建音乐服务保存授权。网关在授权变更时隔离新旧账号，管理凭据留在服务器 |
| [歌单自动入库](playlist-follow.md) | 选择歌单和要补的历史曲目，显示领取与写入状态；手动入库可选经能力与逐曲校验的 MP3 音质档位 | 网关保存已见标识、任务与所选音质。配对的飞牛主动领取、写入音乐目录并回执，声明可校验格式（本批仅 MP3）与大小上限；无损/FLAC 禁用。接收端不接收网易云登录凭据 |
| [RSS 阅读](rss-reader.md) | 不同账号分别保存正文、位置、设置和待同步标记。阅读和维护可独立关闭 | 网关读取已有文章，支持的账号可写回已读和星标。手机在前台按当前账号的设置载入安全图片并尝试补全短文 |

## Archive v1

安装包更新、设置恢复点和跨手机迁移互相独立。下面的树表示逻辑关系，`workspace.json` 等文件只有在验证并解密后才可见。

```text
Litz-<日期>.zip
└── litz-v1.enc
    ├── LITZBAK1 + salt + nonce prefix
    ├── authenticated chunks + authenticated terminator
    └── decrypted ZIP
        ├── workspace.json       schema, release, settings, drafts, optional timeTotals
        ├── library.zip          optional local books, covers and notes
        └── reader.ttf           optional imported font
```

1. [LocalArchive.kt](../app/src/main/java/site/litzs/pulse/data/LocalArchive.kt) 只从已知键和允许的资料类型生成清单。服务连接、授权私钥与登录凭据留在原设备。导出书源或订阅地址需要显式选择。
2. [ArchiveCipher.kt](../app/src/main/java/site/litzs/pulse/data/ArchiveCipher.kt) 使用 PBKDF2-HMAC-SHA256、随机盐和 600000 次迭代派生 AES-256 密钥。GCM 分块验证头部、顺序和长度，并验证结束块。错误密码、截断或改写均阻止进入合并步骤。
3. 合并前只在应用私有缓存检查清单、条目、类型和大小。用户确认后先创建本机恢复点。书库跳过已有 ID，草稿冲突保留独立副本，设备配置按本机已有项优先。导入的节点订阅链接恢复为仅手机模式。可选的阅读和听歌每日汇总按日期取较大值，重复导入不会相加。旧备份缺少此字段时保留本机统计。另选小时分布时，按渠道和日期保留记录更完整的一份，拒绝小时合计超过日总量的备份。
4. 本机设置恢复点使用独立的 Android Keystore 密钥，最多保留 4 份。它不包含整套书库，不能用于换机。服务器备份通过 [ArchiveServer.kt](../app/src/main/java/site/litzs/pulse/data/ArchiveServer.kt) 对单一 HTTPS 文件执行 PUT 与 GET。

## 校验与分发

```mermaid
sequenceDiagram
    actor User as 用户
    participant App as Litz
    participant Cache as 已绑定服务器（可选）
    participant GH as GitHub Releases
    participant OS as Android
    User->>App: 检查更新
    App->>GH: 获取最新正式版
    alt 能访问 GitHub
        GH-->>App: 标签、文件地址、大小与摘要
    else 查询失败且已绑定
        App->>Cache: 签名读取正式版缓存清单
        Cache-->>App: 最近同步的版本及摘要
    end
    User->>App: 下载并校验
    opt 已绑定并支持缓存
        App->>Cache: 独立签名请求指定摘要的 APK 或剩余区间
    end
    opt 未绑定或缓存线路不可用
        App->>GH: 公开下载地址或资源接口，不带手机签名
    end
    App->>App: 校验长度、摘要、版本、包名与签名
    App->>App: 保存本机设置恢复点
    User->>App: 安装更新
    App->>OS: 通过 FileProvider 交给安装器
    OS-->>User: 授权及覆盖安装确认
```

版本标签使用 `v主版本.次版本` 或 `v主版本.次版本.修订号`，资产名为 `Litz-版本号.apk`。[更新实现](../app/src/main/java/site/litzs/pulse/data/Releases.kt) 不接受草稿、预发行版、异常来源、无摘要或签名不一致的文件。[下载器](../app/src/main/java/site/litzs/pulse/data/ReleaseDownload.kt) 将未完成文件保存在安装目录以外。分段响应必须与请求区间、总长度一致，完整响应覆盖已有前缀。首字节等待上限约 10 秒，读取超时 15 秒，单次请求最长 30 分钟。失败时尝试下一线路，用户也可以暂停并稍后继续。自建服务可选用[正式包缓存](server.md#缓存正式安装包)。CI 只构建未签名安装包。发布签名与用户部署配置始终独立保管。

## 开发验证

用 JDK 21 和 Android SDK Platform 37.0（`platforms;android-37.0`），在项目根目录执行以下命令。CI 工作流见 [verify.yml](../.github/workflows/verify.yml)。

```sh
./gradlew :app:testDebugUnitTest :app:assembleRelease :app:lintRelease
cd selfhost
docker compose --profile '*' config --quiet
docker compose build litz
docker compose run --rm --no-deps -e TMPDIR=/data -v "$PWD:/suite:ro" -w /suite litz python -B -m unittest discover
```

Android 仪器测试覆盖导入与翻页、批注、桌面卡片、多份订阅、备份篡改、站点冲突和设置恢复。测试含会重置资料的演示场景，只使用全新的隔离模拟器。需要旧版安装状态的升级测试默认跳过，不能在个人手机上执行。自建服务的测试使用临时目录和模拟响应，实际订阅权利、远端服务可达性以及各厂商的桌面行为需要分别验证。

[网关联调](../selfhost/qa/roundtrip.py)只供离线测试，使用独立临时目录与本机回环端口 19838。先在空白、飞行模式的 Android 模拟器运行 StartupAndCardsTest 生成测试身份，再在主机运行 `python selfhost/qa/roundtrip.py <官方APK路径>`。通过 `adb reverse tcp:19838 tcp:19838` 映射回环，向 [GatewayRoundTripTest](../app/src/androidTest/java/site/litzs/pulse/GatewayRoundTripTest.kt) 传入 `-e roundtrip 1 -e targetDigest <小写SHA256>`。测试会检查未绑定拒绝、激活、防重放、配置恢复、模拟负载及额度、实际 APK 截断后按区间续传。结束后移除该端口映射。不要使用真实账户或手机资料。

[自动回归测试](testing.md)在 GitHub 托管运行器上编译一次，分给四组 Android 15 模拟器和一组 Android 17 音乐模拟器。工作流使用合成资料和临时证书，在隔离环境中完成阅读、小组件、跨版本覆盖、升级续传、网关联调和 32 次冷启动。正式构建的未签名包单独保存，项目维护者核对提交并离线签名。正式发布后另行核对公开包。测试运行器接触不到正式私钥和私人配置。

本地 EPUB 阅读会在空闲时尝试准备受大小限制的下一章。切章期间保留已显示的正文，新章节就绪后再交换。连续翻页时丢弃重复的位置回传，避免旧位置覆盖当前进度。阅读测试会记录样书换章耗时和位置回传次数。

## 5.2.2 歌词、曲库和入库

- [SongLyrics](../app/src/main/java/site/litzs/pulse/data/SongLyrics.kt) 按录音标识读手选、内嵌、同名文件与曲库歌词。[SongWords](../app/src/main/java/site/litzs/pulse/ui/SongWords.kt) 与 [RecordCards](../app/src/main/java/site/litzs/pulse/widget/RecordCards.kt) 共用解析结果、版本选择和校准，桌面卡只在播放状态或行号等发生变化时更新。
- [MusicLabels](../app/src/main/java/site/litzs/pulse/data/MusicLabels.kt) 将显示文字与原录音标识分开。曲库数据库第 3 版以新增表保存锁定字段、修改批次和回滚资料。[MusicVault](../app/src/main/java/site/litzs/pulse/data/MusicVault.kt) 复用加密封装，版本化索引将歌单成员对应到已确认的录音。恢复不会替换播放地址、账号或书库。
- [InboxMonitor](../app/src/main/java/site/litzs/pulse/data/InboxMonitor.kt) 使用有次数和时间限制的 WorkManager 任务查看新回执。[DownloadReview](../app/src/main/java/site/litzs/pulse/data/DownloadReview.kt) 只关联唯一的可读录音。用户已确认同库时，读取可在直连和中转之间切换。写入权限仍限定到原来获准的直连账号。
- [PlayingFormat](../app/src/main/java/site/litzs/pulse/data/PlayingFormat.kt) 从当前音频流提取实际参数。[OfflineAudio](../app/src/main/java/site/litzs/pulse/ui/OfflineAudio.kt) 以去重后的曲目列表逐项保存独立手机副本。

## 5.2.1 音乐数据与播放

[MusicCollection](../app/src/main/java/site/litzs/pulse/ui/MusicCollection.kt)、[MusicLibrary](../app/src/main/java/site/litzs/pulse/ui/MusicLibrary.kt) 和 [MusicSearch](../app/src/main/java/site/litzs/pulse/ui/MusicSearch.kt) 分别承载收藏、索引浏览和搜索。首页只读取收藏记录、歌单首曲和少量近期曲目。曲库筛选、分组和中文索引在工作线程完成。

- `listening.db` 从版本 1 升为 2。保留原歌曲、歌单、成员次序、历史与已授权文件夹。新增 `tags` 保存流派和所在目录，`bookmarks` 保留专辑与歌手收藏。歌单版本校验仍在写入事务内。
- [PlayerQueueOrder](../app/src/main/java/site/litzs/pulse/data/PlayerQueueOrder.kt) 用队列条目的编号保存洗牌结果。[MusicPlayback](../app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt) 只为当前窗口准备媒体项。底栏、全屏、通知和桌面控件操作同一会话。旧队列缺少洗牌字段时从当前项开始生成。跨设备交接只附相对次序，不携带本机编号。
- [SearchSessions](../app/src/main/java/site/litzs/pulse/data/SearchSessions.kt) 按用户确认的搜索范围分发查询，单独处理超时与取消。不同录音在展示时可折叠，底层曲目保持独立。
- [MusicWindow](../app/src/main/java/site/litzs/pulse/ui/MusicWindow.kt) 挂在应用外层。全屏时保留下层页面和列表位置，[RecordMotion](../app/src/main/java/site/litzs/pulse/ui/RecordMotion.kt) 按实际播放栏封面位置计算手势动画。

## 5.2 阅读与音乐

| 操作 | 状态由谁管理 | 中断与恢复 |
| --- | --- | --- |
| 订阅、规则与搜索 | [RuleImport](../app/src/main/java/site/litzs/pulse/reader/RuleImport.kt) 保存导入关系与更新归属。[SourceScope](../app/src/main/java/site/litzs/pulse/reader/SourceScope.kt) 按步骤分类。[AcrossLibraries](../app/src/main/java/site/litzs/pulse/ui/AcrossLibraries.kt) 保存本次查询与各来源页码 | 以来源标识去重。同时最多三个网络任务。更改关键词后旧请求不能写回新结果。本地切换保留两个滚动位置 |
| 书架 | [ShelfFolders](../app/src/main/java/site/litzs/pulse/reader/ShelfFolders.kt) 保留旧首组字段，另存多组关系、独立顺序、显示和私密选项 | 建立分组前先在应用内保存旧关系快照。未扩展的条目继续读取原首组。书的标识不依赖分类、封面或显示名 |
| 换源 | [EditionMatch](../app/src/main/java/site/litzs/pulse/reader/EditionMatch.kt) 核对候选和目录。[EditionJournal](../app/src/main/java/site/litzs/pulse/reader/EditionJournal.kt) 记录版本切换 | 目标章先读取，单章覆盖独立于默认站点。整本切换保留书籍标识、变更前记录和待恢复状态 |
| 云端书库 | [LibraryBooks](../app/src/main/java/site/litzs/pulse/data/LibraryBooks.kt) 读第 1、2 版目录，写第 2 版。[BookProgress](../app/src/main/java/site/litzs/pulse/data/BookProgress.kt) 校验分章与章节标识 | 旧版客户端不能用简化结构覆盖新目录。合并最新版本有未定位的书时，暂停自动上传，先让用户核对。队列和单本进度更新同时核对基准版本 |
| 音乐 | [ListeningLibrary](../app/src/main/java/site/litzs/pulse/data/ListeningLibrary.kt) 分开保存曲目、手机歌单成员、版本及收听记录。[QueueTimeline](../app/src/main/java/site/litzs/pulse/data/QueueTimeline.kt) 为每次入队单独编号 | 本机保留完整顺序，Media3 只准备当前项附近的播放窗口。队列恢复保持暂停，重复曲目可单独操作 |
| 直连和中转 | [MusicRoutes](../app/src/main/java/site/litzs/pulse/data/MusicRoutes.kt) 记录用户确认的一对连接。[PlaybackRetry](../app/src/main/java/site/litzs/pulse/data/PlaybackRetry.kt) 分类中断和重试 | 核对录音信息与播放位置。账号过期不自动换凭据，记录不符不自动跳至另一版本。中转维持只读 |
| 跨设备续播 | [MusicHandoff](../app/src/main/java/site/litzs/pulse/data/MusicHandoff.kt) 提取必要的曲目元数据、匹配引用、播放顺序与位置 | 接收端用自己的音频授权和服务账号匹配，预览确认后才替换队列。加密文件和加密书库使用相同的交接内容 |

[订阅与书房操作](reading.md) · [播放与飞牛操作](music.md) · [升级、同步与冲突](library.md)
