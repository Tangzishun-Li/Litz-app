# Read You 接入设计

[探索提案](../README.md) · [项目首页](../../../README.md)

**工作台 / 收藏馆 → RSS 阅读** 直接进入[最新文章](../../rss-reader.md)，「接着读」直达当前账号缓存的正文。**订阅维护 → 阅读** 保留原入口。**订阅维护 → 订阅源或视频订阅 → 单源详情 → 预览文章** 继续提供单源只读预览。原阅读器的安装和数据不变。

## 最新文章

- `Part.RSS`、`OPEN_RSS` 和既有刷新键仍属于维护。`Part.READ_YOU` 及 `OPEN_READ_YOU` 用于独立阅读。新键缺省时沿用旧 RSS 开关，首次切换维护前保存原值。便携设置不能重新启用本机已停用的阅读。旧文章卡的 `OPEN_RSS` 加旧版阅读标志会转入阅读，普通维护卡不会跳转。
- 阅读和维护分别取消网络请求与失效旧回调。周期阅读沿用原工作名称和约束，仅替换旧共享标签，停用时使旧任务票据失效。两者共享已核实的网关身份，阅读只读取目录、最新文章及显式文章标记，不能提交抓取。直连和本地账号不跟随网关换号。续读 ID 与可选署名使用现有账号库的元数据表，清理文章时同步移除。
- [ReaderSession](../../../app/src/main/java/site/litzs/pulse/rss/ReaderSession.kt) 实现 v1 阅读接口。网关、直连和本地账号分别创建会话，切换或停用会取消进行中的请求。文章、偏好、有效喜好与待写回意图由 [ReaderStore](../../../app/src/main/java/site/litzs/pulse/rss/ReaderStore.kt) 在独立事务中维护。新安装或直接升级时按需建库，旧草稿库逐步增加封面、全文和本地已读索引。无需启动中间版本。
- 网关在 `GET /rss` 明确声明 `inbox` 和 `articleFlags`。签名 `POST /rss/inbox` 沿用预览参数，允许省略 `feed` 表示所有现有订阅。返回当前账号、请求源或空值、文章和后续游标。上游每页限 8 MiB，单篇正文最多 48,000 字符并标明截断。
- 公开网关的 `POST /rss/inbox` 支持三个可选布尔参数。仅在 `inlineImages` 为真时，`items[].content` 的插图位置写入无属性标记 `<figure></figure>`，对应同一项 `images` 中按出现顺序排列的 `{src, alt}`，每篇最多 16 项。只保留截断前的完整标记。地址相对文章链接解析为 HTTPS，过滤隐藏元素、跟踪像素、凭据和 IP 字面量，不请求图站。客户端按原序号再次校验，非法项不能顶替其他图的位置。`includeAuthor` 为真时可选返回 `items[].author`，纯文本最多 120 字，不含邮箱或网址。缺字段、旧请求和旧网关均可照常阅读。`/rss/preview` 与 `/rss/flags` 不变。
- 仅当请求中的 `includeMedia` 为布尔真时，`items[]` 可增加两个可缺省的 HTTPS 字符串。`sourceIcon` 优先取已核对订阅的 `iconUrl`，其次取 `htmlUrl` 所在站点的 `/favicon.ico`。FreshRSS 的 `f.php` 仅接受 6 至 64 位十六进制摘要本身、`h=摘要` 或 `h=摘要&t=时间`。带 `h=` 的形式还接受恰好 11 位的 URL 安全 Base64 摘要（字母、数字、下划线或短横线，无补位）。时间为 1 至 12 位十进制数字，额外查询字段会被拒绝。根相对图标地址以 FreshRSS 服务站点为基准，网关返回绝对地址。`thumbnail` 优先取可见正文图，其次取另一份正文或摘要的配图及可用的图片附件。保留 `content` 和 `summary` 中可读文字更多的一份。只请求封面时不会改动行内图协议。网关不下载外站资源，也不返回订阅地址。缺字段时仍可使用原有行内图或文章站点的图标。
- 已配对网关的 Android 客户端还会在签名的 `POST /rss/inbox` 请求中带 `includePrivateImages: true`。公开自托管和旧网关忽略它，继续返回原有内容。支持该扩展的网关仅在客户端选择后，可在 `sourceIcon`、`thumbnail`、`images[].src` 使用 `litz-rss:` 加 64 位小写十六进制编号，指向账号有权读取的本站图片。不得下发原路径、凭据或任意 URL 代理。仅在签名网关会话中识别这些编号，正文文本、外链、直连、Markdown 和原站全文不能指定它们。
- 取图复用手机签名，在当前网关固定的 `POST /rss/image` 发送 `account`（原网关账号标识）和 `id`（不带前缀的编号）。仅接受 HTTP 200 的原始 `image/png`、`image/jpeg`、`image/webp`、`image/gif` 或 `image/x-icon`，最大 2 MiB。网关须复核账号和资源归属，未授权或失效返回空 401 或 404。客户端不跟随跳转，不向外站重试，不展示编号，沿用载图开关、取消与账号缓存。重新同步可取得更新的引用。
- [手机端资源访问](../../../app/src/main/java/site/litzs/pulse/rss/ReaderWeb.kt)对外站只允许合适的 HTTPS 地址。检查每次连接实际使用的所有 DNS 记录，关闭代理、自动跳转与失败重试，不带登录、签名或 Cookie。原站返回最多 2 MiB，图片最多 5 MiB，限制解码尺寸与并发。两个自动访问开关仅作用于当前账号。常见跟踪特征会被过滤，仍不能保证识别每个跟踪链接。
- 文章库沿用已有表结构，`icon.`、`cover.` 与 `auto.` 元数据分别保存头像、全文封面和自动提取状态。原有手动下载不参加自动缓存的 32 篇淘汰。清除本篇全文后相同链接不再自动提取，链接改变会废弃旧记录。迟到响应需再次核对会话、文章、偏好和停用状态。[图片缓存](../../../app/src/main/java/site/litzs/pulse/rss/ReaderImageCache.kt)按账号分目录，系统可回收，失效后可重新载入。
- 签名 `POST /rss/flags` 接受 `account`、`field`（read 或 starred）、布尔 `value` 和一至十二条含 `feed`、`id` 的 `items`。网关重新核对订阅和每篇的来源。客户端核验返回的账号及 `accepted` 完整字符串 ID 集合。任一批次中断时保留未确认项，迟到的结果不能覆盖反向操作。
- 原版阅读助手单独使用直连 FreshRSS 的同站接口。服务器简报按次确认，手机不自动上传阅读轨迹，本机简报可离线运行。公开网关无需配置助手。移植版本、声明及改动见[组件清单](../../open-source.md)。

## 已实现的只读路径

| 环节 | 约定 |
| --- | --- |
| 状态与授权 | 网关继续使用原有设备签名。成功读取 `GET /rss` 后，在 `capabilities` 中分别声明 `preview`、`renameCategory`。新客户端仅在收到明确能力和账号标识后提供新入口。旧网关继续使用原有维护操作。原客户端可以忽略新字段 |
| 账号与来源 | 网关用规范化 FreshRSS 根地址与用户名的 SHA-256 摘要作账号标识。它仅用于区分数据，不能代替签名。更换密码不改变标识。新客户端提交维护和预览请求时携带当前标识。网关拒绝过期账号和未订阅的来源。文章 ID 保留为原始字符串 |
| 单源预览 | `POST /rss/preview` 的签名正文包括 `account`、已订阅的数字 `feed`、`view`（recent、unread 或 starred）、`limit`（1–12）与可选 `cursor`。网关只读已有订阅的 Google Reader 数据，逐条核对来源。每篇最多返回约 4,000 字符的纯文本、标题、时间（Unix 秒）、未读与星标状态。页面不执行脚本、不下载媒体、不提交阅读状态 |
| 分页、失败与停止 | [RssEntrySource](../../../app/src/main/java/site/litzs/pulse/data/RssReaderPort.kt) 是原 v1 接口的只读部分。[ScopedPreview](../../../app/src/main/java/site/litzs/pulse/data/RssPreview.kt) 检查请求前后的账号、来源和会话。切换筛选取消旧页，重复文章与游标不会循环追加。读取失败保留已加载页，重试沿用原游标。关闭预览后不保存正文、标题或游标到存档和桌面卡 |
| 分类与视频 | 已确认为文件夹的分类可用 `POST /rss/rename-category/{id}` 提交 `account` 和新 `title`。网关重新检查目录类型和重名冲突。分类 ID 取自分类名，改名后重新读取列表。单源计划以源 ID 关联，不随分类改名丢失。视频重复添加会提示已订阅 |
| 健康与抓取 | `problems` 只传诊断代码。缺少未读数和空分类时分别提示。读取状态不会触发抓取。标准网关仅在配置了固定抓取端点时提供全量抓取。单源、分类及异常抓取仅供相应服务使用，不会扩大范围。已发到服务器的操作无法通过关闭手机端撤回 |

### 升级与回退

- 旧版 `feed_state` 仍可读。新版在同一份本机缓存中增加连接摘要和上次成功同步时间。没有新字段时沿用原有更新时间，缺少时间记录时明确提示。服务异常时只重用当前连接、同一账号的缓存。切换账号或网关明确拒绝旧账号时移除旧的订阅列表缓存并关闭预览。重新读取成功后会生成当前账号的缓存。旧账号的在途结果不会用于新账号。
- 旧版单源计划使用连接摘要与源 ID。升级后第一次取得的账号沿用该前缀，后续账号另用独立前缀。旧数据缺少 FreshRSS 身份，若升级时也要换账号，请先用原账号同步。切换账号会取消旧通知和在途请求，关闭全局抓取授权。切换时关闭 RSS 计划编辑器和移除确认框。先前排队的保存、移除操作会失效，即使新账号存在同编号的订阅源。切回原账号会恢复该账号已保存的单源计划。停用 RSS 保留本机记录和计划。
- 从未返回过账号标识的旧网关仍可使用原有功能。同一连接取得过账号标识后，若回退到不提供标识的网关，客户端将暂停维护和计划抓取，直到能再次核对账号。无需改安装包名、签名、数据库或备份版本。旧客户端不认识多账号计划，降级前先关闭自动抓取并核对当前账号。回退客户端不会撤销服务器已接受的分类改名、移动和视频订阅。
- 参考 FreshRSS 的 [Google Reader 接口](https://freshrss.github.io/FreshRSS/en/developers/06_GoogleReader_API.html) 和[接口实现](https://github.com/FreshRSS/FreshRSS/blob/edge/p/api/greader.php)核对协议。没有引入上游实现或新依赖。验证入口为 [网关测试](../../../selfhost/test_gateway.py)、[JVM 合约测试](../../../app/src/test/java/site/litzs/pulse/ArticleToolsTest.kt)和[设备场景](../../../app/src/androidTest/java/site/litzs/pulse/RssWorkflowTest.kt)。

以下保留设计对照。实际版本已开放独立导航和应用设置入口。工作台不会自动展示文章标题，文章卡需显式启用。单篇 AI 翻译等设想仍未启用。

## 模块放在哪里

| 入口 | 主要内容 | 操作边界 |
| --- | --- | --- |
| 工作台 | RSS 阅读、接着读 | 直达最新文章或当前账号的缓存正文 |
| 收藏馆或用户固定的底栏位置 | 订阅阅读。最新文章、未读、星标、分类可直接切换 | 复用现有三个可换位置，不增加固定页签 |
| 订阅维护 | 订阅源、服务健康、视频订阅 | 保留抓取、移动、重试和暂停入口。维护页不标记文章已读 |
| 设置 → 模块与底部导航 | 阅读入口和同步开关 | 关闭模块先撤销任务和通知，再清空桌面投影。已有缓存留在原账号内 |
| 设置 → 刷新与提醒 | 维护计划、单源例外、前台优先级 | 文章同步由「设置 → RSS 阅读 → 同步与提醒」单独管理，抓取授权单独确认 |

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

代码见 [RssReaderPort.kt](../../../app/src/main/java/site/litzs/pulse/data/RssReaderPort.kt) 和 [ArticleTools.kt](../../../app/src/main/java/site/litzs/pulse/data/ArticleTools.kt)。原读写接口版本保持为 1，新增接口可选。表中的早期调研修订与实际[移植修订](../../open-source.md)分别记录。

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
