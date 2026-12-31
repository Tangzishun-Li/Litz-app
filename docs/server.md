# 在自己的服务器上运行 Litz

[回到首页](../README.md) · [备份与隐私](privacy.md) · [应用架构](architecture.md)

本页用 `litz.example.org` 举例。请换成你的实际域名。只想读本地书、记笔记或在手机上查看订阅流量，可以直接选 **仅本机使用**。这份服务端面向一位所有者和一台已绑定的手机。多位用户请各自部署独立的实例与数据卷。

## 一、启动服务

需要一台装有 Docker Engine 和 Compose 插件的 Linux 主机。也可以在支持 Compose 的 NAS 上部署。以下命令在该服务器执行。运行网关无需在宿主机安装 Python。

下载 [Release](https://github.com/Tangzishun-Li/Litz-app/releases) 里的 **Source code (zip)** 并解压，进入其中的 `selfhost` 目录。熟悉 Git 的用户可以这样取得相同的目录。

```sh
git clone --branch v5.0.3 --depth 1 https://github.com/Tangzishun-Li/Litz-app.git
cd Litz-app/selfhost
docker compose version
```

### 没有现成的 HTTPS 入口

把域名解析到这台服务器，确认 80 和 443 端口可用。用文本编辑器在 `selfhost` 里建立名为 `.env` 的文件，填入下面一行。已经有这个文件就编辑对应的行。

```dotenv
LITZ_DOMAIN=litz.example.org
```

运行网关和 Caddy。首次拉取镜像、安装依赖与签发证书可能需要几分钟。

```sh
docker compose --profile https up -d --build litz https
docker compose ps
curl -i https://litz.example.org/healthz
```

### 已经有 HTTPS 入口

```sh
docker compose up -d --build litz
curl -i http://127.0.0.1:17841/healthz
```

同机反向代理请把这个独立域名的请求转发到 `http://127.0.0.1:17841`，原样保留 `/pulse/`、`/pulse-edge/`、`/backup/` 路径、方法、请求体、长度、Authorization 和签名头。代理运行在另一个容器时请共用受控 Docker 网络，容器里的回环地址指向它自己。网关端口默认只绑定宿主机回环。限制上传大小时记得为自己的加密备份留出空间。不要记录请求体、授权头或完整订阅地址。

### 检查结果

`/healthz` 应返回 HTTP 204，没有正文。用浏览器直接访问 `/pulse/nodes` 会返回空的 401。手机通过 HTTPS 签名读取数据。服务没有开放网页管理面板。出现证书错误请检查 DNS、端口占用、反代配置与系统时间。

## 二、把手机绑定到网关

```sh
docker compose exec litz python manage.py pair
```

1. 在服务器终端复制新生成的 **24 位一次性令牌**。有效期 15 分钟，分隔短横线可以保留。
2. 打开 Litz，在首次使用页或 **设置 → 账号设置** 中填入 `https://litz.example.org` 和令牌，点 **验证并绑定**。一台服务器使用默认的同一地址即可。
3. 回到工作台，确认有最新时间。安卓设备私钥留在手机上。服务器只会接受与已绑定公钥对应的签名请求。
4. 已有旧手机时，`pair` 会拒绝意外覆盖。请在确实准备换机时才用下面的换机命令。执行后旧手机授权立即失效，即使新手机尚未绑定。

| 操作 | 命令 |
| --- | --- |
| 查看按事件汇总的核验次数与最后时间 | `docker compose exec litz python manage.py audit` |
| 换机并签发新令牌 | `docker compose exec litz python manage.py pair --replace` |
| 停用手机访问 | `docker compose exec litz python manage.py revoke` |
| 更换备份专用令牌 | `docker compose exec litz python manage.py backup-token` |
| 关闭备份入口 | `docker compose exec litz python manage.py backup-revoke` |

设备上报凭证、手机签名和备份令牌各有独立作用。停用手机后，已发给主机或 NAS 的凭证仍然有效，需要时请在设备管理中单独解除。不要向别人发送令牌或终端截图。

### Mac 只读监控

Mac 访问默认关闭。[独立 Mac 菜单栏版](mac-preview.md)使用旧式只读连接，同一网关只保留一份旧式授权。扫码及手机选择权限后生成的配对码请在 [Litz Desktop](../desktop/docs/devices.md) 使用。请使用带有 `selfhost/desktop.py` 的新版网关，升级时保留原来的数据卷，无需运行手机换机命令。

1. 已有连接时可直接沿用。手机仍支持旧式配对时，可生成一个无需选择权限的 20 位一次性配对码，15 分钟内有效。
2. 在 Mac 上粘贴手机复制的两行内容，第一行是网关的 HTTPS 地址，第二行是配对码。已经填好地址时也可以只输入配对码。核对域名再确认。兑换成功后，Mac 将使用一枚独立的只读令牌。
3. 换机时，旧式配对码只替换上一张待用的旧式码。新 Mac 成功兑换后，原有的旧式 Mac 令牌失效。中途断网或未收到令牌时，请先核对授权状态。要单独停用旧式 Mac 令牌和待用的旧式码，在手机 **连接设备 → 已授权设备** 中核对并撤销「旧绑定」。只停用手机不会自动撤销 Mac。卸载或转让 Mac 前还需清理本地数据。

已有 43 位 Mac 专用令牌时，在菜单栏版 **服务器连接 → 高级 · 独立令牌** 中填写。需要签发新令牌时，可在服务器的 `selfhost` 目录运行 `docker compose exec litz python manage.py desktop-token`，该命令会立即替换旧式 Mac 令牌并清除待用的旧式码。

**仅在需要撤销全部桌面只读授权时**，才运行 `docker compose exec litz python manage.py desktop-revoke`。这会同时撤销旧式令牌和分项授权，并清除两类待用配对码。两个命令均不改变手机绑定、NAS、设备上报及备份权限。

仅提供 HTTPS 入口。后端端口只允许本机或受控的 Docker 网络访问。自建反代应覆盖 `X-Forwarded-Proto` 为实际协议，并保留 `Authorization`。随附的 [Caddy 会设置这些转发头](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy#defaults)。手机通过签名的 `POST /pulse-edge/desktop/link` 管理配对，Mac 仅通过 `POST /pulse-edge/desktop/pair` 兑换。两者都使用 JSON 请求体。不要在网址、日志或截图中保存请求头、配对码、令牌或请求与响应正文。网关只持久保存凭据的摘要和待用码有效期。请用网关账户管理数据目录，建议权限为 `0700`，`desktop.sha256` 和 `desktop.lock` 仅允许该账户读写。

默认情况下，桌面凭据只允许读取 `GET /pulse-edge/desktop` 的状态摘要。管理员可单独启用[桌面网易云只读歌单](#桌面网易云只读歌单)。未授权返回空的 401。摘要包括网关和已配对主机的显示名、最近一次 CPU 与内存读数、采样时间、有效的 Codex 剩余额度，以及可用时的 FreshRSS 未读总数。请不要用地址、账号或密钥给主机起名。超过 35 秒未上报会标为离线，缺失的读数会留空。时间为 Unix 秒，百分比取值 0 到 100。

未读数来自已配置的 [FreshRSS 全部未读计数](https://github.com/FreshRSS/FreshRSS/blob/edge/p/api/greader.php#L494-L550)，不抓取正文，也不标记已读。每次读取最多等候 2.5 秒，同一进程合并并发查询，成功结果最多复用 60 秒，失败后 15 秒内不重复请求。计数缺失表示暂时不可用，只有明确返回 0 才表示没有未读。仅在手机上直连 FreshRSS 时，网关没有这项数据。

### 飞牛网关状态

在手机的 **设备总览 → 飞牛 NAS → 线路与容器** 查看选用线路、连接健康和 Docker 容器快照。默认关闭，沿用手机绑定。按[只读接入说明](gateway-devices.md)配置同机状态服务，无须向手机提供网页管理口令。

### 已绑定设备的配置恢复

已经在同一手机上绑定过、且手机仍保有原监控地址和私钥时，可以从原网关恢复缺失的服务地址。新装应用或已清除手机数据时请走正常配对。不要为一次普通更新使用 `pair --replace`。

在 **原有** 数据卷中配置 `/data/device-profile.json`。下例适用于监控和其他服务共用一个域名的部署。替换为自己的 HTTPS 完整路径和显示名称，已有配置请先备份再调整。两个地址必须与原始网关路径一致。请不要把密码、密钥、令牌或查询参数放入这个文件。

```json
{
  "version": 1,
  "hub": "https://litz.example.org/pulse",
  "edge": "https://litz.example.org/pulse-edge",
  "labels": {
    "linux": "山谷",
    "windows": "书房",
    "seoul": "云港",
    "pc": "主电脑"
  }
}
```

文件可在服务器上保存在项目目录外，用以下命令从宿主机写入容器。标签键沿用内部设备 ID，显示名称可以自由填写。

```sh
chmod 600 "$HOME/device-profile.json"
docker compose exec -T litz sh -c 'umask 077 && cat > /data/device-profile.new && mv /data/device-profile.new /data/device-profile.json' < "$HOME/device-profile.json"
```

手机先对原监控服务的 `/device/profile` 签名请求服务地址，再向服务地址独立签名，检查它返回的监控地址与原地址一致。两个服务分开部署时都需要接受原来的绑定。监控端只返回另一个服务的地址。手机上的自定义名称优先。未授权访问返回空的 401。

首次联网打开会尝试恢复。缺少服务配置时可从 **设置 → 账号设置 → 重新读取原服务配置** 重试。已绑定时点 **测试连接**，分别检查监控和用量服务。网络故障时保留原来的连接记录。

### 缓存正式安装包

在网关容器内手动同步最新正式发行版，适用于手机直连 GitHub 下载不稳定的情况。每次发布新版本后再运行一次。缓存命令要求网关可访问 GitHub 和正式资源下载域名。

```sh
docker compose exec litz python update_cache.py /data
```

命令只读取指定项目的正式版本，检查名称、大小和 SHA-256，完成后替换清单。发行记录附有[发布清单 v1](contracts/release-manifest.md)时先对照公开元数据核验，缓存仍只提供 Android 包。手机不会仅凭缓存返回的摘要接受新版本。反代需要原样保留签名头、`Range`、`Content-Range` 和 `Content-Length`，请勿把带手机签名的接口放进公共缓存。下载接口按摘要定位文件，并要求绑定设备签名，不提供任意网址转发。

在 **设置 → 应用更新** 先检查版本，再下载并校验。首批数据超过约 10 秒未到，应用会尝试下一条可用线路。也可暂停、继续或切换线路。系统要求允许从这个来源安装时，授权后返回更新页继续确认。数据卷会保留已下载的旧包，请留意空间。

### 可选的模块预览缓存

支持[模块预览](preview-updates.md)的网关可单独缓存音乐、阅读、兴趣馆和 RSS 预览包。只需要正式更新时跳过这一步。

```sh
docker compose exec litz python update_cache.py /data --previews
```

命令从最近 30 项公开发行记录中为每个模块选取版本号最高的一份有效预览。只有已发布且明确标为预发布的四种模块标签和整合预览标签可进入预览清单。旧网关不支持该参数，手机仍可直接查询 GitHub。预览与正式清单互相独立，下载都需要绑定设备签名。同步成功后不再列出已撤下的预览。命令不会删除数据卷中的旧 APK，重复同步前请检查磁盘余量。

缓存目录 `updates/` 中的 `latest.json` 和各 `preview-<通道>.json` 控制当前可见条目。`highest-` 前缀的对应文件记录各通道已接受的最高版本、长度和摘要。旧缓存首次同步会从原清单保留登记，即使 APK 已丢失。撤下预览只撤销可见条目。备份和恢复请保留整组登记。

APK 丢失、截断或摘要不符时，网关停止提供该包。重新运行相应同步命令可用同版同内容修复，也可升级到更高版本。低版本和同版换包都会被拒绝。若出现 `Invalid cache registration`，先暂停同步，核对该通道最高已接受版本与原始公开附件，再从可信备份恢复匹配的登记。无法确认时保持停用，勿删除登记以绕过检查。手机仍可直接检查公开发行版。

正式同步与预览同步相互独立。同类同步并发时，新请求会使旧请求失效，防止旧响应覆盖附件编号或恢复已撤预览。遇到 `Superseded cache refresh` 时确认较新请求的结果，必要时单独重试。若写入最高版本后、公布当前条目前中断，旧条目保持隐藏，重新同步原包即可恢复。

## 三、添加 Windows 或 Linux 主机

**设置 → 设备管理 → 添加监控设备**。起一个容易辨认的名字。手机会显示采集器用的服务器地址和 **20 位主机配对码**。这和刚才手机使用的令牌用途不同。每台主机单独申请，过期后重新生成。

网关自身有一份采样。容器可见的 CPU、网络、磁盘和宿主机可能不同。需要准确的宿主机视角，请直接在被监控的系统上运行下面的采集器。采集器主动上传系统指标，不需要在被监控电脑上开放入站端口，也不会安装系统服务或开机任务。

### Windows，不熟悉 Python 也可以用

1. 在要监控的电脑上安装 [Python 3.10 或更新版本](https://www.python.org/downloads/windows/)。安装器提供 Python Launcher 或加入 PATH 的选项时，保留至少一项。
2. 把源码 ZIP 解压到自己的文件夹。双击 `selfhost/start-node.cmd`。首次运行会创建独立环境并安装 psutil。
3. 按提示粘贴服务器地址，按回车。再粘贴手机上生成的 20 位配对码，按回车。第二次输入不会回显。
4. 看到开始采集后，回到手机刷新。按 Ctrl+C 停止。下次双击会沿用本机凭证。如果电脑只偶尔在线，停止后会保留之前的读数与时间。
5. 想只报一次，在该目录打开 PowerShell，运行 `.\start-node.cmd --once`。换服务器时先在手机上解除该设备，再运行 `.\start-node.cmd --forget` 清除当前电脑的上报凭证。

### Linux

安装 Python 3.10+ 和 venv。Debian、Ubuntu 通常需要 `python3-venv`。从源码的 `selfhost` 目录运行以下命令。

```sh
sh start-node.sh --once
sh start-node.sh
```

第一条完成配对并上报一次。第二条持续上报，按 Ctrl+C 停止。默认凭据在当前用户的 `~/.litz-node/node.json`，不要复制到其他主机。重置时用 `sh start-node.sh --forget`。如需常驻，可由你现有的服务管理器以已配对的普通用户启动第二条命令，保持相同的 HOME。

### 按需查看进程

打开 **设置 → 设备总览 → 选一台服务器 → 查看占用**。点开后才取一次，45 秒内同一设备复用结果。按内存或 CPU 切换排序。显示的是采集器能看到的同名程序组，常驻内存中可能含共享页。CPU 是短时间窗内的整机占比。交互只读，不能获取命令行、用户、路径或结束进程。

网关自身开箱可用。自行配对的主机默认不传程序名，需要在主机选择允许。在 Windows 终端运行 `.\start-node.cmd --processes`，在 Linux 用 `sh start-node.sh --processes`。保留同目录的 `process_stats.py`。关闭并改用普通启动方式即可停用。手机通过已绑定通道提交一次请求，主机在下一次常规上报领取。设备离线后请求自动过期。


### 只想用 Docker

在被监控机器上的 `selfhost` 目录运行。首次交互完成后，配对信息保存在该机器的 `node_state` 数据卷。此模式展示容器可见范围。

```sh
docker compose --profile node build node
docker compose --profile node run --rm node --once
docker compose --profile node up -d node
```

停止用 `docker compose --profile node stop node`。不需要挂载 Docker Socket。RustDesk 与监控独立。需要远程操作时在手机安装对应客户端，在 **账号设置** 开启电脑通道，填入设备 ID。使用自己的中继时再配置地址、公钥和中继选项。关闭通道不影响主机采样。

## 四、可选服务

### FreshRSS、分类和视频订阅

在自己的 FreshRSS 打开兼容 Google Reader 的 API，并在用户配置中设置 **API 密码**。先在 FreshRSS 中建立分类。Litz 复用这些分类。已有的阅读器仍然可用。如果只想在手机上读文章，也可以在 [RSS 阅读账号](rss-reader.md) 中直连 FreshRSS，跳过本节网关配置。

在服务器项目以外建立仅自己可读的 `rss.json`，使用 UTF-8。将占位内容换成实际值。`base` 填 FreshRSS 的根地址，可以含安装子目录，末尾无需加 `/api/greader.php`。

```json
{
  "base": "https://reader.example.org",
  "user": "your-user",
  "password": "your-api-password"
}
```

在 `selfhost` 执行，路径可替换成实际文件位置。配置写入网关私有数据卷，下一次查询生效。服务需要使用 API 密码连接 FreshRSS，请保护数据卷和服务器备份。

```sh
chmod 600 "$HOME/rss.json"
docker compose exec -T litz python manage.py import-rss < "$HOME/rss.json"
```

- **最新文章**使用已绑定手机的签名请求访问当前账号。在 **工作台 → [RSS 阅读](rss-reader.md)** 同步已抓取的文章。首次同步会读取网关能力。配图与来源头像使用[可选媒体字段](exploration/reading/reader-integration.md#最新文章)，网关不代为下载外站图片。已读与星标写回 FreshRSS 后，在同一账号的其他客户端也能看到。要抓取、分类或诊断，请打开 **工具组 → RSS 订阅**。
- **只读预览**在单个订阅的详情中。它仅查看摘要，不会写入已读或星标。
- **订阅维护**支持读取分类、未读数、接口状态，以及改名、移动和按分类添加视频。YouTube 支持频道 ID，解析公开账号名还需要服务器可访问对应频道页。
- 哔哩哔哩可以增加 `"bili": "https://rsshub.example.org/bilibili/user/video"`。需要你自己可用的 RSSHub 地址，FreshRSS 将从该地址抓取。
- 自有的抓取服务可以配置 `refresh` 为固定 HTTPS POST 地址，按需增加 `refreshToken` 作为 Bearer 令牌。请求体为空，不接受手机指定任意目标。未设置时维持 FreshRSS 自己的抓取计划。
- **刷新计划**有 15 分钟、30 分钟、1 小时、2 小时、6 小时、12 小时、每天、手动，也能选 15 至 10080 分钟。状态同步和触发服务器抓取分开控制。Android 后台调度可能延迟。

### AI 用量

在 **AI 订阅** 添加服务，按需决定显示项。DeepSeek 读取余额，OpenCode Go、GLM、MiniMax、MiMo Token Plan 按服务商响应展示。只有控制台入口的服务（如 Qwen）需在控制台查看。不同地区、账号和套餐的接口可用性可能不同。

工作台、AI 订阅和桌面小组件会从当前读数中移除已到重置时间的周期，仍有效的周额度会继续显示。看到「同步失败」时，可在 **AI 订阅 → 刷新用量** 重试，或点 Codex 条目单独查询。详情会注明上次成功采样的时间，缺少有效额度或余额时显示「暂无有效读数」。成功重新导入快照会清除其中服务对应的失败状态，不影响其他服务；重新绑定手机或重新验证授权会清除旧的同步失败状态。授权或配对在查询途中变化时，旧结果不会写入新绑定，需要重新查询。如果确认服务器上的 Codex 登录已失效，先在官方客户端重新授权，再回到手机刷新。

**OpenCode Go** 在 OpenCode 的 Go 套餐管理页取得该套餐可用的 API Key，回到 Litz 选 OpenCode Go，在密钥框粘贴并连接。手机把密钥加密保存在本机，查询时发往你绑定的服务器，由服务器请求固定的 OpenCode 用量接口。不要把账号密码、浏览器 Cookie 或密钥放入仓库。

**Codex** 的采集在一台已安装并登录官方 Codex 客户端的常在线服务器上执行。以下示例假定该用户在运行网关的主机上，且有运行 Compose 的权限。只导入额度窗口与时间，不要复制客户端的登录文件。

```sh
umask 077
python3 export_codex_quota.py "$HOME/litz-quota.json" &&
  docker compose exec -T litz python manage.py import-codex < "$HOME/litz-quota.json"
```

首次确认有数据后，可以把这两行放入服务器自己的定时任务，每 30 分钟执行一次，工作目录设为 `selfhost`。服务会拒绝超过两小时的旧快照。Docker 镜像不附带官方客户端和登录凭证。

### 多账号用量快照

从手机的 **AI 订阅 → 添加订阅** 选择一份可信的 UTF-8 JSON。文件最大 256 KiB，包含 1 至 100 条订阅，每项最多 12 个周期。一个账号使用一个固定且唯一的 ID。不同账号使用不同 ID，避免使用与已有直连账号相同的 ID。导入较新的同 ID 读数会替换原记录。快照只放用量，勿写入令牌、密钥或登录凭据。

以下合成示例展示两个账号的格式。`measuredAt` 为采样时刻，`resetsAt` 为该周期的重置时刻，单位均为 Unix 秒。`remaining` 是 0 至 100 的剩余百分比。示例时间仅说明格式，真实文件由数据源持续更新。

```json
{
  "version": 1,
  "subscriptions": [
    {"id": "example-a", "name": "账号 A", "measuredAt": 1767225600,
     "windows": [{"label": "5h", "remaining": 82, "resetsAt": 1767243600}]},
    {"id": "example-b", "name": "账号 B", "measuredAt": 1767225600,
     "windows": [{"label": "7d", "remaining": 65, "resetsAt": 1767830400}]}
  ]
}
```

持续监控要求文件提供方允许保留读取权限。若只允许读取一次，手机会保留快照并标明单次导入。更换文件时重新确认关联，同一路径也按新的授权处理。手动重读请点「重新读取」。[设置多账号目标与通知](refresh.md#ai-额度提醒)。

### 音乐库与飞牛 fnOS

查看个人歌单请看[网易云账号授权与分享歌单](music-account.md)。用手机授权须先在个人网关启用该功能。按歌单[自动接收新增曲目](playlist-follow.md)需要额外配对接收端。不需要个人歌单时可跳过授权。

播放已有音乐请先看[飞牛直连与服务器中转](../selfhost/fnos/README.md)。以下步骤用于从服务器派单入库。

服务器需要检索、试听时，在 `selfhost` 运行 `docker compose --profile music up -d music-dl`。音乐后端只面向 Compose 内部网络。已有 HTTPS 服务可保持运行。

1. 在手机打开 **音乐 → 网易云歌单 → 已选歌单 → 飞牛自动入库**，点 **生成飞牛配对码**。也可从音乐管理中的飞牛接收端入口生成 20 位配对码。
2. 将 `selfhost/fnos` 整个目录复制到 NAS 的项目目录。进入这个目录，创建 `config`、`library`、`existing` 三个子目录。`library` 是入库位置，`existing` 是可选的只读曲库入口。可以修改 Compose 左侧路径，指向自己的共享文件夹。
3. 在含有 `compose.yaml` 的目录建立 `.env`，写入 `LITZ_SERVER=https://litz.example.org`。把配对码单独写入 `config/pair.txt`。在飞牛 Docker 的 Compose 中建立项目，使用该目录启动。
4. 接收端主动连接服务器。手机显示在线后移除 `pair.txt`。保留 `identity` 数据卷。可在手机发起索引，索引会向服务器发送曲库元数据。新增文件落在 `library`，已有文件夹以只读方式挂载。请确保接收端能在 `library` 中创建文件和硬链接，播放器能读取这个目录。
5. 先用一首自己有权保存的作品测试。检索、试听和下载取决于来源平台。NAS 无需向公网开放接收端口。

#### 歌单补歌与跟踪的受控交付

使用新歌单跟踪功能前，在手机上授权网易云，并按[飞牛接收端说明](../selfhost/fnos/README.md)为网关开启 `LITZ_NAS_ACCOUNT_AUDIO=1`。接收端领取任务时须声明 `audio="v1"`、支持 MP3 和文件大小上限。未开启交付或接收端仅支持扫描时，新核对出的缺歌保留在歌单的待补项中，不占共享队列。已入队的受控任务等待交付恢复，其他符合条件的任务仍可领取。恢复后，接收端再次领取会唤醒歌单检查，网关重新核对账号、歌单、曲库和队列空间。账号变更期间暂停受控交付，换绑后需重新确认。网关不会把这些任务转交给匿名下载。

手机的 `/music/follow` 响应可带 `mirrorAudio`。值为 `true` 表示网关已启用受控交付、当前账号已绑定、队列未暂停，且最近在线的已配对接收端在上次领取请求中声明了上述能力。这个状态不保证每首歌都有权限。只有带 `playlist_mirror_jobs` 关联的新补歌和跟踪任务，才会在每次交付时按 320、192、128 kbps 的顺序选择账号与接收端都支持、平台明确允许免费完整下载和播放的 MP3 档位。单首上限为 24 MiB，192 和 320 kbps 最长 6 分钟，128 kbps 最长 15 分钟，接收端的大小限制还可能缩短时长。账号档位无法确认、付费、试听、权限不明或没有可用档位时会停止交付。旧订阅与手动选档沿用原规则。

接收端在 `/agent/claim` 声明 `companions=true` 并在曲目响应中收到同一标志后，可在音频已保存或已存在的 `/agent/finish` 回执中同时提供 `lyrics` 与 `cover`。两项分别接受 `saved`（新写入）、`exists`（已有）、`missing`（无可用内容）或 `failed`（处理失败）。网关把两项与音频结果一并保存。歌词或封面缺失、失败都保留音频成功结果。未协商或未上报时仍接受原音频回执。网络中断后请原样重发，修改已确认的结果会收到冲突。手机读取 `/music/library` 的 `done` 分组时，可在曲目上看到 `lyricsState`、`coverState`，缺省表示未知。原有 `cover` 仍是曲目封面地址。

升级前先暂停领取、等在途任务完成并备份原数据卷。网关在原 SQLite 任务表补充受控交付标志、回执协商标志和两项状态，不替旧任务补授账号权限。失败后手动重试会沿用入队时的账号和受控交付限制，手动音质规则生效。若已换绑，请取消旧任务，在新账号下重新选择。回退到不识别这些限制的旧网关前，先停止跟踪，完成或取消仍在队列中的相关任务，并确认接收端没有待发回执。旧网关可能按普通任务派发遗留记录。

### 云端书库

启用手机签名并保留数据卷以后，即可在手机设置进入 **云端书库**。可选第二台机器主动拉取加密副本，见[书库与副本部署](library.md)。


### 加密备份

先在服务器运行 `docker compose exec litz python manage.py backup-token`。手机进入 **设置 → 本机资料与备份 → 服务器**，填 `https://litz.example.org/backup`，用户名留空，粘贴备份令牌。另设一个备份密码。网关只接收 `Litz-backup.zip`，单文件上限 4 GiB。需要多版历史时请另存本地 ZIP 或使用支持历史版本的 WebDAV。

### 服务器巡检与备份中心（默认关闭）

独立巡检服务默认关闭，不改变原网关路由、NAS 接口和已有数据。它需要单独的 Windows 写入凭据文件，手机只通过已有绑定签名读取；启用前请阅读[受控自托管说明](ops-selfhost.md)。

## 五、维护与排查

- 网关数据放在 `state` 命名卷。升级前请先备份该卷。保留相同的 Compose 项目名，运行原来的启动命令并带 `--build`。`down -v` 会移除数据卷，日常更新不要使用。
- 手机配对失败时检查系统时间、域名、令牌用途和有效期。服务对未授权请求使用相同的空响应，不会返回要求绑定的设备型号。
- 若订阅查询要排除自己服务器的公网地址，可将 `LITZ_BLOCK_NETWORKS` 设为用逗号分隔的 CIDR 列表并重建网关容器。该项只作用于节点用量代查。请在服务器同时限制不需要的出站访问。
- 请勿向问题区提交 `.env`、`pair.txt`、`rss.json`、任何数据库、私钥、订阅链接或带授权头的调试记录。


## 桌面网易云只读歌单

此扩展默认关闭。手机端完成网易云绑定，桌面使用已有的设备监控只读连接。自托管管理员在 selfhost 目录执行以下命令，为**当前桌面凭据和当前网易云绑定**开启歌单访问。使用同一份桌面凭据的设备获得相同的只读范围。请先确认这些设备均由本人控制。

```sh
docker compose exec litz python manage.py desktop-netease-on
```

旧安装仅有歌单缓存代次、缺少手机绑定记录时会拒绝开通。请先在手机重新绑定网易云，桌面无须输入网易云令牌。

可随时运行 `docker compose exec litz python manage.py desktop-netease-off` 撤销歌单权限，保留监控和手机绑定。桌面令牌轮换或网易云通过网关换绑/解绑后，旧授权自动失效：旧绑定文件因代次不匹配被拒绝，v2 设备的 `netease` 授权和含 `netease` 的待用邀请收缩清除，其他类别保留；缺少绑定代次的旧库不会被当作当前代次授权，首次建立代次时同样收缩旧网易云授权。直接在上游管理页切换网易云账号不会轮换网关的绑定代次，请先撤销歌单权限并在手机重新绑定。换绑后需重新显式签发网易云授权；管理员重开不复活已剥离的 v2 设备或旧邀请。

仅允许同一 HTTPS 入口的 `POST /pulse-edge/desktop/netease`，沿用桌面只读认证。请求 `{"op":"lists"}` 至多返回 50 张歌单的名称、预估首数、标识及授权代次。传入 `{"op":"open","key":"…","scope":"…"}` 时重新核实该歌单仍在账号列表内，返回至多 3000 首歌的标题、歌手、专辑、时长。响应不缓存，不含封面链接、音频链接、会话凭据或下载任务。只读授权不接受任意歌单地址，不能修改红心、下载、换绑或调用其他音乐操作。

### 桌面网易云在线播放

歌单读取默认不包含在线播放。管理员可在自托管网关为一台已有当前账号歌单权限的 v2 桌面额外开启播放。先从手机的桌面设备列表或 v2 设备清单核对设备标识，使用 16 位小写十六进制的 device 值。下列命令中的 DEVICE_ID 需换为目标标识。

```sh
docker compose exec litz python manage.py desktop-play-on --device DEVICE_ID
```

该操作将唯一的播放授权固定到当前设备凭据摘要及当前网易云绑定代次。改授另一台设备、撤销设备、换绑或关闭歌单权限后原授权无法继续请求。运行 `docker compose exec litz python manage.py desktop-play-off` 仅关闭播放，保留歌单读取。已交付给播放器的缓冲内容可能继续播放。回退服务端版本前可用该命令移除播放授权文件。旧版设备令牌不支持这项授权。

新版客户端仍只向原 HTTPS 路径发送 POST。只有明确发送 `X-Litz-Playback: 1` 且已额外授权的设备才会在 open 响应中收到与曲目等长的 streams 标识列表。歌单内播放的 play 和 words 只接受 op、scope、key、track 四个字段。网关重新核验设备和网易云授权，重新读取账号歌单及曲目成员关系，使用既有授权预览服务，并在返回内容前再次核验。音频沿用 32 MiB 上限，歌词最多读取 60000 字节。不会创建下载任务或修改音乐收藏。旧客户端响应形状不变，旧服务端继续提供原只读能力。


### 桌面歌单备份到飞牛

仅当希望从电脑发起入库时启用。先在手机上绑定网易云和飞牛接收端，确认这台电脑已经有当前账号的 v2 歌单权限。核对设备清单中的设备标识，再用它替换 DEVICE_ID。

```sh
docker compose exec litz python manage.py desktop-nas-on --device DEVICE_ID
```

只授予这一台电脑。授权文件 `desktop-nas.sha256` 只保存与当前配对、账号代次和接收端对应的摘要。改授另一台电脑、换绑网易云、移除接收端或撤销设备后，原授权无法继续提交。原来的只读和播放授权不会自动获得入库能力。旧令牌不支持此功能。

电脑沿用 HTTPS 歌单入口，发送 `op=backup`、当前账号代次和歌单标识。支持读状态、扫描、核对、确认补齐、仅开启新增、暂停和恢复。除读状态外均检查版本，补齐还会重新读取歌单并验证预览结果。网关在请求前和提交时核对授权，限制仍与[手机端](playlist-follow.md)相同。电脑不提交下载地址、文件路径或音质参数，也不会收到接收端凭据。

随时可运行 `docker compose exec litz python manage.py desktop-nas-off` 单独撤销，回退服务前也可先执行该命令。已提交的任务、启用的自动入库及现有文件保留。要停止跟踪，请在手机上打开歌单的「飞牛自动入库」并关闭同步。关闭歌单权限也会清除桌面入库授权。

### 桌面多平台搜歌

只有在希望让指定电脑搜索 go-music-dl 曲库时才需要开启。先确认该电脑有当前账号的 v2 歌单权限，在网关核对设备标识后执行。

```sh
docker compose exec litz python manage.py desktop-search-on --device DEVICE_ID
```

这项授权只开放搜索。同时开启[在线播放](#桌面网易云在线播放)，才可试听授权范围内的结果。要保存到飞牛，还需为这台电脑开启[飞牛入库](#桌面歌单备份到飞牛)。手机和原歌单的权限没有变化。

- 仍使用原 HTTPS 歌单入口。`op=lookup` 的 `search` 接受关键词、已支持的平台和当前账号代次。平台和网关会收到搜索词。设备只取得精简曲目信息和临时标识。网关内存最多保留最近 8 次非空结果，每次 100 首，标识有效期 30 分钟，重启即失效。此功能不保存搜索历史。
- 仅在对应授权有效时，带 `catalog=true` 的播放或歌词请求才能引用该设备在当前代次拿到的具体搜索结果。普通歌单请求仍复核账号歌单成员。搜索结果不接受外部链接、客户端指定的音频地址或文件路径。
- `status` 读取选中歌曲的任务状态，`queue` 仅使用当前核对结果确认一首歌。飞牛重新绑定或任务状态变化后要重新查看。已有任务不会重复创建。网关沿用手机队列、自动音质和接收端策略，接收端离线时任务等待。指定音质的失败任务仍在手机管理。
- 运行 `docker compose exec litz python manage.py desktop-search-off` 可单独关闭，回退前也可先执行。重新授权会使旧搜索失效。已入队的任务、已保存的文件和播放器已缓冲的内容保留。关闭桌面歌单权限同时清除搜歌授权。未增加数据库字段。

### 按设备选择桌面只读能力

同一个网关现支持多台桌面只读设备，通过 `POST /pulse-edge/desktop/link` 的新协议 `{"v":2,"action":"issue","grants":[...]}` 为新设备选择 `monitor`（监控读数）、`usage`（AI 用量）、`unread`（RSS 未读）、`netease`（网易云只读歌单）及可选的 `details`（资源与趋势）、`processes`（进程占用）、`ops`（巡检与备份）、`nas`（线路与容器）中的子集；`nodes`（节点管理）当前没有桌面接口，请求时明确返回不支持。设备用 `POST /pulse-edge/desktop/pair` 的 `{"v":2,"code":"…","grants":[...]}` 兑换专属令牌，读回 `device` 和 `grants`；手机可用 `devices`/`revoke` v2 管理并按设备撤销。旧协议单令牌绑定保持原能力和原响应形状，不会被自动扩权；旧全局 `revoke` 为故障安全会撤销全部桌面设备。详细矩阵、请求/响应样例与未支持边界见 [权限清单](grants.md)。

`desktop-netease-off` 除删除旧管理员授权文件外，还会全局关闭 v2 网易云能力：剥离所有 v2 设备的 `netease`（保留监控/用量/未读等其他权限）并使含 `netease` 的待用 v2 邀请失效；`desktop-netease-on` 复开只影响后续显式签发和旧绑定，不自动恢复已撤的设备/邀请。随仓库提供的网关默认不预选，已有绑定不变。提供可选建议的兼容网关只会预选当前可授项目，仍须本人确认。

桌面 v2 最多保留 16 台已配对设备与 32 个待配对邀请（独立计数，可同时满额）；第 33 个邀请返回 `400 {"v":2,"error":"capacity"}` 且不改写状态，过期、取消或兑换释放名额。上版合计计数可能写入的 33～48 个存量邀请保持可读、可用但阻止新签发，不删除原记录。

桌面 v2 的 `issue` 成功响应新增随机 16 字节 `ticketId`（32 位小写十六进制，不是配对码摘要）；`status` 新增有效 v2 票据 `pendingIds` 数组（不含旧无 ID 票据）；`issue` 可带 `replaceId` 原子替换单张有效票据（找不到返回 `409 {"v":2,"error":"not_found"}` 且不新发），`cancel` 可带 `ticketId` 精准撤销单张票（不带时仍作废全部 v2 待用码，`cancelled` 为 0..48 整数）。`status.pending` 仍为 0..49（含历史和旧协议单码）；`enabled` 含待用邀请，不代表兑换成功。旧服务缺扩展时客户端应保守处理，不误报兑换、不默认作废他人票。旧全局撤权写 v2 状态失败时返回通用 503 空响应而非 200，可按幂等重试完成清理。
