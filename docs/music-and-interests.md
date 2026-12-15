# Litz 音乐库与兴趣馆设计方案

[回到首页](../README.md) · [音乐库方案](#音乐库方案) · [兴趣馆方案](#兴趣馆方案) · [播放器选型](#播放器选型) · [Android 17](#android-17-体验) · [刮削与播放](#刮削与播放) · [兴趣变化](#兴趣变化) · [验证计划](#验证计划)

> **设计提案 · 2026-12-15**　按 [Litz 802a289][baseline] 核对现有功能。以下方案供后续版本使用，方案内容不代表已发布功能。文中的曲名和收藏记录是虚构示例。

**以 Android 17 手机为首要目标。** 从一张喜欢的专辑开始听歌，切到书房仍能控制播放。兴趣馆让人从收藏回到原作，也能看懂几年里爱好的变化。两者共用收藏、搜索和备份的操作习惯，分别管理数据和后台任务。

| 决策 | 采用的方案 | 保留的能力 |
| --- | --- | --- |
| 音乐库 | 以 [NeriPlayer][neri] 为主要移植对象，用同一个产品串起收藏、歌单、队列、歌词与音源选择 | Litz 的本地资料、签名访问、飞牛直连与中转、系统播放会话 |
| 兴趣馆 | 复用 [OpenBiliClaw 的兴趣状态算法][clstate]，按真实收藏时间重建兴趣变化 | GitHub 只读起步，B 站按免登录设计，小红书主动分享或导入。无需逐条标记兴趣 |
| 两者的交集 | 同一专题可以关联仓库、视频、笔记或歌单。点卡片回到各自详情 | 听歌记录默认只进入音乐统计。跨模块分析单独开启，关闭兴趣馆仍能完整听歌 |

## 音乐库方案

**打开先看到自己的收藏集。** 音乐首页上方是搜索和音源切换，中间用专辑封面组织收藏，底部保留正在播放的歌曲。首次使用可直接选择本机文件。音乐页内部按「首页、曲库、搜索」组织，右上角统一放资料整理与入库任务。首次未配置服务器时隐藏在线分区。

**现有基础**　[音乐页][desk]已有选曲与收藏，[搜索][finder]支持手机、飞牛和在线来源，[手机曲库][listening]记录喜欢、歌单版本和播放历史，[本机音频][phone]管理目录和离线副本。[播放条与全屏播放器][player]、[跨页面入口][shell]、[逐行歌词][timeline]、[队列交接][handoff]和[飞牛播放][fnos]继续沿用。下一步把分散入口组织成一条连贯的听歌路径。

| 入口 | 用户看到什么 | 关键操作与验收场景 |
| --- | --- | --- |
| 首页 · 我的收藏集 | 首屏固定「我喜欢」和置顶歌单，随后展示收藏专辑、关注歌手、最近播放及最近入库。分区可排序、隐藏 | 点封面看详情，点播放键直接听。长按置顶或移出收藏，保留原歌单和文件。断网仍能打开上次的首页 |
| 曲库 · 歌曲与歌单 | 按单曲、专辑、歌手、流派、文件夹、歌单浏览。区分本机、家庭曲库和在线来源 | 搜索、首字母定位、多选、新建和导入歌单、拖动排序、插入下一首。删除歌单条目能撤销，允许同首歌出现多次 |
| 搜索 · 发现 | 保留分来源搜索，另提供「全部」视图聚合本地、NAS 和已启用的在线结果，标明版本、时长及可用音质 | 本地先显示结果。展开同名录音，能选现场版或录音室版。一个来源超时不阻塞其他来源 |
| 底部播放栏 | 封面、两行曲目信息、细进度条、暂停、下一首和队列。窄屏优先保留播放和展开 | 在工作台、收藏馆和曲库之间切换不断播。上滑或点击展开，队列、全屏、播放条逐层返回。沉浸阅读时收起，锁屏仍可控制 |
| 全屏播放器 | 封面取色形成柔和底色，封面、歌词、队列切换时保持同一播放位置 | 拖动预览时间，松手跳转。支持单曲循环、列表循环、随机、定时停止和音频输出选择。耳机、通知和桌面小组件控制同一首歌 |
| 歌词 | 纯文本、逐行、逐字及可选翻译和音译。可切换小字副行、全屏和跟唱视图 | 点行跳转，滑动浏览暂时停止跟随，点「回到当前行」恢复。按录音保存偏移。没有逐字时间时按行显示，纯音乐不反复搜索 |
| 资料整理 · 刮削 | 缺封面、歌手拆分异常、缺专辑、缺歌词等可分别筛选，展示候选来源和修改前后差异 | 单曲重匹配、整张专辑补齐、批量预览、锁定字段、撤销一批修改。播放时即可更正一首歌，不必重新扫描全库 |
| 飞牛 · 入库与离线 | 「交给 NAS」「保存到手机」「加入歌单」是三个独立操作，分别说明进度和存放位置 | 家庭曲库已有的版本可直接听。新任务区分等待领取、下载中、待索引、可播放。手机缓存和 NAS 原件可以独立管理 |

**一首歌走完的路径**　从置顶歌单点开《潮汐（现场）》→ 拖到第二段歌词 → 将同一歌手的另一首放到下一首 → 收起播放器去看收藏 → 回到歌单，仍停在原来的列表位置。切到移动网络后若只找到录音室版，保留现场版进度并展示候选，等用户决定是否换版本。

## 兴趣馆方案

收藏馆保留模块入口。「兴趣馆」可以单独固定到底栏，内部提供 **收藏、发现、动态、时光** 四个视图。收藏支持跨平台搜索和专题，另三个视图分别回答「接下来想看什么」「在用的项目变了什么」「过去喜欢过什么」。

| 来源或页面 | 如何进来 | 如何使用 | 失败时保留什么 |
| --- | --- | --- | --- |
| GitHub Stars | 输入公开用户名，服务器按[官方 Stars 接口][ghstars]分页同步，读取 `starred_at`。原生 Lists 另验[授权与可见范围][ghlists] | 按用途、语言、活跃度搜索，保留「待整理」。仓库卡片显示中文用途、作者、许可证、README 和个人备注 | 用仓库 ID 识别改名。分页失败或限流时保留上次完整结果。完整核对后失去可见性也保留私人资料，移出专题不会取消 Star |
| B 站收藏 | 仅尝试公开收藏夹链接或公开 UID，先显示可见范围、页数与条数。也可导入自己持有的带时间清单或主动分享 | 按收藏夹、UP 主、主题、年份浏览。以收藏时间分析多年爱好，视频回原平台打开 | 不要求扫码、Cookie 或公开私密收藏。匿名读取尚待验证。仅取到一部分就显示覆盖范围，失效或日期不明单列 |
| 小红书收藏 | 从系统分享、主动粘贴或已有导出文件经预览导入，收藏与点赞分开 | 保存原文入口、可用标题、个人摘录和专题。短链接未解析时可先收下 | [公开授权范围][redscope]未列出读取个人收藏夹。缺标题或封面可以留空，原始带参数链接只保存在本机 |
| 项目发现 | 接入已有项目雷达，也可独立选择主题、语言和自托管条件 | 分「近期热门」「潜力项目」「同类替代」。给推荐理由、原仓库和部署要求，已收藏项目优先进入动态 | 七天内对同一仓库去重。缺历史快照时不声称 Star 增长。雷达原有推送保持独立 |
| 项目动态 | 普通 Star 默认静默，可选每日汇总或重点项目单独提醒 | 以[正式 Release][ghrelease]为主，预发布和指定议题单独开关。展示版本、变动和来源 | 代码推送不计作发版。首次建立基线不补发历年通知，网络恢复后同一发布只提醒一次 |
| 时光与专题 | 自动生成多年趋势、最近升温、持续爱好、兴趣回归、那年今日 | 点趋势可看到有贡献的原始条目。一个「家庭影音」专题可放部署项目、教程视频、灵感笔记和歌单 | 分析关闭后仍可用普通收藏。缺少足够日期时展示已知条目，不推断某一年兴趣消失 |

**桌面入口**　音乐提供 4×1 播放条、4×2 专辑和同步歌词卡。兴趣馆提供 4×2 每日开源、那年今日及 2×2 专题入口。每张卡独立选择来源与隐私模式，默认隐藏私人备注和链接。音乐进度跟随播放会话，收藏卡读取最近一次成功快照。刷新和编辑放在卡片菜单里。

## 播放器选型

[Media3][media3] 提供播放引擎、媒体会话和系统控制等基础能力。成熟播放器在上层解决「收藏了什么、哪一个版本可以播、歌词跟哪条音轨走、切页面后怎么回来」。本方案用一款主播放器定义整套体验，其他项目只补具体缺口。

| 候选项目 | 已核查的实现 | Litz 的选择 |
| --- | --- | --- |
| [NeriPlayer][neridesign] · [GPLv3][nerilicense] | 原生 Kotlin 与 Compose。[收藏歌单][fav]、[本地歌单][lists]、[迷你播放器][minibar]、[队列面板][nqview]、[音源解析][nurl]和[歌词模块][nlyric]均有源码 | **主移植对象**。以一次完整的听歌流程验收。优先移植可单测的队列、歌词和收藏行为，页面沿用 Litz 字体、导航、圆角和返回手势 |
| [Rhythm][rhythmh] · [GPLv3][rl] | 本地与流媒体首页、[分区排序和显隐][rhythm] | 参考首页信息组织与空状态，避免同时引入两套首页导航 |
| [PixelPlayerOSS][phome] · [GPLv3][pl] | [迷你与全屏一体化面板][pixel]、[MusicBrainz 录音查询][pmb]和[误匹配测试][pmbt] | 优先比较其预测性返回和候选排序。只迁入胜过现有实现的部分 |
| [Lyrico][lyricodesc] · [Apache 2.0][lyl] | 文件名清洗、多歌手匹配、[文本与时长联合打分][lyscore] | 复用适合的匹配规则，保留版本词。首批不加载第三方脚本或写标签插件 |
| [beets 自动整理][tagger] · [MIT][beets] | 专辑和单曲匹配、[封面获取][art]、[可选指纹识别][fp] | 适合大量缺标签文件。作为 NAS 可选批处理，先在隔离副本验证，无需常驻手机 |

### 怎样移入一个完整播放器

| 迁入单元 | 具体边界 | 需要守住的行为 |
| --- | --- | --- |
| 收藏与歌单 | 用 [NeriPlayer 资源库][library]的交互组织本地、服务端和 NAS 内容。以[既有手机歌单][mix]为数据基础，保留版本冲突检查、来源、所有者和只读标记 | 「我喜欢」可汇总展示。收藏专辑与把全部单曲加入喜欢相互独立。NAS 写操作沿用原授权，离线编辑标成待同步 |
| 队列与恢复 | 先验证 [播放规则模块][nlogic]中的[顺序与恢复算法][nqueue]及[随机回归用例][nqtest]。每次入队产生独立条目 ID，曲目 ID 仅表示歌曲 | 同一首在歌单出现两次可分别移动。随机切换保留当前项，恢复后落在原来的那一次。旧快照迁移失败时保留原记录 |
| 播放交互 | 把迷你栏、封面、歌词与队列接到一个[播放服务][service]。切换界面只改变显示状态，沿用[后台会话][session]、音频焦点和通知 | 单击封面展开，预测性返回先关队列，再收回播放栏。取消手势回到原位置。快速切歌时旧封面、歌词和解析结果都不得覆盖新歌 |
| 歌词渲染 | 评估[逐字视图][nword]和锁定版本的[解析核心][coresub]、[Compose 歌词组件][uisub]。两项子模块各有 Apache 2.0 许可。保留原逐行解析器兜底 | 优先个人修订，再查内嵌、同名外置文件与曲库歌词，最后在允许时请求在线匹配。解析和排版准备离开主线程，参考[上游测试][nlyrtest] |
| 音源与账号 | [播放启动逻辑][nstart]负责候选与切歌顺序，实际访问仍走 Litz 的[已确认线路][routes]和[NAS 身份校验][nas] | [上游自建库仍标为预览][nerinas]。不替换已配对服务器，不带入上游平台登录、账号同步、额外播放服务或全套权限 |

## Android 17 体验

**新功能按 [Android 17（API 37）][a17] 设计和验收。** 本轮不为旧系统另做一套交互，不把低版本适配列为播放器选型门槛。继续验证覆盖安装、个人数据和旧歌单。现有 [构建配置][build] 已用 SDK 37 编译，目标 API 为 36。本提案不改安装门槛。

| 场景 | 期望行为 |
| --- | --- |
| 锁屏、切后台、耳机按键 | 从用户点播放起由同一个 Media3 前台播放服务承接。按 [Android 17 后台音频规则][a17bg] 验证熄屏、短时失焦和重新获取焦点。暂停后切应用不能自行复播，播放按钮与实际声音一致 |
| 从侧边返回 | 使用[预测性返回][back]。拖动时露出即将返回的专辑或歌单，封面向底栏位置收拢。取消手势须恢复原来的滚动位置和展开程度。歌词纵向滚动不能触发关闭 |
| 飞牛局域网直连 | [局域网权限规则][a17lan]取决于目标 API。当前目标 36 的常规网络访问不提前弹新授权。升至 37 后，对需要直接访问局域网的连接，在用户选直连时请求相应权限。拒绝后仍可听本地音乐，也可自行选择已配对的公网中转 |
| 设备验证 | 新增音乐场景优先放到 GitHub Actions 的 API 37 模拟器。把实际手机上的音频路由、蓝牙和厂商后台策略单列为实机验证项。现有 Android 15 测试可作回归参考，不能据此声称已通过 Android 17 验收 |

## 刮削与播放

刮削负责补齐「这首歌是谁的、在哪张专辑、用哪张封面」。播放解析负责回答「此时用哪个来源播放这一版」。两者共用录音身份，采用不同的确认标准。

### 补资料时保护原件

1. **先读已有资料。** 提取标题、艺人、专辑艺人、年份、碟号、曲序、时长、封面、内嵌歌词和已有标识。优先使用库内资料，按专辑合并相同请求。
2. **有缺项才查。** 用户允许外部查询后，按 [MusicBrainz][mb] 录音与发行信息找候选，按发行版查[封面][caa]。设置有效客户端标识，公共 MusicBrainz 查询合并限流到每秒至多一次，并缓存和退避。联网查词、查封面和指纹比对分别控制。
3. **保留不同版本。** [Lyrico 的清洗器][lyrico]会移除 Live、Remix 和伴奏等词。宽松检索可借鉴这一步，最终确认必须回看未经清洗的版本、艺人、时长和发行信息。仅靠同名或高相似分不能换录音。
4. **只补空缺，冲突可回退。** 高可信、无冲突的结果写入 Litz 的独立资料层，记录来源、旧值、时间和批次。模糊项集中展示差异。用户锁定字段优先。文件回写是独立的高级操作，首版保持 [NAS 音乐目录只读][mount]。

### 一次播放如何选择来源

| 步骤 | 决策 | 无法继续时 |
| --- | --- | --- |
| 选版本 | 先尊重用户指定的版本与来源。自动模式优先已验证的本机文件或离线副本，再按设置使用家庭直连、中转、已授权在线来源 | 本地权限失效可重新定位。不同版本单独列出，暂不可播的收藏保留 |
| 取音频 | 持久化来源与稳定曲目 ID，播放时才取有效的临时音频地址或打开本地文件。根据服务器能力、网络偏好、设备解码能力选择原音或允许的转码 | 短期地址到期时同源重取一次。仅在已确认的同一曲库和同一录音间恢复进度。仅 Wi-Fi 模式下暂停并等待网络恢复 |
| 解析与解码 | 识别真实容器、编码、采样率、声道与可定位范围。用 MP3、AAC/M4A、FLAC、Ogg/Opus、WAV 验证本机及流式播放，音质页显示实际播放格式 | 文件损坏、设备不支持、服务器不支持跳转分别提示。无损源发生转码时标明输出格式，无法定位时禁用拖动 |
| 接歌词 | 先探测 [Navidrome 能力][ndapi]，支持时按曲目 ID 取[结构化歌词][lyrics]，其余回退到本地歌词或文本。逐字支持增强 LRC、YRC、TTML | 不向不存在的时间点插值。歌词失败仍可听歌，跳转和偏移按当前录音生效 |
| 入 NAS | 保留[飞牛现有流程][fnos]。手机提交有权保存的任务，NAS 主动领取，确认落盘后再等待索引，匹配成功才标成可播放 | NAS 离线时只排队。重复领取与重复扫描不重复写入，失败可从对应阶段重试 |

[go-music-dl][godl] 可继续作为可选的搜索和任务后端。其[许可为 AGPLv3][go]，本提案不将其源码打包进 Android 应用。服务实现与所用音源各自核对许可和授权，试听、完整播放、下载权限分别展示。关掉在线来源仍能播放本机和家庭曲库。

## 兴趣变化

**只需照常收藏。** 不要求用户把每条内容标成「喜欢」「不喜欢」或「仅作纪念」。系统给出能回溯到原始收藏的理由，用户可选隐藏主题、暂停分析、清除画像。收藏只表示留下过这项内容，不代表观看时长或偏好强度。

| 要解决的问题 | 可以复用的实现 | Litz 的处理 |
| --- | --- | --- |
| 导入几年的记录 | [OpenBiliClaw 的时间来源处理][clev]和[时间字段测试][cltime] | 分开存内容发布时间、收藏时间和导入时间。GitHub 采用 `starred_at`，B 站有可靠的 [`fav_time`][btime] 才按年月归档。缺时间的参与检索，排除出趋势 |
| 主题归类 | [OpenBiliClaw 的 GitHub 适配][clsrc]，可选 [BERTopic 动态主题][bert] | 标题、标签、分区和简介先做归类，保留无标签记录。基础统计覆盖全部去重记录，摘要可[按时间分段取样][clhist]。大模型和语义聚类只在启用后按批运行 |
| 兴趣形成和回归 | [OpenBiliClaw][claw] 的[状态转换][clstate]和[回归用例][cltest]，采用 [MIT][cllicense] | 保留观察、活跃、淡出、归档四种状态及重新激活机制。单独显示长期持续性，避免照搬原版 30 天降权、60 天归档的节奏 |
| 找回旧收藏 | [未尽的推荐池与冷却策略][wj]，采用 [MIT][wjl] | 分配近期兴趣、历史回顾和少量探索内容。记录展示去重，允许关闭回顾。不依赖评分或登录会话 |

### 让三四年前的收藏保留意义

先按平台和内容 ID 去重，再按真实收藏月份统计。同一视频出现在多个收藏夹时保留所有归属，只累计一次。计算每个主题在当月收藏中的占比，同时保留去重条数和活跃天数。同一天集中收藏的同一系列限制增量影响，避免整套课程占满推荐。不同来源各自统计后再按开启范围合并。

| 观察到的记录 | 展示给用户的判断 | 对推荐的影响 |
| --- | --- | --- |
| 四年前连续两个月收藏大量摄影视频，最近没有新记录 | 「那年收藏 · 摄影」并列出当年的代表收藏 | 留在时光回顾，降低对今天首页的影响 |
| 每年只有少量钢琴收藏，分散在不同月份 | 「持续多年 · 钢琴」 | 低频也能保留长期位置，避免短期静默直接归档 |
| 两年前常收手工教程，间隔很久后，最近三个不同日期又有新收藏 | 「最近又在关注 · 手工」并列出前后两段时间 | 同时呈现老收藏和新内容，单次收藏先观察 |
| 最近只同步到一个公开收藏夹，其余时间段覆盖不明 | 「仅依据可见收藏」 | 不把读取失败、文件缺页、账号断开解释成兴趣下降 |

初始比较最近 30 天、90 天、过去一年与全部历史。以后按用户自己的收藏间隔调整窗口。用较早记录拟合，留出后续月份验证下一阶段主题命中率、推荐多样性和重复率，与「只看最近」「只看累计次数」比较。历史不足就用保守规则，验证没有改善就保留原规则。所有阈值都是待验证参数。

[上游平台连接说明][claw]中，B 站个人记录与小红书数据依赖登录环境。Litz 只取适用的时间处理和兴趣算法。B 站先验证未登录可见范围，保留带日期文件导入。小红书用[系统分享][share]接收文本，原有 EPUB 导书入口独立处理。

## 验证计划

下表是建议的验证顺序，不预定版本号。两条功能线可以独立发布。扩展[已有的曲库回归用例][musictest]，使用合成资料、受控音频和模拟服务在 GitHub Actions 验证。真实服务兼容性另列结果。

| 阶段 | 用户能完成的操作 | 通过条件 |
| --- | --- | --- |
| 音乐 A · 从收藏到续播 | 覆盖升级，打开旧歌单，切入全屏，重启恢复 | 收藏、歌单顺序、合法重复项、当前条目、播放位置、配对和底栏选择都保留。在 Android 17 上验证锁屏、耳机、手势和队列恢复，始终只有一个播放会话 |
| 音乐 B · 歌词与曲库 | 导入本机曲目，整理同名录音，切换歌词视图 | 千首歌单可分页操作。快速切歌不串词，偏移可恢复，坏歌词不影响播放。两首时长相近的不同版本不合并，撤销后资料复原，原件校验值不变 |
| 音乐 C · 跨网络听歌 | 家庭直连播放，切到中转，取回新入库专辑 | 已配对同库续播。不同库、过期地址、只读账号、NAS 离线都有可恢复提示。任务重试不产生重复文件 |
| 兴趣 A · 收藏可找回 | 同步多页公开 Stars，导入跨年 B 站清单，分享小红书笔记 | 用 101 条仓库记录测翻页，第二页失败不清库。改名不丢备注，重复导入不增计数。文本分享、EPUB 与阅读规则各到正确入口 |
| 兴趣 B · 变化可解释 | 查看四年时间轴，打开一个回归主题，核对推荐依据 | 跨年同月同日不串年。批量导入不算今天新增，未知日期不伪造。重复同步不强化兴趣，缺页时不宣布兴趣消失 |
| 共用边界 | 断网、禁用模块、更换账号、恢复备份 | 关闭后停止该模块的手机任务和为它订阅的服务器分析，其他模块继续工作。独立 NAS 任务单独管理。切换账号不串库，恢复不携带登录凭据 |

### 两个容易漏掉的音乐回归场景

- **歌单内出现同一曲目的两个副本。** 在 A、B、A 中只移除一个 A。列表收起动画、拖动和播放选择均按[同一份列表快照][mixsnapshot]取条目，保存并重新打开后另一个 A 仍在原有相对位置。不能因改变数量而越界，不能按歌曲 ID 一次删掉两项。
- **续播队列与书库共用存档。** 单独更新加密队列时，已有书籍、订阅、进度和批注保持不变。[合并测试][booktest]分别核对存档中保留的文件数与本次新增书籍数。一本已有书合并后新增为零，在空书库恢复同一本则新增为一。口令错误或版本冲突时保留本机队列。

### 数据和发布

- 沿用[模块开关及导航约定](architecture.md)与[备份范围](privacy.md)。曲库索引、临时地址和封面缓存可以重建。歌单顺序、收藏关系、歌词偏移、人工修订、专题和备注需要版本化保存。升级先迁移副本，校验成功再切换，旧存档可回退。
- 默认本地使用。同步到自有服务器由用户单独开启。个人收藏、原始分享链接、账号凭据、设备标识和私有端点不得进入公开仓库、构建日志、测试样本或公开截图。资料补全、语义分析和跨平台推荐分别授权。
- 选型依据是固定修订的源文件、文档和测试用例。本次没有运行第三方播放器或导入代码。实际移植时按[项目开源说明](open-source.md)登记修订、文件、改动、版权和许可，复查[第三方组件][nerithird]与[子模块][nerisub]，随发布版本提供对应源码。界面图标、封面、歌词与音频另核对使用权。

[baseline]: https://github.com/Tangzishun-Li/Litz-app/tree/802a28953b56563fef911ff84426eb0884f873f4
[neri]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/README.md#L78-L92
[clstate]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/src/openbiliclaw/soul/topic_lifecycle.py#L32-L53
[desk]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/ui/MusicDesk.kt
[finder]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/ui/MusicFinder.kt
[listening]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/ListeningLibrary.kt
[phone]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/PhoneAudio.kt
[player]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt
[shell]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/MainActivity.kt
[timeline]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/LyricTimeline.kt
[handoff]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/MusicHandoff.kt
[fnos]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/selfhost/fnos/README.md
[ghstars]: https://docs.github.com/en/rest/activity/starring#list-repositories-starred-by-a-user
[ghlists]: https://docs.github.com/en/graphql/reference/users#userlist
[redscope]: https://openaccount.xiaohongshu.com/docs/scope
[ghrelease]: https://docs.github.com/en/rest/releases/releases#get-the-latest-release
[media3]: https://developer.android.com/media/media3
[neridesign]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/docs/implementation.md#L41-L48
[nerilicense]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/LICENSE
[fav]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/local/src/main/java/moe/ouom/neriplayer/data/playlist/favorite/FavoritePlaylistRepository.kt
[lists]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/local/src/main/java/moe/ouom/neriplayer/data/local/playlist/LocalPlaylistRepository.kt
[minibar]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/component/playback/NeriMiniPlayer.kt
[nqview]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/nowplaying/NowPlayingQueueSheet.kt
[nurl]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/runtime/src/main/java/moe/ouom/neriplayer/core/player/url/resolve/SongUrlResolver.kt
[nlyric]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/lyrics/README.md
[rhythmh]: https://github.com/cromaguy/Rhythm/blob/a5d230d5fe7dfb4b056a8158357bed826f0a84ea/app/src/main/java/chromahub/rhythm/app/features/local/presentation/screens/HomeScreen.kt
[rl]: https://github.com/cromaguy/Rhythm/blob/a5d230d5fe7dfb4b056a8158357bed826f0a84ea/docs/LICENSE
[rhythm]: https://github.com/cromaguy/Rhythm/blob/a5d230d5fe7dfb4b056a8158357bed826f0a84ea/app/src/main/java/chromahub/rhythm/app/features/local/presentation/components/settings/HomeSectionOrderBottomSheet.kt
[phome]: https://github.com/PixelPlayerHQ/PixelPlayerOSS/blob/1664e8e636b57655a4f47dc9f3325b081cb02fc9/README.md#L44-L56
[pl]: https://github.com/PixelPlayerHQ/PixelPlayerOSS/blob/1664e8e636b57655a4f47dc9f3325b081cb02fc9/LICENSE
[pixel]: https://github.com/PixelPlayerHQ/PixelPlayerOSS/blob/1664e8e636b57655a4f47dc9f3325b081cb02fc9/app/src/main/java/com/lostf1sh/pixelplayeross/presentation/components/UnifiedPlayerSheetV2.kt
[pmb]: https://github.com/PixelPlayerHQ/PixelPlayerOSS/blob/1664e8e636b57655a4f47dc9f3325b081cb02fc9/app/src/main/java/com/lostf1sh/pixelplayeross/data/musicbrainz/MusicBrainzApiService.kt
[pmbt]: https://github.com/PixelPlayerHQ/PixelPlayerOSS/blob/1664e8e636b57655a4f47dc9f3325b081cb02fc9/app/src/test/java/com/lostf1sh/pixelplayeross/data/musicbrainz/MusicBrainzApiServiceTest.kt
[lyricodesc]: https://github.com/Replica0110/Lyrico/blob/ff9225040fb64d5f32b15f4a6545213158a3908d/README.md
[lyl]: https://github.com/Replica0110/Lyrico/blob/ff9225040fb64d5f32b15f4a6545213158a3908d/LICENSE
[lyscore]: https://github.com/Replica0110/Lyrico/blob/ff9225040fb64d5f32b15f4a6545213158a3908d/lyrico-app/src/main/java/com/lonx/lyrico/domain/match/MusicMatchUtils.kt#L397-L440
[tagger]: https://beets.readthedocs.io/en/stable/guides/tagger.html
[beets]: https://github.com/beetbox/beets/blob/53172a1e2ba1b4d9d038b5dc47cbbc7a947af0d7/LICENSE
[art]: https://beets.readthedocs.io/en/stable/plugins/fetchart.html
[fp]: https://beets.readthedocs.io/en/stable/plugins/chroma.html
[library]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/tab/library/LibraryScreen.kt
[mix]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/ui/ListenLists.kt
[nlogic]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/README.md
[nqueue]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/main/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerQueueOrderPolicy.kt
[nqtest]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/test/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerManagerShuffleQueueRemapTest.kt
[service]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt
[session]: https://developer.android.com/media/media3/session/background-playback
[nword]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/component/lyrics/AdvancedLyricsView.kt
[coresub]: https://github.com/cwuom/accompanist-lyrics-core/blob/825661a10101b6b17cdcf8f39e0d5a12ff8d21fd/LICENSE
[uisub]: https://github.com/cwuom/accompanist-lyrics-ui/blob/d844e105bfb49104e1eabd03f700f26f492140e2/LICENSE
[nlyrtest]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/test/java/moe/ouom/neriplayer/ui/screen/NowPlayingLyricsMainThreadWorkTest.kt
[nstart]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/runtime/src/main/java/moe/ouom/neriplayer/core/player/playback/start/SongPlaybackStart.kt
[routes]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/MusicRoutes.kt
[nas]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/data/NasMusic.kt
[nerinas]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/README.md#L49-L56
[a17]: https://developer.android.com/about/versions/17/setup-sdk
[build]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/build.gradle.kts
[a17bg]: https://developer.android.com/about/versions/17/changes/bg-audio
[back]: https://developer.android.com/guide/navigation/custom-back/predictive-back-gesture
[a17lan]: https://developer.android.com/privacy-and-security/local-network-permission
[mb]: https://musicbrainz.org/doc/MusicBrainz_API
[caa]: https://musicbrainz.org/doc/Cover_Art_Archive/API
[lyrico]: https://github.com/Replica0110/Lyrico/blob/ff9225040fb64d5f32b15f4a6545213158a3908d/lyrico-app/src/main/java/com/lonx/lyrico/domain/match/MusicMatchUtils.kt#L12-L31
[mount]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/selfhost/fnos/listen.yaml
[ndapi]: https://www.navidrome.org/docs/developers/subsonic-api/
[lyrics]: https://opensubsonic.github.io/docs/endpoints/getlyricsbysongid/
[godl]: https://github.com/guohuiyuan/go-music-dl
[go]: https://github.com/guohuiyuan/go-music-dl/blob/46eaa110a5e7931387efb52a5001456b375fb23d/LICENSE
[clev]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/src/openbiliclaw/soul/event_provenance.py
[cltime]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/tests/test_event_time_keys.py
[btime]: https://github.com/pskdje/bilibili-API-collect/blob/main/docs/fav/list.md
[clsrc]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/docs/modules/github.md
[bert]: https://maartengr.github.io/BERTopic/getting_started/topicsovertime/topicsovertime.html
[clhist]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/src/openbiliclaw/soul/profile_builder.py#L137-L158
[claw]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/README.md#L289-L303
[cltest]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/tests/test_topic_lifecycle.py
[cllicense]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/LICENSE
[wj]: https://github.com/BennJay44/weijin-app/blob/f2b058cff223e526b28cccf6c9c9afe2f789e2b9/apps/desktop/src-tauri/src/services/feed.rs
[wjl]: https://github.com/BennJay44/weijin-app/blob/f2b058cff223e526b28cccf6c9c9afe2f789e2b9/LICENSE
[share]: https://developer.android.com/training/sharing/receive
[musictest]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt#L251-L346
[mixsnapshot]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/main/java/site/litzs/pulse/ui/ListenLists.kt#L165-L187
[booktest]: https://github.com/Tangzishun-Li/Litz-app/blob/802a28953b56563fef911ff84426eb0884f873f4/app/src/androidTest/java/site/litzs/pulse/GatewayRoundTripTest.kt#L148-L197
[nerithird]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/THIRD_PARTY_LICENSES.md
[nerisub]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/.gitmodules
