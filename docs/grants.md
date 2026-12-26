# 权限清单与逐设备撤销（B1 约定）

本文记录 Litz 自托管服务的设备能力矩阵、请求与撤权边界。所有示例均为合成标识，不包含真实账号、令牌、密钥或地址。

## 1. 账号、设备与项目矩阵

服务的隔离边界仍是**一库一空间/一家庭**：数据库不可跨账号共享。一个已绑定手机是该空间的管理设备；桌面只读设备（Windows/Mac 使用同一桌面协议）和同步成员设备各自拥有独立令牌、能力清单和撤销状态。手机的签名绑定链不变。

### 同步九类（逐设备服务端限制）

`POST /litz-sync/v1/*` 的九类密文记录分别授权，设备请求拉取、写入、长轮询时由服务端核对当前设备被准许的类别：

| 类别 | 含义 | 新设备 v2 权限 |
| --- | --- | --- |
| `book` | 公开书架书目 | 显式选择才可读写 |
| `position` | 阅读位置 | 显式选择才可读写 |
| `playlist` | 自建歌单 | 显式选择才可读写 |
| `history` | 收听历史 | 显式选择才可读写 |
| `queue` | 续播队列 | 显式选择才可读写 |
| `favorites` | 喜欢的歌曲 | 显式选择才可读写 |
| `read` | RSS 已读 | 显式选择才可读写 |
| `star` | RSS 星标 | 显式选择才可读写 |
| `interest` | 兴趣馆公开收藏 | 显式选择才可读写 |

- 新设备（v2）的 `grants` 必须显式列出上述子集（允许显式空列表，表示任何类别都不可读写）。缺失、重复、未知或非字符串 -> `400`。
- 新邀请由管理设备显式选择类别并绑定到一次性邀请码；新设备兑换时必须提交完全相同的类别集合，否则 `403` 且不消费邀请码。
- 真老库中的旧绑定首次升级时一次性显式迁移为 legacy 九类行（`legacy=1`）；已升级库中缺行、缺表重建或格式异常不再推断任何权限。旧协议（没有 `v` 的 `pair`/`invite`/`devices`）保持原有 JSON 响应形状，新配对的旧协议设备也记录显式 legacy 行。
- 旧协议邀请与新协议设备、或新协议邀请与旧协议设备不能互相兑换（`403` 或 `401`），不会把本地勾选当成服务端授权。
- `push`、`pull`、`wait` 对未准许类别返回 `403`，不写入对象、不推进版本/游标、不进入等待；长轮询每轮重新认证，撤销后旧令牌返回 `401`。迟到重试不会绕过授权。
- `devices` v2 仅 owner 可查看所有设备的 `grants`/`legacy`；普通成员只返回自己的记录（旧协议 `devices {}` 仍保持原有已配对设备列表形状）。`revoke` 删除指定设备及其 grants 行，只影响该设备。
- 真老库（升级前完全没有授权表）首次启动时为现有设备一次性写入显式 legacy 九类行；已升级库（存在授权元数据或升级列）不按缺失行推断权限：缺行、缺表重建、坏 JSON 均按空权限拒绝，push/pull/wait 返回 403、设备列表显示空 grants。旧协议新配对写入显式 legacy 行，不再依赖隐式回退。

### 桌面只读项目（逐设备只读）

桌面凭据仅用于只读接口。每个类别都需要显式选择。

| 能力 | 接口与数据 | 读/写 | 说明 |
| --- | --- | --- | --- |
| `monitor` | `GET /pulse-edge/desktop` 的 `nodes` | 只读 | 主机负载/内存/在线读数，缺失不造零 |
| `usage` | `GET /pulse-edge/desktop` 的 `subscriptions` | 只读 | Codex 剩余额度等现有只读用量 |
| `unread` | `GET /pulse-edge/desktop` 的 `rssUnread` | 只读 | 仅在配置且读取成功时返回 |
| `netease` | `POST /pulse-edge/desktop/netease` | 只读 | 仍需当前网易云账号已绑定/核对；网易云换绑/解绑或缺失绑定代次会使旧 v2 网易云授权和待用邀请失效 |
| `details` | `GET /pulse-edge/desktop` 的扩展设备字段 | 只读 | 需同时授权 monitor。容量、磁盘、上下行、核数、运行时间和近期 CPU 历史 |
| `flow` | `GET /pulse-edge/desktop` 的 `nodes[].traffic` | 只读 | 需同时授权 monitor。仅含主机累计与今日字节、今日起算时间。独立于 details 和 nodes 类别 |
| `processes` | `GET /pulse-edge/desktop/insights/processes/{id}` | 按需只读 | 需同时授权 monitor。沿用采集器许可，只返回程序组及占用 |
| `ops` | `GET /pulse-edge/desktop/insights/` 下的 summary、history/{id}、events/{cursor} | 只读 | 需配置巡检接收服务。无上传、执行备份、解密文件或还原权限 |
| `nas` | `GET /pulse-edge/desktop/insights/nas` | 只读 | 网关过滤后的线路及容器快照，不允许操作容器 |
| `nodes` | 无桌面接口 | 只读（不支持） | 明确列为 unsupported，不伪装成已授权；请求该能力返回 `400` 与 `unsupported:["nodes"]` |

- **账本（BeeCount）**、**远控（电脑快捷操作/PcActions）**、**原书文件**不在桌面或同步能力清单中，不会因服务器地址或同步/配对自动授权，也无法作为 grants 选择。
- 地址只是连接线索，不代表授权；未携带有效设备令牌返回 `401`，新设备显式选择空 `grants` 时 `/desktop` 只返回版本、生成时间、设备标识与空能力列表，不含 `nodes`/`subscriptions`/`rssUnread`，`/desktop/netease` 返回 `403`。
- 网易云在线音频和歌词需要管理员为指定 v2 设备与当前绑定[额外开启播放](server.md#桌面网易云在线播放)。单独授予 `netease` 只允许读取歌单，不授予播放或离线下载。
- 旧桌面绑定（`desktop.sha256` 单令牌）保留原快照能力 `monitor`、`usage`、`unread`；旧版 `desktop-netease-on` 管理员授权文件继续仅对旧绑定有效。旧绑定不会自动获得新的 `netease` 显式设备能力。
- [桌面飞牛入库](server.md#桌面歌单备份到飞牛)由管理员另行授权给一台 v2 电脑。只读歌单、在线播放、旧版令牌和手机接续都不会自动取得这项权限。
- 管理员执行 `desktop-netease-off` 会移除旧管理员文件并全局关闭 v2 网易云能力：所有 v2 设备剥离 `netease`（保留其他能力），含 `netease` 的待用 v2 邀请作废；关闭期间新签发含 `netease` 的码返回 403。之后执行 `desktop-netease-on` 只恢复后续显式授权/旧绑定文件，不复活已被剥离的 v2 设备或已作废邀请。
- 网易云通过网关换绑/解绑或旧库首次生成绑定代次时，服务端在锁内收缩全部 v2 设备的 `netease`（保留 `monitor`/`usage`/`unread` 等其他类别）并移除含 `netease` 的待用邀请；旧设备与旧邀请码均不能读取新账号歌单。旧库缺少 `netease_scope` 时不会默认跨号授权；管理员复开只影响后续显式签发和不属于已撤记录的旧绑定，不复活被剥离的 v2 设备/邀请。

### 桌面授权扩展与回退

手机端的 status 和 issue 响应通过 `extraSupported` 声明扩展类别。设备清单中的 `extraGrants` 是该设备已授权的扩展，原有 `supported` 和设备行的 `grants` 保持基础词表，旧手机能列出和撤销设备，但看不到新增类别。[主机流量](contracts/monitor-samples.md) 使用单独的 `sampleSupported` 和设备行 `sampleGrants`，只识别 `flow`。新版手机合并三组数据。旧手机仍能按设备撤权。签发请求、签发回执、配对兑换和桌面快照的 `grants` 始终是完整列表。未提供扩展的服务只能签发原类别。旧令牌维持原范围。

先升级网关，再按需更新手机和桌面。新接口沿用 HTTPS 和逐设备令牌，拒绝查询参数、请求体与写方法，返回前复查授权。若需要退回仅识别基础类别的旧网关，请先用新版手机作废含扩展的待用邀请并撤销含扩展的设备，其他设备保留。直接回退会让旧网关无法解析含新类别的授权文件。只回退客户端时可保留服务器和其他设备，对需要降级的桌面另签基础类别即可。

## 2. 桌面协议 v2 样例

所有新协议请求都带明确的 `v: 2`，字段严格、拒绝未知/重复字段。手机管理请求仍必须通过原有 `seoul` 签名链 `POST /pulse-edge/desktop/link`。

### 手机管理设备

```json
{"v":2,"action":"issue","grants":["monitor","usage"]}
```

成功响应：

```json
{"v":2,"code":"ABCDEFGHIJKLMNOPQRST","expiresAt":1700000900,
 "ticketId":"0123456789abcdef0123456789abcdef",
 "grants":["monitor","usage"],
 "supported":["monitor","usage","unread","netease"],
 "unsupported":["nodes"]}
```

`ticketId` 是每次成功签发独立生成的 16 字节随机值（32 位小写十六进制），不是配对码或配对码摘要。旧响应字段保持不变。

设备兑换（Mac/Windows 相同）：

```json
{"v":2,"code":"ABCDEFGHIJKLMNOPQRST","grants":["monitor","usage"]}
```

成功响应：

```json
{"v":2,"token":"<43位随机令牌>","device":"0123456789abcdef",
 "grants":["monitor","usage"]}
```

设备列表/撤销/状态：

```json
{"v":2,"action":"devices"}
{"v":2,"action":"revoke","device":"0123456789abcdef"}
{"v":2,"action":"status"}
```

`devices` 成功响应（旧绑定以合成设备号 `legacy` 列出，方便旧绑定可见与撤销）：

```json
{"v":2,"devices":[
  {"device":"0123456789abcdef","grants":["monitor","usage"],"legacy":false},
  {"device":"fedcba9876543210","grants":["netease","unread"],"legacy":false},
  {"device":"legacy","grants":["monitor","unread","usage"],"legacy":true}
]}
```

`status` 还包含 `supported`、`unsupported`、`enabled`、`expiresAt`、`pending`、`legacy` 和当前 `devices`。新协议最多保留 16 台已配对桌面设备和 32 个待配对邀请，两个上限独立计数，可同时满额（16 台设备 + 32 个邀请）；第 33 个待用邀请返回 `400 {"v":2,"error":"capacity"}`，不生成或返回配对码，也不改写状态文件。过期邀请清理、`cancel` 清空待用邀请或成功兑换占用后释放名额；并发争抢最后一个名额时只允许一个请求成功。上版按设备与邀请合计判断，可能已写入最多 48 个待用邀请；此类存量仍可读取、已配对设备和已有邀请保持可用，但在待用邀请降至 32 以下前拒绝新签发，不会静默删除原数据。`cancel` 清空新协议待用码并返回 `{"v":2,"cancelled":N}`（旧 `cancel` 仍返回 `{}`）。

- `status` 新增 `pendingIds`：当前有效 v2 待用票据的 `ticketId` 数组（按值排序），不含升级前没有 `ticketId` 的旧票据。旧票据仍可正常兑换、计入 `pending`，但只能被不带 `ticketId` 的全体 `cancel` 清除或到期/兑换消耗。
- `status.pending` 范围为 0..49，包含历史/上版超限存量（最多 48）和旧协议单码（1）；新签发上限仍为 32 加旧协议 1。`enabled` 可因待用邀请为真，不代表已兑换成功；票据从 `pendingIds` 消失时客户端只能中性提示“已使用、失效或撤销”，并提示查看设备列表，不能断言兑换成功。
- `issue` 请求可额外携带 `replaceId`（必须为有效 v2 `ticketId`）：服务端在同一原子写内仅替换这一张有效票据，旧码与旧 `ticketId` 立即失效并生成新码/新 `ticketId`，其他票据不变；即使待用数已达 32 也可替换（不增加占用）。找不到有效目标（不存在、已兑换、已过期、已撤销、旧无 ID 票据）返回 `409 {"v":2,"error":"not_found"}`，不新发、不修改状态文件；格式非法返回 400 `invalid_fields`。
- `cancel` 请求可额外携带 `ticketId`：仅撤销该有效票据，成功 `cancelled:1`，不存在/已失效 `cancelled:0` 且不影响其他票据（含旧无 ID 票据）；带 `ticketId` 时响应仍为 `{"v":2,"cancelled":N}`，`N` 为 0..48 整数；不带 `ticketId` 保持全体 v2 待用码作废语义。
- 旧服务缺少 `ticketId`/`pendingIds`/`replaceId`/精准 `cancel` 扩展时，客户端应保守处理：不把缺少扩展当作已兑换或失败，不把别人的码默认作废，只展示中性状态并以设备列表为准。

### 设备读取与撤销读回

- 读取 `GET /pulse-edge/desktop`（Bearer 设备令牌）。新设备响应只含已准许项目，并回显 `device` 与排序后的 `grants`；例如只准许 `monitor`、`usage` 时包含 `nodes`、`subscriptions`，不包含 `rssUnread`。
- 撤销后同一令牌再读 `GET /pulse-edge/desktop` 或 `POST /pulse-edge/desktop/netease` 返回 `401`；手机再调 `devices` 读回已无该设备；其他设备令牌继续读到各自能力范围的数据。
- 旧协议（请求体只有 `action`）的 `issue`/`cancel`/`revoke`/`status` 和 `POST /desktop/pair {"code":...}` 保持原有响应形状（旧配对仍只返回 `{"token":...}`）。旧手机执行全局 `revoke` 为故障安全会同时撤销所有新桌面设备；新协议按 `device` 只撤销指定设备。
- 桌面 Rust 新签发只读范围默认全部未勾选并需显式选择；Android `MacPairing` 同样默认不勾选，已绑定设备/已有凭据不改变。同步 Rust 与 Android 新配对（含 O-/R-）必须显式选择类别，不自动全选九类；未配对、新邀请、手动清空、重新打开都保持空选择；旧绑定仅在界面显示为原有九类兼容，不填入新选择。Rust 同步客户端对超过当前会话服务端许可类别的 push/pull/wait 请求在发网前返回 `Grant` 错误。

## 3. 同步协议 v2 样例

### 邀请与兑换

旧协议（保持原样，九类兼容）：

```json
{"code":"M-ABCDEFGHIJKLMNOPQRSTUVWXYZ","check":"<64位hex>"}
```

新协议邀请（管理设备 Bearer）：

```json
{"v":2,"grants":["read","star"]}
```

响应：

```json
{"v":2,"code":"M-ABCDEFGHIJKLMNOPQRSTUVWXYZ","expires":1700000900,
 "grants":["read","star"]}
```

新设备兑换：

```json
{"v":2,"code":"M-ABCDEFGHIJKLMNOPQRSTUVWXYZ",
 "check":"<64位hex>","grants":["read","star"]}
```

响应：

```json
{"v":2,"device":"0123456789abcdef","token":"<43位随机令牌>",
 "owner":false,"vault":"0123456789abcdef0123456789abcdef",
 "grants":["read","star"]}
```

未准许类别的 `push`、`pull`、`wait` 返回 `403 {}`；缺少字段/未知类别/重复类别返回 `400 {}`。管理设备用 `{"v":2,"grants":[...]}` 发邀请、`{"v":2}` 查设备列表（owner 全部、普通成员仅自身）、`{"v":2,"device":"..."}` 撤销单台设备；旧 `{}` / `{"device":"..."}` 请求保持原响应。owner 恢复或撤销 owner 时只移除被删设备的 grants，并同步清理全部失效邀请的授权镜像；普通成员撤销只移除自身记录。

## 4. 兼容、迁移与未支持边界

- 数据库迁移新增 `sync_device_grants`、`sync_invite_grants`、`sync_grant_meta` 表及 `codes.grants` 列，桌面新增独立文件 `desktop-devices.v1.json`；不修改任何现有令牌、加密算法或同步密文格式。真老库首次启动时显式迁移为 legacy 行，已升级库缺行/坏格式按空权限拒绝。同步快照恢复仍不携带设备令牌/授权记录，恢复后须按原流程重新配对。
- 与 A7 代次组合时：保留 `authority`/`revoked_devices` 表与 `owner_code`/`revoke` 中的代次递增和撤销墓碑；同一事务内同时执行本返修的 owner 授权行移除、邀请清理和成员隔离。另须在 `vault.snapshot` 调用 `sync_grants.ensure(db)` 后显式 `commit()`，再开始复制事务（否则 SQLite 报事务嵌套）。
- 旧客户端请求旧协议仍可用；新客户端请求新协议遇到旧服务拒绝时，应提示“服务器不支持按设备选择授权”，不得退回全量或旧协议静默扩权。
- 上版超限待用邀请（33～48 个，达到旧版合计检查可写出的结构上限）按只读兼容存量保留：状态、设备列表、已配对令牌读取和既有邀请兑换继续工作，待用名额满时新签发失败且不改动文件；原有待用邀请过期、取消或兑换使数量下降后恢复新签发。超过旧版可达上限的状态仍按损坏状态拒绝。
- 旧全局撤权（旧协议手机/CLI）会同时清除旧令牌与 v2 设备/邀请；若 v2 状态写入失败，不再吞掉失败返回 200，而是 HTTP 返回通用 503 空响应（不包含原始错误），CLI 返回通用失败提示。旧令牌已按故障安全先清除，修复后可幂等重试完成 v2 清理。
- `nodes` 节点管理当前没有桌面只读接口，服务端在 v2 状态/配对能力响应中明确列为 `unsupported`；账本、远控、原书不属于可授予能力。
- 本次只提供服务端与桌面 Rust 协议接入；Android 管理界面与新客户端交互由后续岗位接入。真实网关部署、系统钥匙串/证书、真实账号与多设备现场仍需按发布流程复核。
- 桌面 Rust 配对界面在 `pair` 模式要求显式勾选只读范围并发送 `v:2` 请求，读取响应只展示服务端返回的字段；遇到旧服务拒绝时提示更新服务器，不回退成全量授权。同步 Rust 页面为邀请和配对发送所选服务端类别，设备页通过 `devices` v2 读回每台设备的类别并在撤销后刷新列表；旧同步会话没有服务端类别记录时仍按旧绑定九类兼容显示。
- Android 与 Rust 的日常「同步范围」选项另受当前设备有效服务端授权约束：新设备（v2）按显式 `grants`（含空集）禁用并说明未获准类别，旧绑定保留九类兼容但不会自动全选；已保存的遗留勾选在运行、传输和提交前过滤，未获准类别不会发送，本机未发送内容与资料保留。设备页/「核对当前设备授权」通过 `devices` v2 读回本机行后收紧已撤权类别，非旧绑定缺少授权列表按空权限失败封闭，离线沿用上次确认范围且不扩大权限；管理员新邀请和首次/恢复配对仍为显式选择，不受当前设备日常范围限制。服务端和传输层的 401/403 强制校验继续保留。
