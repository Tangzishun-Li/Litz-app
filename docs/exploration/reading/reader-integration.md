# Read You 接入设计

[探索提案](../README.md) · [项目首页](../../../README.md)

当前版本提供 FreshRSS 订阅维护、单源计划、服务健康和视频订阅。本文记录文章阅读模块的预留设计。没有导入 Read You 的数据库、账号、源码或定时任务。未安装适配器时不会发出文章、翻译或摘要请求。

## 模块放在哪里

| 入口 | 主要内容 | 操作边界 |
| --- | --- | --- |
| 工作台 | 未读变化、上次同步时间、最近一次缓存的头条 | 点数字到未读列表，点标题到正文。首次使用前沿用订阅维护入口 |
| 收藏馆或用户固定的底栏位置 | 订阅阅读。收件箱、未读、星标、分类可直接切换 | 复用现有三个可换位置，不增加固定页签 |
| 订阅维护 | 订阅源、服务健康、视频订阅 | 保留抓取、移动、重试和暂停入口。维护页不标记文章已读 |
| 设置 → 模块与底部导航 | 阅读入口和同步开关 | 关闭模块先撤销任务和通知，再清空桌面投影。已有缓存留在原账号内 |
| 设置 → 刷新与提醒 | 账户默认计划、单源例外、前台优先级 | 同一账号由一个调度器归并，文章与状态共用网络条件，抓取授权单独确认 |

## 排版与返回

- 手机首屏用白底和墨蓝标题。标题下方只放账号、上次同步和筛选。列表按日期分段，标题最多两行，正文摘要一到三行。来源、时间与未读状态同一行，缩略图在右侧，无图时留给文字。
- 正文独立全屏打开。原文、译文与摘要使用同一字体层级，生成内容始终带有来源标识。保留原文入口、分享和星标。切换视图保留定位，返回落在原文章行。
- 宽屏按可用宽度分列表与详情，优先保留正文行宽。分类侧栏只在空间足够时展示。左、右系统边缘保留预测性返回。正文选区、图片和对话框优先处理自己的关闭动作。
- 预览使用 Litz 已有的浅色纸面和蓝绿点缀。深色正文和大字体需要单独检查对比度，避免把网络状态或标题画进图片。

## 接口归属

| 现有来源 | Litz 合约 | 接入时需要验证 |
| --- | --- | --- |
| [GoogleReaderRssService](https://github.com/Tangzishun-Li/ReadYou/blob/d2b979ccad9a3e54b9499929a9dc2824578b0fd9/app/src/main/java/me/ash/reader/domain/service/GoogleReaderRssService.kt) | `RssReaderPort.observe / sync / update` | 每个账号使用独立的本地命名空间。远端 ID 作为不透明字符串，不能从标题或 URL 猜测。失败的已读和星标操作保留到下一次重试 |
| [ArticleDao](https://github.com/Tangzishun-Li/ReadYou/blob/d2b979ccad9a3e54b9499929a9dc2824578b0fd9/app/src/main/java/me/ash/reader/domain/repository/ArticleDao.kt) | `entries(account, RssQuery)` 返回 `RssBatch` | 使用数据库分页和游标。账号下保存外部分类、订阅 ID 与本地稳定 Long 键的双向映射。文章 ID 不做数字转换 |
| [SyncWorker](https://github.com/Tangzishun-Li/ReadYou/blob/d2b979ccad9a3e54b9499929a9dc2824578b0fd9/app/src/main/java/me/ash/reader/domain/service/SyncWorker.kt) | `RefreshPlan.RSS` 和 `SourceSchedule` 负责时机，读取器执行一次同步 | 禁止两个模块重复注册相同工作。断网显示缓存，恢复后续传。切换账号丢弃旧结果 |
| [Settings](https://github.com/Tangzishun-Li/ReadYou/blob/d2b979ccad9a3e54b9499929a9dc2824578b0fd9/app/src/main/java/me/ash/reader/infrastructure/preference/Settings.kt) | 外观继承 Litz，账号参数和阅读偏好分开保存 | 字体、底栏、通知、网络限制共享。行距、图文密度、加载全文、滚动标已读、归档期限、仅充电同步和排除列表按账号保留 |
| [WidgetRepository](https://github.com/Tangzishun-Li/ReadYou/blob/d2b979ccad9a3e54b9499929a9dc2824578b0fd9/app/src/main/java/me/ash/reader/ui/widget/WidgetRepository.kt) | `ArticleSnapshot` → `ArticleGlance` | 单张桌面卡绑定一个账号，可选分类、来源或星标。先读同账户缓存，不在绘制函数联网 |

代码预留在 [RssReaderPort.kt](../../../app/src/main/java/site/litzs/pulse/data/RssReaderPort.kt) 和 [ArticleTools.kt](../../../app/src/main/java/site/litzs/pulse/data/ArticleTools.kt)。原读写接口版本保持为 1，新增接口可选。正式合并前需核对所选版本的[上游许可](https://github.com/Tangzishun-Li/ReadYou/blob/d2b979ccad9a3e54b9499929a9dc2824578b0fd9/LICENSE)、第三方依赖和归属说明。

## AI 与桌面卡

应用授权和适配器能力同时匹配才允许处理。权限按账号、源、操作、执行位置分别授予，默认全关。拉取正文、翻译、摘要各有独立入口。服务器处理、手机调用用户选择的 API、纯离线模型三种方式分别授权。手机访问 API 仍可能向第三方发送内容。离线失败不得自行改用联网服务。

正文请求只携带账号内的文章引用。翻译和摘要请求限制纯文本长度。接入时要在提交前展示将发送的范围和目的地，清理脚本、隐藏文字与跟踪参数。服务凭据由各自适配器管理。缓存键按账号、源、文章标识、版本、处理类型、线路、目标语言和模型配置隔离。切换账号或更换适配器后拒收旧结果。

| 可以放在桌面 | 只在应用中完成 |
| --- | --- |
| 默认仅显示未读数和更新时间。允许展示内容后可选标题列表、星标、已缓存封面或摘要入口 | 完整正文、交互网页、登录、密钥、批量已读与删除、发送内容给模型、完整原文对照 |
| 小卡只放数量。宽卡建议两到三条标题。大卡最多五条 | 缓存缺失时提示打开应用。禁止桌面卡直接执行外部脚本或触发按量计费 |

当前的桌面数据合约只传数量、标题和时间。封面与摘要是预留能力，正式接入前需要单独的已授权缓存接口。

## 后续验收

1. 用临时账号测试相同文章 ID、跨账号切换、分页去重、重试与撤回星标。
2. 按来源验证关闭、仅手动、周计划、低电量与离线恢复。停用模块后检查任务、请求和通知全部停止。
3. 验证正文选择、手势返回、小屏大字、无图列表、离线缓存与桌面隐私开关。
4. 为每条处理线路分别覆盖明确授权、拒绝、撤销、超时、错账号、模型配置变更和缓存隔离。现有 [ArticleToolsTest](../../../app/src/test/java/site/litzs/pulse/ArticleToolsTest.kt) 已用虚构数据检查基础合约。
