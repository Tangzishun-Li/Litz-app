# 状态判定合成样本表（A1）

手机端与桌面参考使用同一组脱敏合成输入，时间均为 Unix 秒。手机端规则集中在 [StatusRules.kt](../app/src/main/java/site/litzs/pulse/data/StatusRules.kt)，设备解析在 [PulseService.kt](../app/src/main/java/site/litzs/pulse/data/PulseService.kt)，显示入口在 [Monitors.kt](../app/src/main/java/site/litzs/pulse/ui/Monitors.kt)、[Workspace.kt](../app/src/main/java/site/litzs/pulse/ui/Workspace.kt) 和 [SubscriptionDesk.kt](../app/src/main/java/site/litzs/pulse/ui/SubscriptionDesk.kt)。Windows、macOS 与 Android 的合成样本、字段和授权边界见[三端采样约定](contracts/monitor-samples.md)。

## 设备监控与工作台

| 样本 | 合成输入（`now=1000`） | 手机端判定与显示 | 桌面参考 `eca01a5` | 防回归要点 |
| --- | --- | --- | --- | --- |
| 真实零用量 | `{"seen":995,"cpu":0,"memory":0,"disk":0}` | `有效`，在线；卡片显示 `0%`，不显示 `—` | `host_freshness` 为 `Valid`，读数 0 仍是有效读数 | 0 不能被当成缺失 |
| 无数据/旧服务缺时间 | `{}` 或缺少 `seen/measured_at/collectedAt` | `未采` 或 `缺少采样时间`/`缺少有效读数`；卡片显示真实采样时刻或 `采样时间未知`，不显示假零 | `Missing`；缺少 `measuredAt` 且有读数时不会变为在线 | 缺字段不导致整组解析失败 |
| 采样过期 | `{"seen":964,"cpu":10,"memory":40}`（年龄 36 秒） | `过期`，显示 `采样已过期` 与上次时间；**不叫离线** | `Stale`；超过 35 秒只降为过期 | 模糊的旧样本不能被推断为确证离线 |
| 明确主机离线 | `{"seen":990,"online":false}` 或 `{"status":"offline"}` | `确证离线`，显示 `已离线`；保留最后采样时刻 | 详情 `status=offline` → `Offline`（`确证离线`） | 只有明确状态才显示离线 |
| 网络失败看缓存 | `fleetError != null` + 已有 `fleet` | 提示“显示已缓存的数据”；总览在线/待确认显示 `—`，卡片标 `上次记录`；不把全部主机写成未在线 | 整次刷新失败保留上次报告并标“断网”；`REVOKED` 清除本次只读结果 | 断网不能把七台主机一起误报离线 |
| 失去授权 | `/nodes` 返回 401/403，或签名/绑定失效 | 清除监控快照并暂停自动读取，检查时间和绑定后手动刷新 | 只读授权撤销后清除只读结果并提示重新授权 | 授权错误与服务离线分开 |
| 个别服务异常 | `hub_missing:true` 或 `local_missing:true`，其余节点仍新鲜 | 仅提示“部分服务暂无法连接”；可确认节点仍有效，旧样本只标过期，来源失败节点标 `服务暂不可用` | 详情失败保留摘要；节点按逐项状态处理 | 单侧断网不能把整组设备标离线 |
| 设备端桌面通道 | `desktop.checked=100, online=true` | 35 秒内 `Online`；36 秒 `Stale`（状态已过期）；`online=false` 为 `Offline`（已离线）；缺 `online/checked` 为 `Missing`（待确认） | `Host::live` 要求 `online`、采样时间在 35 秒内且有读数 | 未知、离线、过期四态独立 |
| 旧接口缺资源明细字段 | `{"seen":995,"cpu":10,"memory":20}`（缺 `cores`、`memory_gb`、`disk`、`disk_gb`、`uptime`） | 资源明细显示 `未提供` 或 `20.0% · 总量未提供`；不显示 `0 核`、`0.00 / 0.00 GiB`、`0.0 / 0.0 GiB`、`0 天 0 小时 0 分钟` | 缺字段保持未知，不伪造零值 | 缺省解析零值不得直接展示 |
| 真实零资源明细 | `{"seen":995,"cpu":0,"memory":0,"cores":0,"memory_gb":0,"disk":0,"disk_gb":0,"uptime":0}` | 明确采样为零时显示 `0 核`、`0.00 / 0.00 GiB`、`0.0 / 0.0 GiB`、`0 天 0 小时 0 分钟` | 已知零值保留，不与未知混淆 | 零值不能被“未提供”吞掉 |
| 旧接口/部分回退缺服务器时间 | `/nodes` 暂时中断、仅本地 `/node` 可用，响应缺 `Date` 或服务端 `now` 缺失 | `now` 标为 `0`/未知，本地样本显示为待确认/上次记录而非新鲜或过期；不写入手机墙钟，也不拿样本 `seen` 当 `now` | 来源可保留，时间未知不得当作有效采样 | 写缓存高水位仍保留，后续落后旧报告拒收 |

手机端总览/工作台主机卡状态对应：在线 `Valid`、待确认/已过期 `Stale/Missing`、已离线 `Offline`；`hub_missing/local_missing` 是来源状态，来源不可用时该组旧记录不计在线。

**时钟偏差与缓存年龄口径**：样本新鲜度只使用服务端时钟。`fleet.now` 与 `seen`、`desktop.checked`、`linked.expires` 比较；页面把当前时间表示为 `fleet.now + 本地单调流逝`，本机 `System.currentTimeMillis()` 不参与服务器样本判定，因此手机与服务器相差数分钟也不会把有效样本误判为过期或反向续命。`/nodes` 失败回退到本地 `/node` 时，部分快照只用该响应的服务器 HTTP `Date` 头作为 `now`；缺少/非法时写 `now=0` 表示未知，绝不使用手机墙钟或样本自身 `seen` 自证新鲜。快照保存保留服务器时间高水位（`_server_now`）并对落后旧报告拒收；`PulseViewModel.loadNodes` 仅在保存结果真正推进了服务器时间（`Advanced`）时记录新的 `PulseUi.fleetReceivedElapsed`（`elapsedRealtime`）并置 `fresh=true`，落后/拒收快照不刷新旧 receipt，未知时间部分快照清除 `fresh`（保留旧 receipt）。离开再返回页面仍按原接收时刻继续计时，快照或页面缓存超过 60 秒一律降为“上次记录/待刷新”，不会永久显示在线。缓存加载阶段 `fresh=false` 直接使用上次记录，不重新计为新鲜。

**节点来源与合并口径**：主服务 `/nodes` 拥有 `pc/linux/windows` 节点及 `desktop/pc_metrics`，本地 `/node` 拥有 `seoul` 与 `linked` 映射。`hub_missing` 时保留主服务上次节点/桌面样本并显示旧状态，不用缺失字段清空；`local_missing` 时不把 `/node` 的缺失或 `/nodes` 里的空 `linked` 当作解绑，保留上次确认的 `seoul/linked` 与节点样本。只有 `/node` 成功且权威显式返回 `linked` 对象（包括 `{}`）才更新映射：显式空集合清除旧授权及 `nodes` 中未绑定 ID，绝不因 `hub_missing` 恢复；缺字段/来源不可达保留旧映射。完整成功响应省略的主节点不回填旧样本；同节点保留较新采样，避免旧数据倒灌。

### 手机设备页与固定卡片

- 设备页和设备小组件用同一份 `FleetClock` 与 `HostView`。上报时间比服务端时间早 5 秒时，收到后再过 30 秒仍可在线，再过 31 秒显示过期。第 61 秒整份快照按缓存处理。明确离线、缺少有效读数和来源失败分别显示，主电脑通道状态不替代按需采样时间。
- 本地快照增加 `_received_elapsed` 和 `_receipt_owner`，只接受当前进程保存的单调时间。相同时间的响应不会延长有效期，来自网络的同名字段无效。旧快照、进程重启和时间无法核实的记录按缓存显示，今日流量未知。下一次服务端时间推进后恢复正常，无需清数据或重新绑定。短暂网络故障只在进程内标记相应快照，保留原始数据和时间。
- 过期或断网后，前台页面仍按服务端时间推算下一个北京时间零点，回到前台也重新判断。今日流量只覆盖北京时间当日首个可统计读数到本次采样的实际区间，标出起点。跨日隐藏旧区间与今日值，保留累计值。桌面读取流量仍须同时有 `monitor` 和单独勾选的 `flow`，不从 `details`、独立节点或旧授权推导。
- 页面、后台刷新、卡片操作和电脑采样在请求前与处理拒绝时核对启动版本。绑定或授权改变、设备停启会使旧结果失效。保存后在 IO 线程复查授权版本和当前快照，再串行写趋势、发提醒。撤权与这一步共用同一把协程锁，网络请求、等待回包和卡片刷新均在锁外。新授权即便收到相同内容，也不接收旧任务的写入。

## 额度显示与提醒

| 样本 | 合成输入（`now=1_000_000`） | 手机端判定与显示 | 防回归要点 |
| --- | --- | --- | --- |
| 真实零余额/额度 | `measuredAt=999990`，窗口 `remaining=0`，`resetsAt>now` | `Valid`，显示 `0%`；非 Codex 最长 24 小时，Codex 最长 2 小时 | 明确 0% 仍有效，不写 `—` |
| 缺少采样时间（旧接口/旧快照） | `measuredAt=null`，窗口仍存在 | `Missing`，显示 `缺少采样时间`，不显示数值、不当成 0% 或恢复 | 旧 Codex 响应缺少 `measuredAt` 时保留原始窗口但采样时间未知 |
| 采样已过期 | 非 Codex `measuredAt=now-24h-1`，或 Codex `now-2h-1` | `Stale`，显示 `额度采样已过期 · 距上次采样已超过 24/2 小时`；不显示当前数值 | Codex 7200 秒边界含端点；过期窗口不写零 |
| 同步失败（缓存新鲜） | `failed=true` 且采样仍在阈值内 | 仅该服务标 `最近同步失败 · <原因>`，数值标为上次/缓存并显示上次采样时间；其他服务照常 | 个别服务异常不扩大为全部额度异常 |
| 同步失败（缓存过期） | `failed=true` 且采样超阈值 | 失败原因 + 过期依据；隐藏当前数值，标 `上次余额`（若有）与采样时间 | 失败不能把过期缓存写零 |
| 重置换算过期窗口 | `resetsAt<=now` | 该窗口从当前窗口移除；没有当前窗口时显示“暂无有效读数/已过期”，不显示 0% | 重置时间过去不是补充额度，也不是恢复证据 |
| 低余量提醒恢复 | 先前低余量，后续 epoch 过期、缺失、失败或无窗口 | 保持低余量状态，不发送恢复；只有同一账号、同一窗口的新鲜有效读数不再低于阈值才恢复 | 过期/失败不误报恢复 |
| 旧服务字段兼容 | 缺少可选 `status`、`measured_at`、`collected_at` 或数值字段 | `status/online` 缺失时按时间与读数判断；时间缺失显示未知；缺失指标使用“未提供”占位，不用 0 填充；失败原因按服务 ID 保存并在成功/换绑/移除时清理 | 解析不因单个节点或旧字段失败 |

### 本地重绘与停用

额度卡片按各来源的采样时间和每个窗口的重置时间取最近边界。Codex 第 7201 秒过期，其他来源（含文件）第 86401 秒过期。已过期的读数只触发一次即时重绘，之后继续等待其余来源或窗口。重绘不会触发网络刷新或发送恢复提醒。

设备卡片在活动会话内按状态边界重绘，并为会话结束后的固定卡片安排一次性本地任务。系统可能延迟后台任务，实际重绘时按届时的时间重新判定。关闭相应模块会停止页面计时并取消该模块的重绘和刷新，移除最后一张卡片时取消该类卡片的重绘。重新启用后沿用原来的采集计划。

## 合成验证入口

- JVM 规则：`FleetTest`（[FleetTest.kt](../app/src/test/java/site/litzs/pulse/FleetTest.kt)）与 `QuotaFormatTest`（[QuotaFormatTest.kt](../app/src/test/java/site/litzs/pulse/QuotaFormatTest.kt)）覆盖设备/桌面路由四态、真实零值、缺失时间、部分来源失败、额度 2/24 小时边界、失败缓存及不过期误报恢复。
- 设备资源与时钟回归：`FleetTest` 新覆盖旧接口资源字段缺失/部分已知/真实零/满字段格式化，以及 `fleet.now + 本地流逝`、35 秒样本边界、60 秒缓存过期、HTTP `Date` 解析、高水位拒收与 receipt 刷新边界；`GatewayStatusTest`（[GatewayStatusTest.kt](../app/src/androidTest/java/site/litzs/pulse/GatewayStatusTest.kt)）通过 Compose 实际渲染设备详情与设备总览/工作台，验证缺字段显示“未提供”、真实零显示为零，以及本机时间与服务器 `fleet.now` 大幅偏差时仍按服务器基准判定在线。`MobileShelfTest.syntheticStatusSamples` 另外锁定 `/nodes` 中断 + 本地 `/node` 在手机时钟 ±300 秒偏差下的部分快照时间、保存合并与旧报告拒收；`MobileShelfTest.fleetMergeRespectsSourceOwnershipAndExplicitUnbind` 覆盖主服务缺失保留 pc 等旧样本、本地显式空 linked 解绑并剔除旧节点、local_missing/缺字段保留 linked、完整响应不回填省略节点及同节点防旧数据倒灌。
- `WidgetDataCardsTest` 对照设备页状态，覆盖时钟偏差、35/36 秒、明确离线、来源缺失与缓存。`FleetTest` 覆盖 60/61 秒、断网跨北京时间零点及接收时间失效。`QuotaFormatTest` 覆盖多来源不同步过期、文件快照和重置的先后顺序。
- `QuotaStorageTest` 用合成延迟控制请求与写入顺序，检查停启后旧拒绝不清新快照、撤权后旧任务不写趋势或通知、手动恢复不复用旧授权，以及暂时失败不改原快照。
- 已登记仪器测试：`MobileShelfTest.syntheticStatusSamples`（[MobileShelfTest.kt](../app/src/androidTest/java/site/litzs/pulse/MobileShelfTest.kt)）用 Android `org.json` 锁定旧字段/新可选字段、`hub_missing/local_missing`、桌面路由四态与缺少 `measuredAt` 的 Codex 样本。
- 全部样本为合成字符串；未使用真实账号、服务地址、令牌、订阅、设备或生产数据。

- 设备小组件沿用同一 `Known` 语义：省略 CPU、内存或磁盘时保持未知并在卡面/无障碍描述显示“—”，显式上报的真实零值仍显示“0%”；卡片指纹包含 Known 状态，缺失与真实零值不会混为同一显示。合成 JVM/仪器回归见 `WidgetDataCardsTest` 与 `FeedAndWidgetTest`（各主题、250×110/360×150/320×140 与 1.7 字号布局）。
