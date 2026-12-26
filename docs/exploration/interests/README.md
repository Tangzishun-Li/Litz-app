# 兴趣馆与收藏时间线

[探索提案](../README.md) · [音乐与兴趣的交集](../music-player/collection.md) · [原始合案](https://github.com/Tangzishun-Li/Litz-app/blob/a77df4a7df7e8f6e15054ffc68fedc13945479dd/docs/music-and-interests.md#兴趣馆方案)

已接入的手机端功能和导入示例见[兴趣馆使用指南](../../interests.md)。初版按需从手机访问公开来源，未启用服务器推荐、自动通知或桌面卡。

> 设计提案，沿用 2026-12-15 的场景与调研依据。文中收藏记录为示例，未验证的平台能力仍需单独确认。

工具组回答「我可以从这里打开什么」，兴趣馆帮助用户找回「几年前收藏的那个东西」。同一专题可以关联仓库、视频、笔记或歌单。点卡片回到原详情。听歌记录默认仅用于音乐统计，跨模块分析单独开启。

## 兴趣馆方案

工具组保留模块入口。「兴趣馆」可以单独固定到底栏，内部提供 **收藏、发现、动态、时光** 四个视图。收藏支持跨平台搜索和专题，另三个视图分别回答「接下来想看什么」「在用的项目变了什么」「过去喜欢过什么」。

| 来源或页面 | 如何进来 | 如何使用 | 失败时保留什么 |
| --- | --- | --- | --- |
| GitHub Stars | 输入公开用户名，服务器按[官方 Stars 接口][ghstars]分页同步，读取 `starred_at`。原生 Lists 另验[授权与可见范围][ghlists] | 按用途、语言、活跃度搜索，保留「待整理」。仓库卡片显示中文用途、作者、许可证、README 和个人备注 | 用仓库 ID 识别改名。分页失败或限流时保留上次完整结果。完整核对后失去可见性也保留私人资料，移出专题不会取消 Star |
| B 站收藏 | 仅尝试公开收藏夹链接或公开 UID，先显示可见范围、页数与条数。也可导入自己持有的带时间清单或主动分享 | 按收藏夹、UP 主、主题、年份浏览。以收藏时间分析多年爱好，视频回原平台打开 | 不要求扫码、Cookie 或公开私密收藏。匿名读取尚待验证。仅取到一部分就显示覆盖范围，失效或日期不明单列 |
| 小红书收藏 | 从系统分享、主动粘贴或已有导出文件经预览导入，收藏与点赞分开 | 保存原文入口、可用标题、个人摘录和专题。短链接未解析时可先收下 | [公开授权范围][redscope]未列出读取个人收藏夹。缺标题或封面可以留空，原始带参数链接只保存在本机 |
| 项目发现 | 接入已有项目雷达，也可独立选择主题、语言和自托管条件 | 分「近期热门」「潜力项目」「同类替代」。给推荐理由、原仓库和部署要求，已收藏项目优先进入动态 | 七天内对同一仓库去重。缺历史快照时不声称 Star 增长。雷达原有推送保持独立 |
| 项目动态 | 普通 Star 默认静默，可选每日汇总或重点项目单独提醒 | 以[正式 Release][ghrelease]为主，预发布和指定议题单独开关。展示版本、变动和来源 | 代码推送不计作发版。首次建立基线不补发历年通知，网络恢复后同一发布只提醒一次 |
| 时光与专题 | 自动生成多年趋势、最近升温、持续爱好、兴趣回归、那年今日 | 点趋势可看到有贡献的原始条目。一个「家庭影音」专题可放部署项目、教程视频、灵感笔记和歌单 | 分析关闭后仍可用普通收藏。缺少足够日期时展示已知条目，不推断某一年兴趣消失 |

**桌面入口**　4×2 每日开源、那年今日及 2×2 专题入口。每张卡独立选择来源与隐私模式，默认隐藏私人备注和链接。收藏卡读取最近一次成功快照，刷新和编辑放在卡片菜单里。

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

| 阶段 | 用户能完成的操作 | 通过条件 |
| --- | --- | --- |
| 兴趣 A · 收藏可找回 | 同步多页公开 Stars，导入跨年 B 站清单，分享小红书笔记 | 用 101 条仓库记录测翻页，第二页失败不清库。改名不丢备注，重复导入不增计数。文本分享、EPUB 与阅读规则各到正确入口 |
| 兴趣 B · 变化可解释 | 查看四年时间轴，打开一个回归主题，核对推荐依据 | 跨年同月同日不串年。批量导入不算今天新增，未知日期不伪造。重复同步不强化兴趣，缺页时不宣布兴趣消失 |
| 共用边界 | 断网、禁用模块、更换账号、恢复备份 | 关闭后停止该模块的手机任务和为它订阅的服务器分析，其他模块继续工作。独立 NAS 任务单独管理。切换账号不串库，恢复不携带登录凭据 |

### 数据和发布

- 沿用[模块开关及导航约定](../../architecture.md)与[备份范围](../../privacy.md)。曲库索引、临时地址和封面缓存可以重建。歌单顺序、收藏关系、歌词偏移、人工修订、专题和备注需要版本化保存。升级先迁移副本，校验成功再切换，旧存档可回退。
- 默认本地使用。同步到自有服务器由用户单独开启。个人收藏、原始分享链接、账号凭据、设备标识和私有端点不得进入公开仓库、构建日志、测试样本或公开截图。资料补全、语义分析和跨平台推荐分别授权。

[clstate]: https://github.com/whiteguo233/OpenBiliClaw/blob/bb40c698ba5211792657df167f4b1e04bb2fbb8c/src/openbiliclaw/soul/topic_lifecycle.py#L32-L53
[ghstars]: https://docs.github.com/en/rest/activity/starring#list-repositories-starred-by-a-user
[ghlists]: https://docs.github.com/en/graphql/reference/users#userlist
[redscope]: https://openaccount.xiaohongshu.com/docs/scope
[ghrelease]: https://docs.github.com/en/rest/releases/releases#get-the-latest-release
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
