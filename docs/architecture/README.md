# 跨模块分工

[现行架构与存档](../architecture.md) · [开发流程](../development/README.md) · [接口变更](../contracts/README.md)

下面列出并行开发时容易混淆的入口。表内文件用于定位代码，一个模块仍可跨多个包。查找实现时以调用链和测试为准。

| 模块 | 主要入口与状态 | 适合独立验证的场景 |
| --- | --- | --- |
| 音乐 | [音乐首页](../../app/src/main/java/site/litzs/pulse/ui/MusicDesk.kt)、[播放器](../../app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt)、[播放会话](../../app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt)、[队列](../../app/src/main/java/site/litzs/pulse/data/PlayerQueueOrder.kt) | 重复歌曲的当前位置、暂停后拖动、切歌与歌词、进程重建和 NAS 线路切换。[播放器测试](../../app/src/androidTest/java/site/litzs/pulse/PlayerJourneyTest.kt) |
| 阅读 | [书房](../../app/src/main/java/site/litzs/pulse/ui/ReadingRoom.kt)、[书架](../../app/src/main/java/site/litzs/pulse/ui/ShelfGrid.kt)、[规则订阅](../../app/src/main/java/site/litzs/pulse/ui/RuleSubscriptions.kt)、[书源范围](../../app/src/main/java/site/litzs/pulse/reader/SourceScope.kt) | 订阅预览、选择导入、限定范围查书、加入分组、离线续读。[订阅测试](../../app/src/androidTest/java/site/litzs/pulse/RuleSubscriptionTest.kt)与[性能测试](../../app/src/androidTest/java/site/litzs/pulse/ReadingPerformanceTest.kt) |
| 兴趣馆 | [入口](../../app/src/main/java/site/litzs/pulse/interests/InterestDesk.kt)、[档案](../../app/src/main/java/site/litzs/pulse/interests/InterestVault.kt)、[兴趣回顾](../../app/src/main/java/site/litzs/pulse/interests/InterestHistory.kt) | 用合成时间线验证重复导入、日期缺失、批量导入旧收藏、公开列表只返回一部分。[操作测试](../../app/src/androidTest/java/site/litzs/pulse/InterestJourneyTest.kt)只使用虚构收藏 |
| RSS | [订阅维护](../../app/src/main/java/site/litzs/pulse/ui/FeedsScreen.kt)、[单源计划](../../app/src/main/java/site/litzs/pulse/widget/SourceSchedule.kt)、[文章接口](../../app/src/main/java/site/litzs/pulse/data/RssReaderPort.kt)、[文章工具](../../app/src/main/java/site/litzs/pulse/data/ArticleTools.kt) | 单源与分类抓取、服务异常、维护页不改变已读、切换账号后丢弃旧响应。[维护测试](../../app/src/androidTest/java/site/litzs/pulse/RssWorkflowTest.kt) |

**订阅的含义要写清楚。** 书源订阅属于阅读，文章与视频订阅属于 RSS，AI 额度与节点套餐还有各自的模块。音乐歌单、书架收藏和兴趣专题使用各自的标识与权限。

## 需要协调的改动

| 共用位置 | 先确定的事情 | 合并前至少核对 |
| --- | --- | --- |
| [Sections.kt](../../app/src/main/java/site/litzs/pulse/data/Sections.kt)、[Modules.kt](../../app/src/main/java/site/litzs/pulse/ui/Modules.kt)、[MainActivity.kt](../../app/src/main/java/site/litzs/pulse/MainActivity.kt) | 谁注册稳定 ID、启停逻辑、入口、底栏和返回栈 | 原有底栏选择保持可用，停用后的深链接和桌面卡有去处 |
| [设置](../../app/src/main/java/site/litzs/pulse/ui/PreferencesDesk.kt)、[主题](../../app/src/main/java/site/litzs/pulse/ui/theme/Theme.kt)、[桌面卡](../../app/src/main/java/site/litzs/pulse/widget) | 谁改通用样式和路由，哪些状态仅属于模块 | 多张卡各自保留配置，长标题与大字号可用 |
| [刷新](../../app/src/main/java/site/litzs/pulse/widget/RefreshPlan.kt)、[时长](../../app/src/main/java/site/litzs/pulse/data/ActivityTime.kt)、[备份](../privacy.md) | 任务名、取消条件、计时来源、保存字段与恢复顺序 | 跨午夜、重复恢复、停用中收到旧结果、无服务器 |
| [网关](../../selfhost/gateway.py)、[身份](../../app/src/main/java/site/litzs/pulse/data/PhoneIdentity.kt)、[服务配置](../../app/src/main/java/site/litzs/pulse/data/ServiceProfile.kt) | 协议负责人、权限、版本与旧客户端行为 | 无权限时按原策略拒绝，换账号不串数据，旧服务仍能提供原功能 |
| [测试登记](../../.github/scripts/test-plan.py)、[构建流程](../../.github/workflows/verify.yml)、[应用构建](../../app/build.gradle.kts) | 谁负责依赖、测试分组、版本与打包变化 | 新用例确实执行，原分组无遗漏，发布配置未被功能分支改写 |

同一文件的两项改动并不一定冲突。只有一处注册点、共用状态或数据迁移存在顺序依赖时，按职责分出一个前置 PR。其他任务先完成可单独测试的部分。
