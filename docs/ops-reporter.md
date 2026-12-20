# 从 Windows 发出只读巡检报告

巡检程序继续负责检查和备份，独立进程只读它留下的结构化记录。服务器定期判断是否断报，手机按设置同步事件。安装这个适配器不需要给 Windows 新开端口。关联页面见[设备里的巡检与备份](ops-center.md)。

## 先检查输入

使用 Python 3.11 或更高版本，将 `selfhost/ops_reporter.py` 和 `selfhost/ops_snapshot.py` 放在同一目录。用仅本机任务账户可以读写的目录保管独立队列。以下名称相对于传入的源目录。

| 结构化来源 | 用途 |
| --- | --- |
| `运维巡检/记录/YYYY-MM-DD.jsonl` | 每行一次完整巡检。北京时间 `checked`、布尔值 `scheduled`、`hosts` 和 `issues`。只处理换行结束的记录，忽略正在追加的半行 |
| `运维巡检/维护状态.json` | 维护日期和释放的字节数，日期仅有日精度 |
| `state/catalog/*.json` | 分组、版本、状态、采集时间和校验时间。过期版本不计入留存 |
| `state/last-drill.json`、`state/last-pg-drill.json` | 只在有对应演练成功证据时导出时间。文件存在、抽检文件数量都不能证明已恢复 |
| 可选的独立证据文件 | 逐组上传、存在性核对、演练，逐主机服务状态或留存数 |

策略清单单独生成。它只描述要展示的业务组和保留规则。下面为合成示例。

```json
[
  {"host":"ca","group":"site","mode":"daily","days":14,"months":0,"keep":0},
  {"host":"gz","group":"library","mode":"book","days":14}
]
```

清单和可选证据都采用 UTF-8 JSON。只接受 `ops_snapshot.py` 中列出的主机代号、业务类别、模式和服务类别。切勿提供归档路径、服务器地址、真实名称或任何口令。旧记录可以没有可选字段。Linux 负载以五分钟平均值除以核心数，Windows 使用 CPU 百分比。硬盘使用字节，内存及日志使用 MiB。

可选证据使用与 JSONL 相同的 `checked`。只有匹配当前采样和最新成功版本的时间才会进入对应业务，全部时间点为 UTC Unix 秒。`presentAt` 代表密文存在且该次检查成功，`verifiedAt` 来自目录元数据中实际解密校验完成的 `checked`。上传、演练必须分别有自己的证据。当天没有记录的值在手机上显示「未记录」。

```json
{
  "checked":"2025-01-01 08:00:00",
  "backupAt":1735689480,
  "hosts":{"ca":{"services":[{"id":"web","state":"up"}],"retained":2}},
  "groups":[{"host":"ca","group":"site","stamp":"2025-01-01_07-30-00",
             "uploadedAt":1735688400,"presentAt":1735689540,"failed":false}]
}
```

## 从演练到定时运行

先在合成目录尝试，以下命令在 `selfhost` 目录运行。省略 `--send` 时仅用内存，不连接网络、不创建本地队列。只输出计数，不输出原始报告。

```powershell
python -B -X utf8 ops_reporter.py --source $Source --policy $Rules --extension $Evidence
```

启用前先核对接收服务。单个实例服务一个家庭。给上报适配器和这个实例单独配一份 32 个随机字节的小写十六进制文件，只由各自服务账户读取。Windows 限制该文件及父目录的 ACL。禁止与配对码、SSH 或备份密钥复用。接收端必须通过可信 HTTPS 提供 `/pulse-edge/ops/v1/report`，启用 `LITZ_OPS_ENABLED=1` 并设置 `LITZ_OPS_REPORT_FILE`。手机仅通过原绑定读取，不需要上报文件。

Windows 任务的 `LITZ_OPS_EDGE` 指向 HTTPS 入口，包含 `/pulse-edge`，`LITZ_OPS_REPORT_FILE` 指向本机受保护的独立文件。在任务计划程序中单独运行，建议每 5 分钟检查一次，实例重叠时跳过。保护目录并安排容量检查。保留原备份与巡检的触发器、退出状态和工作目录。

```powershell
python -B -X utf8 ops_reporter.py --source $Source --policy $Rules --extension $Evidence --spool $Queue --send
```

- 没有额外证据时，两个命令都可以省去 `--extension $Evidence`。队列必须使用源目录外的独立绝对路径。
- 报告先写入本地 SQLite，收到 HTTP 204 后清除正文，保留去重记号。新目标或换密钥后使用不同队列。旧队列由管理员在确认停用后处理。
- 只保留最近 30 天的采样。首次先送最新状态，每次最多发 32 份，超时后重新签名原始正文并退避。补录的老样本只用于过去的主机趋势，不把当前目录版本倒填到旧时刻。
- 退出码 0 表示处理完成。1 表示尚有待发、部分元数据缺失或没有有效采样。2 表示无法启动或配置异常。失败时先检查证据时间、权限和网络，无需重新执行备份。
- 停用独立任务即可停止上报。长期停用时应同时关闭手机提醒或巡检模块，避免把计划停机当成故障。移除适配器不会删除存档或变更备份策略。
