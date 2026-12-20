# 服务器巡检与备份中心（受控自托管）

[服务器操作](server.md) · [隐私与备份](privacy.md) · [自动回归测试](testing.md)

本说明只覆盖第一阶段的服务端独立模块。它默认关闭，不改变原 `/gateway/status`、手机读取、NAS #61 或其他既有路由。客户端、Windows 采集器和通知不在本页范围内。所有示例均为合成资料，请勿把真实主机名、目录、日志原文、令牌或账号写入上报。

## 默认关闭与受控启用

启用只在既有 `selfhost` 网关上通过显式环境变量完成；未设置 `LITZ_OPS_ENABLED=1` 时，`/pulse-edge/ops/` 下的路由返回 404，不创建数据库或检查线程。推荐使用单独的 Compose 覆盖文件或受控部署配置，保留原数据卷和原有手机配对：

```yaml
services:
  litz:
    environment:
      LITZ_OPS_ENABLED: "1"
      LITZ_OPS_REPORT_FILE: /run/litz-ops/report.key
    volumes:
      - ./ops-secrets:/run/litz-ops:ro
```

将 `ops-secrets` 目录放在受控位置，仅网关运行账户可读；`report.key` 只包含 64 位小写十六进制写入凭据（32 字节随机值），建议权限 `0600`，不要通过请求头、命令参数、日志或聊天发送。输入示例（仅在受控服务器执行，替换为真实随机值）：

```sh
umask 077
python3 -c 'import secrets; print(secrets.token_hex(32))' > /path/to/ops-secrets/report.key
```

写入凭据仅用于 `POST /pulse-edge/ops/v1/report`。手机和第三方不得持有它；它不能读取任何接口。手机读取仍使用已有的 `seoul` 受众绑定签名，写入凭据也不能读取摘要、历史或事件。更换凭据后更新文件并重建/重启网关；旧凭据立即失效。移除 `LITZ_OPS_ENABLED` 或从覆盖配置中删除后重建网关即可停用，停用不删除已有 `ops.sqlite3`，重新启用沿用同一数据卷。进程内检查线程可用 `LITZ_OPS_CHECK_SECONDS` 调整周期（默认 5 秒）；读请求也会复算断报，不依赖手机或 Windows 在线。

## 协议边界

所有路径都相对于 HTTPS 的 `/pulse-edge`，拒绝 query、重定向和未加密请求；反代需保留路径、方法、原始请求体与签名头，并设置 `X-Forwarded-Proto: https`。

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `POST /ops/v1/report` | Windows 独立写入凭据 | 固定路径 `/ops/v1/report` 参与六行 HMAC-SHA256 签名；请求体上限 128 KiB、`application/json`；拒绝重复键、NaN/Infinity、布尔代数字和额外字段。正常/重复/迟到快照成功返回 204 空体；冲突 409；验签失败 401；超限 413；禁用 404，启用但凭据不可用或存储损坏 503。 |
| `GET /ops/v1/summary` | 已绑定手机（`seoul` 原签名路径） | 返回 `{v,now,state,latest?,events,cursor}`；`latest` 为最近完整有效上报，未收到时省略；同时包含全部主机与备份。 |
| `GET /ops/v1/history/{id}` | 已绑定手机 | `id` 仅允许 `ca,gz,seoul,tw,west,nas`；最近 30 天按小时聚合最多 720 点，含 `checked,state` 及可选 `load,memoryPct,diskPct`（不可达或未提供时省略）。 |
| `GET /ops/v1/events/{after}` | 已绑定手机 | `after` 为非负十进制排他序号；按 `seq` 递增每页最多 100，返回 `{v,now,events,more}`。 |

写入凭据从 `LITZ_OPS_REPORT_FILE` 读取，经 `bytes.fromhex` 还原 32 字节；文件不可读、格式不符或未配置时写入接口返回 503。服务端只返回固定错误码和枚举数据，不返回设备数据、原始请求体、堆栈或自由文本，不向外部发送通知。

字段口径：`total/free` 为字节整数，`mem/avail`（MiB）与 `defender.working`（MiB）允许有限非负小数（兼容 PowerShell/Windows 的实际数值），`load/logs/journal/cap` 可带小数；ca 的 CPU 百分比与 `defender.cpu` 保留 0–100 上限。拒绝 `free > total`、`avail > mem`、布尔/非有限数字、列表或对象型枚举、额外字段以及为 0、负数、非整数或超出有效范围的时间戳（`maintainedAt` 也必须是有效 Unix 秒）。非法上报统一返回 400 固定错误，不会落入 502/503 或泄露解析异常。

## 数据、留存与恢复

- 数据保存在数据卷内独立的 `/data/ops.sqlite3`，与手机绑定、云端书库、音乐/RSS 等数据库和文件互不影响；默认关闭时不创建。
- 同一 `checked` 同一规范化内容重复提交或网络重试（换 nonce 和请求时间、保留原采样时间和序列化数据）幂等返回 204，不更新当前状态、不刷新断报计时、不生成新事件；同一 `checked` 不同内容返回 409。迟到快照只补充最近 30 天历史，不更新当前状态或事件。
- 内存、负载、磁盘、NAS 容量、日志增长、备份程序和周期备份超时使用两次连续有效采样（间隔 15–90 分钟）；`checked` 为真实采样时间。事件保留递增 `seq`、`since` 与最近恢复，持续事件不重复开启，恢复只关闭一次；手机离线期间的开关记录可从事件回放获取。未达 15 分钟或超过 90 分钟的样本不会开启持续规则。
- 超过 5400 秒没有新的有效采样时，由独立检查线程或任意读请求生成 `fleet/stale`；只有自身仍在有效时间窗口内的新鲜样本才能恢复，迟到/重复或仍过期的样本不会刷新或伪造恢复。迟到快照只回填历史，不改变当前状态、不恢复既有事件；主机不可达、缺少指标或零总量也不会被当作正常恢复证据。
- 快照摘要、历史点、事件至少保留 30 天；历史每台主机最多 720 个小时点。序号单调递增、不重用。备份超时覆盖 `daily`、`rights` 以及有有效版本（`versions > 0` 且非 `empty`）的 `book`；空 `book` 或无版本不按超时告警，但显式 `failed` 始终保留。旧快照缺少 `uploadedAt` 时，`collectedAt` 已过期可判定超时；当天采集不能冒充成功上传或恢复证据，恢复需当前样本存在近期 `uploadedAt`（或已不再适用超时模式）。手工、发布和按变化模式不按日超时。
- 备份 `ops.sqlite3` 前请短暂停止网关（或使用 SQLite 的一致性备份方式）后复制整个文件，保持数据卷属主与权限；不要只复制正在写入的临时日志。不要在排障时把数据库、请求、令牌或主机信息发到外部。
- 存档结构未知/不支持或数据库损坏时，巡检接口返回固定 503，原网关其他路由与健康检查继续工作；修复数据或恢复备份后再启用。不要用删除数据库的方式掩盖损坏，除非确认要放弃巡检历史并接受重新从 `unconfigured` 开始。

## 本地合成验证与打包

本模块只新增标准库实现 `selfhost/ops.py`，没有新增 `requirements.txt` 依赖（不引入任何外部通知或推送依赖），也不修改托管工作流、版本或签名。`selfhost/.dockerignore` 已加入 `!ops.py`；镜像构建通过原有 `import gateway` 校验会一并导入该模块。运行合成测试（不会访问真实主机、账号、私服或发起通知）：

```sh
cd selfhost
python -B -m unittest discover -p "test_*.py"
```

其中 `test_ops.py` 使用合成签名、随机测试凭据和临时数据库，覆盖协议字段与整数/小数、无效数据、权限与受众隔离、迟到/去重/冲突、断报/恢复/独立检查线程、全部主机/备份事件规则、30 天留存、720 点上限、未知结构和损坏库隔离。正式真机、真实 Windows 发送器和生产部署需由总控另行受控核验。
