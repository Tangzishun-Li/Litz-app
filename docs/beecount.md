# 蜜蜂记账

[个人资料与备份](privacy.md) · [外部服务与许可](open-source.md#外部程序) · [自动验证](testing.md)

Litz 可以直接连接你自己运行的 [BeeCount Cloud](https://count.beejz.com/docs/intro/)。连接独立于 Litz 的手机配对。默认关闭，无需更换原来的监控服务器、手机绑定或底栏。

## 第一次连接

1. 在 **设置 → 模块与底部导航** 打开 **蜜蜂记账**，点同一行的名称进入。开启后也可从 **收藏馆 → 更多模块** 进入，或者把「记账」选进一个底栏位置。已放到底栏的模块不会重复出现在收藏馆。
2. 在自己的 BeeCount Cloud 网页打开 **头像 → 设置 → 开发者 → 新建 Token**。建议给这台手机单独签发个人访问令牌（PAT）。查看只需 `mcp:read`。在自己的账本记账时再加 `mcp:write`。别人共享给你的账本在 Litz 里只读，即使原版允许编辑。写权限在服务端还可以授权其他操作，请妥善保管。[官方授权说明](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/docs/MCP.md#L29-L38)
3. 在 Litz 填写服务地址，可选下文的普通 HTTPS 或私有直连。**原版网页** 可以单独填写另一个可信 HTTPS 页面，专供手动外开。最后在令牌栏填原文，不加 `Bearer` 前缀。点 **验证并连接**。改动服务地址会清空网页和令牌输入，改动网页地址也会清空令牌输入。原令牌不回填、不转发到新地址。
4. 有多个账本时，先点选目标账本。进入后，顶部的账本名可随时切换。点刷新图标重新获取权限与当前内容。设置图标可更新令牌或更换连接，验证失败会保留原连接。

**选账本时遇到特殊情况**

- 不同所有者的账本可能使用同一个编号。服务不能仅凭这个编号确定目标。Litz 会显示冲突数量，整组暂停访问，其他账本仍可选。没有名字的旧账本按列表顺序显示为「未命名账本 1」等，序号只方便浏览，不用于识别账本。未命名或显示信息完全相同的个人账本请先到原版命名或区分名称，再刷新。
- 服务返回账本不存在、编号有歧义或所有者变更时，Litz 先移除原来的收支、流水、筛选、资料、预览及权限，再重新读一次可选列表。即使只剩一本，也需要重新点选。读取失败仍会保留本机连接和待核对记录。没有后台轮询，服务撤权会在下一次收到相关响应时生效。对个人和共享账本，客户端都会比对每个余额所属的用户，并在展示月报、流水或预算前重新核对账本归属。整期查询和翻页也会复核。

未启用时没有记账请求。没有令牌时可以看接入说明，在填写网页后手动打开原版。没有网络时可查看已保存在本机的待核对提示，不能刷新账目或排队记账。

### 选一种连接方式

**普通 HTTPS**。填最终的服务首页或以 `/api/v1/mcp` 结尾的完整端点。可带反向代理子路径。证书按系统信任链和主机名校验。网页留空时默认打开服务首页，不把 PAT 交给浏览器。普通 HTTPS 地址不会开启自签证书信任。

如果出现 **Cloudflare Access 要求网页登录**，说明接口把客户端导向了身份验证页面。Litz 会停止请求，不会转发令牌、读取浏览器 Cookie 或打开服务返回的跳转目标。可以手动打开自己指定的网页使用原版。浏览器登录不等于 MCP 已经连上。使用原生记账需要管理员提供允许当前客户端访问的 HTTPS 接口。其他跳转、HTML 响应和未通过认证会分别提示。网关也可能直接返回 [401](https://developers.cloudflare.com/support/troubleshooting/http-status-codes/4xx-client-error/error-401/) 或 [403](https://developers.cloudflare.com/changelog/post/2026-10-02-strict-service-token-authentication/)，不能仅凭状态码断定令牌已过期。

**可选的 Tailscale 私有直连**。手机已有相应私有网络访问权限，且管理员已单独提供记账接入端点时才使用。Litz 不安装、启停或配置 Tailscale。通过可信渠道核对下面这条连接串中的四段信息，再完整粘贴到服务地址栏。

```text
LITZBEE1|<IPv4>|47127|<叶证书 DER 的 SHA-256 小写十六进制指纹>
```

- 使用 [100.64.0.0/10 地址范围](https://tailscale.com/docs/concepts/tailscale-ip-addresses)的规范十进制 IPv4，字段之间仅有竖线。指纹必须是 64 位小写十六进制，不含冒号。连接串不含 PAT，也不能使用电脑控制的连接串。地址和证书只在本机使用，不要发布到公开讨论。
- 只向 `https://<IPv4>:47127/api/v1/mcp` 发送 POST，不经代理、不解析外部域名。先验证自签叶证书的有效期、完整 DER 摘要、自签名、IP 类型的 SAN 和默认主机名校验，再向该固定路径附带令牌。相同公钥重新签发证书也需要重新核对指纹。此信任仅对当前连接生效。[X.509 证书字段](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/security/cert/X509Certificate.html) · [Android TLS 指南](https://developer.android.com/privacy-and-security/security-ssl)
- 私有模式网页留空时隐藏外开入口。若需要网页登录，请另填受系统信任的 HTTPS 网页地址。网页地址不参与任何记账请求。证书换新、切换入口或换机时，先核对是否有未确定的写入，再填写新目标和令牌。

## 查账

| 位置 | 能做什么 | 统计口径 |
| --- | --- | --- |
| 收支 | 切换上期、下期，点月份跳到指定年份和月份，查看本期结余、收支走势、每日金额与支出分类 | 账期按起始月命名。云端按账本本位币统计，排除「不计入统计」的流水。转账不增加收支。支出排行最多十项，名称能唯一对应的分类可进入流水 |
| 流水 | 查备注、分类、账户和标签。可叠加收支类型、账户、分类、标签和金额范围。点一笔看时间、币种与统计标记 | 按当前账期查。上下限都包含，使用每笔原币金额绝对值。列表包含不计入统计的记录 |
| 租金流水 | 从收支页直接进入，或在流水页切换租金筛选。每条标明命中的字段和关键词 | 在收支的分类、标签、备注中依次匹配「房租、租金、租房、房屋租赁、铺租、租赁费」。排除转账，账户名不参与。筛选只帮助查找，可能误判，不改原分类 |
| 账本资料 | 查看当前账户余额、预算、分类和标签。点账户、分类或标签查看所选账期流水 | 账户为本账本流水与期初值，分币种列示。预算为服务当前周期，切历史月份也不会重算。余额不代表所有账本的总资产 |

普通流水每轮请求 50 笔。租金筛选在手机上执行，每轮最多检查 4 页、每页 150 笔。看到「部分结果」时，合计只涵盖已经检查的记录，点 **继续查找租金** 向后读取。外币记录缺少折算金额时隐藏合计。翻页途中断网可以继续，版本变化或记录重叠时从头查，避免把不同时间的两页拼在一起。

例如账期从每月 10 日开始，选择 4 月即查询 4 月 10 日起至 5 月 10 日前。流水的起点和下一期起点分别按服务时区计算，包含起点、排除下一期起点。单笔详情按交易发生时的服务时区显示。**云端月报** 仅接受一个时差，取期初的 UTC 偏移。遇到时差变化，月报与流水的边界可能不同，页面会标明差异。**租金流水小计** 只汇总已加载的匹配记录。

例如纽约按每月 1 日起算，2026 年 11 月 30 日 23:30 的交易对应 12 月 1 日 04:30 UTC。11 月流水查到 05:00 UTC 之前，12 月从这个时刻接续，因此只计入 11 月流水。云端 11 月报表使用期初时差，截止于 04:00 UTC，可能遗漏这笔交易。查账请以流水为准。[流水日期边界](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/query_context.py#L48-L69)

## 记一笔与核对

1. **记一笔** 仅在令牌有读写权限、本人拥有且可以明确区分目标账本、账本和字典的归属一致、没有待核对记录时出现。选择收入或支出，填正数金额，选择已有分类。账户可留空，只列出同币种账户。可选一个名称明确的已有标签、备注、交易日期和时间，并设置是否计入统计和预算。
2. 点 **预览这一笔**，核对服务、账本、金额、类别、账户、标签和时间。时间默认是当前时间，切历史账期不会自动修改交易日期。夏令时跳过和重复的本地时刻需要另选。点 **返回修改** 可保留输入。此时没有写账。
3. 只有 **确认记入账本** 才会提交。提交前重新检查账本编号、所有者、角色、令牌范围、时区和选中的字典项。本机先保存一份加密的待核对记录，核验成功才发送一次请求。每份预览有独立的幂等键。快速连点、后台恢复、刷新和再次打开模块都不会自动补交。
4. 收到成功回执后，Litz 再核对一次账本归属。通过后解除本机保护，回到交易所在账期。「已记入」后若报表刷新失败，请只刷新账本。云端可能自动添加 MCP 标签。若要改删交易、转账、跨币种记账、添加附件、管理账户和预算，可在有网页入口时点 **打开原版 App** 或 **原版网页**。Litz 不把 PAT 交给原版，登录状态由原版管理。

**为什么共享账本不能记账？** BeeCount Cloud 1.11.0 的写入接口只能指定账本编号，不能同时提交期望的所有者。即使预览时两本账的名称、币种和分类完全相同，Litz 也会比对账本与字典的 `owner_user_id`，归属缺失或发生变化就停止。个人账本在最后一次复核与服务端处理写入之间仍有很短的时间差，请勿同时删除、转让账本或调整共享关系。[账本解析与归属](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/tools/read_tools.py#L51-L63) · [账本列表](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/tools/read_tools.py#L105-L121) · [字典归属](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/routers/shared_resources.py#L73-L77)

**出现「有一笔待核对」时，请先确认是否已经入账。** 超时、回执缺失、回执与预览不一致、无法复核归属或提交时退出，都可能留下这条提示。打开待核对记录，点 **查看交易当分钟的流水**。Litz 先核对原账本和所有者，用交易的绝对时刻查这一分钟的同类流水，显示结果前再次核对归属。查询不依赖月报，改变服务时区也不会改变目标时刻。在核对页刷新时，如果服务时区或账期起始日已变，Litz 会按新的设置重新定位交易所在的账期。点 **查看整期流水** 可以扩大范围。普通历史查账刷新会保留所选月份。查不到结果仍可能已入账，同一分钟也可能有多笔相同金额的记录，Litz 不会自动认领或重发。

写入最后一步收到 401、403 或账本不可用时，会清除原账本视图并继续保留本机待核对记录。旧记录缺少所有者、账本归属无法验证或原访问权限失效时，请在原版核对。确认结果后勾选已核对，再点 **解除待核对，不再提交**。这只解除本机保护。只有确认未入账后才应重新录入。

待核对期间暂停新增、更换和移除连接。原令牌已过期时，先用独立登录的原版网页完成核对。设备密钥失效导致本机记录不可读时，先在原版核对最近流水，再移除本机连接并重新授权。**清除应用数据、卸载、换机都会失去这台手机的待核对记录。**

## 数据边界与停用

- 服务地址和 PAT 仅由用户输入。客户端只连接指定的 HTTPS 端点，禁止自动跳转、Cookie、缓存与自动重试。普通 HTTPS 沿用系统信任，私有连接串仅对指定 IP 和叶证书生效。Litz 不记录请求日志或执行任意工具。遇到服务错误只显示固定的本地提示。手动打开浏览器时仅传用户填写的网页地址。
- 账本、流水、查询和未提交草稿仅在当前页面的内存中使用。离开页面、应用进入停止状态或系统重建时会丢弃页面内容，取消在途请求。取消不能撤销服务已经收到的写入。没有定时任务、桌面卡、AI 调用或经由其他 Litz 模块的中转。
- 地址、令牌、随机连接标识与待核对记录由独立的 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 密钥用 AES-GCM 加密，写入应用的 [noBackupFilesDir](https://developer.android.com/identity/data/autobackup#FilesExcluded)。待核对记录仅含幂等键、账本标识与名称、账本所有者标识、币种、类型、金额、时间和时区，不含备注或完整写入请求。页面及弹窗使用安全窗口标志。Litz 恢复点和 ZIP 不迁移这份连接、开关或待核对记录。底栏布局可以保留入口位置，无法借恢复文件自动启用模块。
- 关闭模块会隐藏入口、取消请求并保留连接及待核对记录。重新开启后，在进入页面时重新验证访问。**移除本机连接** 仅清理本机加密文件与密钥。撤销令牌请到原版网页操作。
- 自建服务由部署者管理。BeeCount Cloud 可以记录访问时间、IP、调用结果和部分参数摘要。查询词也可能出现在服务端历史中。请仅接入可信服务。[调用记录实现](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/server.py#L39-L99) · [授权实现](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/auth.py#L92-L147)

## 协议与验收

实现位于 [beecount](../app/src/main/java/site/litzs/pulse/beecount/)，按 BeeCount Cloud [1.11.0](https://github.com/TNT-Likely/BeeCount-Cloud/tree/7335486757c5f30cfbe3eb6d3c640e39cb24800e) 的公开协议独立编写。复用 Litz 的界面组件及既有网络依赖，无需为 Litz 服务器增加接口。原版 App 的启动目标按 [Android 4.1.1 的应用标识](https://github.com/TNT-Likely/BeeCount/blob/4.1.1/android/app/build.gradle#L48) 指定。上游程序与资源不随 Litz 分发。

客户端使用 [MCP Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports) 的单次 JSON 响应模式，先初始化并完成通知，随后只调用下表中的工具。单次响应上限为 3 MiB。支持 `structuredContent`、单层 `result` 包装和 JSON 文本块。未配置通用 MCP 执行器。

| 工具 | 客户端约束 | 参考 |
| --- | --- | --- |
| `get_bookkeeping_context` | 多账本先选择，核对账本编号、账本与字典所有者、角色和读写范围 | [上下文](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/capability_tools.py#L238-L290) · [令牌范围](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/register_capabilities.py#L16-L33) |
| `get_analytics_summary` | 传入账本、起始月、时差，检查服务返回的账期范围 | [月报](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/tools/read_tools.py#L402-L431) |
| `list_transactions` | 分别计算首尾时差，左闭右开。待核对按交易所在 UTC 分钟查询。核对账本、版本、游标和总量 | [查询与翻页](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/tools/read_tools.py#L140-L245) |
| `get_account_balances`、`list_budgets` | 检查返回范围和账户所有者，只显示目标账本的余额和当前预算 | [账户](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/capability_tools.py#L370-L463) · [预算](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/tools/read_tools.py#L343-L363) |
| `create_transaction` | 单笔，带 `idempotency_key`。写入前后核对归属。检查状态、数量、操作标识、同步标识、账本、收支类型、时间和金额 | [单笔写入](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/transaction_service.py#L188-L307) · [操作记录](https://github.com/TNT-Likely/BeeCount-Cloud/blob/1.11.0/src/mcp/operations.py#L15-L35) |

所有回归使用合成资料。无需填写真实地址、登录账号或提交令牌。下表是测试范围，实际运行结果以对应提交的 Verify Litz 为准。

| 测试 | 验收场景 |
| --- | --- |
| [BeeDomainTest](../app/src/test/java/site/litzs/pulse/beecount/BeeDomainTest.kt) | 自定义账期、夏令时回拨与跳时、午夜跳时、账本归属、金额精度与范围、跨币种、重名标签、权限变更、租金误判与翻页一致性 |
| [BeeCountTest](../app/src/androidTest/java/site/litzs/pulse/BeeCountTest.kt) | 合成 MCP 请求与回执、只读与可写、异主同编号、空名称、撤权与 401/403、账户替换、半开时间范围、分页中断、连点、跨时区超时核对、旧记录恢复、报表刷新失败 |
| [BeeNavigationTest](../app/src/androidTest/java/site/litzs/pulse/BeeNavigationTest.kt) | 从设置开启、进入、后台切换、清除未提交输入、恢复窗口保护并关闭，保留旧底栏 |
| [BeeJourneyTest](../app/src/androidTest/java/site/litzs/pulse/BeeJourneyTest.kt) | 多账本选择、撤权后重选、跳月、跨时差说明、租金小计、明细、预算、预览修改、当分钟核对与旧记录提示 |
| [BeeVaultTest](../app/src/androidTest/java/site/litzs/pulse/BeeVaultTest.kt) | 隔离模拟器上的加密、禁用取消、备份排除、含所有者的待核对记录与重新开启 |
| [BeePrivateTest](../app/src/androidTest/java/site/litzs/pulse/BeePrivateTest.kt) | 合成自签证书的公开部分和模拟请求链。检查连接串、证书换发、过期与 IP、授权时机、错误目标、取消及网关跳转。无真实套接字 |

设备测试登记在 [test-plan.py](../.github/scripts/test-plan.py) 的 `navigation` 与 `transport17`。上述合成测试无法证明实际代理配置、原版安装与登录、真实账本权限或物理设备密钥状态。
