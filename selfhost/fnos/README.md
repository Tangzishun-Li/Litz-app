# 飞牛家庭音乐库

手机的 **音乐库** 有两条独立通道。可以只装播放服务，已有歌曲无需重新入库。

第一次使用，下载 [Releases](https://github.com/Tangzishun-Li/Litz-app/releases/latest) 中以 `-fnOS.zip` 结尾的文件，解压到新建文件夹。**不要把解压目录直接覆盖到已有的音乐目录。** 已部署的用户只更新 Compose、接收端脚本和模板，保留原先的 `.env`、身份卷、配对信息和播放器数据库。

| 需要做的事 | 手机入口 | NAS 一侧 |
| --- | --- | --- |
| 服务器搜歌，交给飞牛保存 | 连接飞牛、任务、飞牛曲库 | `compose.yaml` 接收端主动领任务。按[安装步骤](../../docs/server.md)配对 |
| 听已有歌曲、歌单和专辑 | 飞牛播放 | `listen.yaml` 启动只读挂载的 Navidrome |
| 在外面听歌 | 飞牛播放 → 服务器中转 | 在播放服务上加 `relay` 配置。飞牛主动出站，家里无需公网地址 |

## 扫码连接

5.3.0 可以沿用已保存的连接，不必重装 Docker 或重新配对接收端。第一次配置时，只需在可信电脑上生成一张播放配置码。

1. 如果已有配套的 Windows 配置卡，请选择「一键配置」。也可以在装有 Python 3 和 Tk 的电脑上，在本目录运行 `python -m pip install qrcode`，再运行 `python playback_code.py`。按照提示输入自己的播放服务根地址、普通听歌账号和中转码。使用 HTTPS API 密钥时留空音乐用户名。两条线路使用不同账号时请分别生成。
2. 在手机打开「音乐库 → 更多 → 音乐设置 → 扫码连接飞牛」。首次运行时允许在使用应用期间访问相机，对准完整二维码。先核对地址，点「验证并保存」。只填中转时无需连接家庭网络。要同时启用两条线路，请先回到可信家庭网络，确认两端为同一曲库，再勾选「同时保存并自动切换」。家庭 HTTP 没有加密。
3. 二维码包含登录凭据，任何拍到它的人都能读出内容。请使用自己的设备，当面扫描，不要截图、转发或上传。生成工具只在内存中绘图，60 秒后关闭。手机离线识别，确认后才向所选音乐服务验证。取消或验证失败保留原连接。没有相机时可继续手动填写。

## 已有曲库怎样升级到 5.3.0

手机可以单独覆盖安装。已有 5.2.3 播放服务或正在使用模块预览时，继续使用原来的曲库和连接即可。使用更早的服务时，可在方便时再更新模板。第一次安装请从下一节开始。

1. 等接收中的任务完成，在新文件夹解压。记下原 Compose 项目名、用户编号和音乐目录挂载，另存旧 `listen.yaml`、`compose.yaml` 与 `receiver.py`。保留原 `.env`、`config`、`identity` 数据卷、`player-data`、中转配置与曲库。不要删除卷或重新配对。
2. 在原播放项目的 `listen.yaml` 中核对 `radio.environment`，合并新版的三个 `ND_SCANNER_` 选项。保留各自原来的路径。模板开启[文件变化监听](https://www.navidrome.org/docs/usage/configuration/options/)，收到变化后等待 5 秒再扫描，另有两小时一次的计划扫描。文件系统上报、曲库大小与服务器负载都会影响出现时间。
3. 在飞牛 Docker 里只重新部署原来的播放服务。命令行可在原目录执行 `docker compose -f listen.yaml up -d radio`。使用中转的项目请保留原有 `relay` 配置和出站容器。
4. 装有下载接收端时，更新原接收项目挂载的 `receiver.py` 并重新创建 `receiver` 服务。命令行可在原目录执行 `docker compose -f compose.yaml up -d --no-deps --force-recreate receiver`。两个任务同时完成时会复用已落盘的完整文件。没有下载需求可跳过此步。
5. 用一首有权使用的歌曲试播。接收端的 `/library` 和播放端的 `/music/downloads` 应指向同一个飞牛目录，后者只读。在手机的「已写入」等待索引，出现「已关联 · 飞牛播放」后试播并拖动。疑似同名版本需手动选择。若没有文件变化通知，可在 Navidrome 手动扫描。
6. 如需回退，恢复之前保存的模板和接收脚本，使用原项目重建对应容器。保留曲库、数据卷和配对资料。

## 第一步　只在家里试播

1. 把解压出的 `Litz-fnOS` 目录复制到 fnOS。从源码安装时，对应 `selfhost/fnos`。保留现有的 `library` 和 `existing`，没有时再创建。前者用于接收端下载，后者可挂已有曲库。在 `listen.yaml` 里替换左侧路径，右侧保持 `/music/…:ro`。播放服务只扫描和读取音乐。
2. 新建 `player-data`，在飞牛文件权限里给运行容器的账号读写权限，同时给两个音乐目录读取权限。在 `listen.yaml` 旁边将 `env.example` 复制为 `.env`。在飞牛中启用显示隐藏文件，核对文件名没有多出的 .txt。按实际情况替换下面三行。保留原有接收端变量。UID 和 GID 是能访问这些文件的普通用户编号，可在 NAS 终端用 `id` 查看。
   ```dotenv
   LITZ_LAN_IP=192.168.1.20
   LITZ_UID=1000
   LITZ_GID=1000
   ```
3. 在飞牛 Docker 的 Compose 页面从 `listen.yaml` 建立单独的播放项目，也可在本目录运行 `docker compose -f listen.yaml up -d`。示例中用浏览器访问 `http://192.168.1.20:4533`。只在可信家庭网络初始化，第一时间创建管理账号，再新建一个没有管理权的听歌用户。请勿在路由器上对外转发 4533。
4. 在 Litz **音乐库 → 更多 → 音乐设置 → 飞牛播放连接 → 家庭直连** 填写该根地址和普通音乐用户名、密码。如需用 HTTP，请确认内网选项。HTTP 内容未加密，建议配置 HTTPS。有 HTTPS 时还可以使用 Navidrome 的 API 密钥。应用只在连接测试通过后用本机密钥加密保存凭据。
5. 在「歌曲」选曲，也可以打开「专辑」「歌单」「喜欢」或「搜索」。点歌曲从该首开始，点加号插到下一首。播放器支持切歌、拖进度、队列、顺序、循环、随机和定时停止。歌词随曲库提供，带时间的歌词可点行跳转。手机队列上限为 20,000 项。播放时按需装载曲目。飞牛连接默认只读，需要加星或追加到自己拥有的歌单时，在直连设置中单独允许并逐次确认。Litz 服务器歌单和手机歌单继续独立工作。

### 封面检查

1. 同一张专辑放在独立目录，目录里可放 `cover.jpg` 或 `folder.png`，也可以给音频嵌入封面。Navidrome 负责选图和索引，具体顺序见[官方封面说明](https://www.navidrome.org/docs/usage/artwork/)。先检查音乐目录的只读挂载是否包含图片，必要时在 Navidrome 中重新扫描。
2. 手机在「音乐设置」开启「读取飞牛列表封面」，回到「飞牛播放」刷新。单曲、专辑和播放中大图使用同一套只读 `POST /rest/getCoverArt.view` 接口。手机无需 NAS 文件权限，也不下载整首歌来找图片。
3. 如果只有中转缺图，核对音乐代理是否允许该请求，原样保留图片类型、`Cache-Control` 与 `ETag` 响应头。Navidrome 0.65.0 会对临时占位图[标记禁止保存](https://github.com/navidrome/navidrome/blob/v0.65.0/server/imghttp/headers.go#L23-L29)。避免给所有真实图片统一覆盖这个标记。请勿在问题反馈中粘贴请求体、账号或中转访问码。

## 可选　把新歌存入飞牛

1. 在手机 **音乐库 → 更多 → 连接飞牛接收端** 获取专用配对码，确认已连接自己控制的内容服务器。只想播放已有的歌时无需配对接收端。
2. 在项目目录建立 `config`、`existing` 和 `library`。把配对码单独保存到 `config/pair.txt`。在 `.env` 的 `LITZ_SERVER` 一行填入手机所连内容服务器的 HTTPS 根地址，省略末尾的 `/pulse-edge`。中转域名只用于播放。
3. 在飞牛 Docker 里另建一个 Compose 项目，选 `compose.yaml`。保留 `identity` 数据卷，等手机显示在线后移除 `pair.txt`。想让播放器看到刚下载的歌，请确认接收端和播放服务指向同一个 `library` 目录。
4. 用一首有权保存的歌曲试单。接收端主动领任务，曲库元数据只在你发起索引时提交。音乐文件留在家里。新文件需要播放器扫描后才出现在歌单和专辑列表，可在 Navidrome 手动扫描。回到 **已写入 → 核对飞牛曲库与版本** 确认对应录音，状态变为 **已关联 · 飞牛播放** 后可从这里听。

## 第二步　可选的异地播放

选择一台你控制并信任的 Linux VPS，例如离你较近的中转机。需要 Docker Compose 和专门的 HTTPS 域名。这里使用 [frp 的 TLS 验证](https://gofrp.org/en/docs/features/common/network/network-tls/)和独立的中转口令。VPS 会转发请求和音频，能接触到解密后的表单内容。请使用单独的普通音乐账号，关闭请求体和头部日志。VPS 不需要 NAS 登录权限。

1. 只把 `relay/` 装到中转机。在该目录运行 `sh setup.sh` 后再运行 `docker compose up -d`。脚本会拒绝覆盖已有材料。放行 TCP 17441 供飞牛主动连接。代理的 17443 只监听容器内回环，过滤后的 17845 只映射宿主机回环。不要把这两个端口直接公开。
2. 在 VPS 的 HTTPS 管理面板建独立域名，例如 `music.example.org`，目标填 `http://127.0.0.1:17845`。面板运行在容器里时，须让它能在隔离网络内访问目标。代理保留 POST、请求体、Range、Content-Type、X-Litz-Gate 和响应的 Content-Range，关闭缓存。不要直接转发到原始音乐端口。中转侧只处理播放、专辑、搜索、封面和歌词等指定只读接口。
3. 只把 `to-nas` 内的 `server.crt` 和 `link.token` 安全传到飞牛的 `bridge/`。给运行播放容器的用户读取此目录和这两个文件的权限。中转机的 `.env` 默认由脚本按当前 UID 和 GID 创建，如已有文件请确认 UID 和 GID 与 `private/` 所有者相符。私钥和 `private/` 整个目录都留在中转机。证书有效期 825 天，轮换时同步更新飞牛的证书。妥善保管和备份这些文件。
4. 在 NAS 的 `.env` 追加 `LITZ_TUNNEL_HOST=music.example.org`，域名要直接指向该 VPS，能连接 17441。运行 `docker compose -f listen.yaml --profile relay up -d`。默认不会启动中转。使用图形面板时需要启用 relay 配置或设置 `COMPOSE_PROFILES=relay`。
5. 在中转机上查看 `private/gate.env`，将等号后的中转访问码填入 **飞牛播放 → 服务器中转**。地址填 `https://music.example.org`。另填 Navidrome 的 API 密钥或普通音乐账号。NAS 的配对码、手机的绑定码、音乐访问码和隧道令牌各有用途。
6. 测试成功后关闭手机 Wi-Fi，用流量播放一首自己的歌并拖动进度。若报 404，检查访问码和 HTTPS 路由。若报 502，检查飞牛的 outbound 容器和 17441。关闭中转可在飞牛执行 `docker compose -f listen.yaml --profile relay stop outbound`。家庭直连仍可使用。

## 遇到问题

| 现象 | 先检查这里 |
| --- | --- |
| 家里连不上 | 手机先连家中 Wi-Fi。确认填的是 NAS 地址，`127.0.0.1` 只允许 NAS 本机访问。「家庭直连」填普通音乐账号 |
| 能登录但没有歌曲 | 查看卷左侧路径、目录读取权限和扫描状态。保留右侧 `:ro`。手动索引只更新 Litz 服务端清单 |
| 飞牛接收端一直离线 | 检查内容服务器的域名、配对码时效和文件名。不要把播放器密码写入配对文件 |
| 在家能听，外出无法播放 | 检查中转域名的 HTTPS、单独的音乐访问码、隧道运行状态和服务器时钟。播放列表按连接保存，切换通道后从新通道选一首歌 |
| 只想暂停 | 在 Docker 中停止对应的项目。不要删除挂载目录或身份卷。恢复时沿用原配置 |

实现依据包括 [Navidrome Docker 安装说明](https://www.navidrome.org/docs/installation/docker/)、[Navidrome 的 OpenSubsonic 支持范围](https://www.navidrome.org/docs/developers/subsonic-api/)、[Subsonic 兼容认证](https://www.subsonic.org/pages/api.jsp)和[逐行歌词接口](https://opensubsonic.netlify.app/docs/endpoints/getlyricsbysongid/)。只接入你有权保存和播放的音源。媒体服务与 Litz 独立部署。

## 同一个曲库的两种连接

在手机上分别保存家庭直连和服务器中转，确认两端指向同一个 Navidrome 实例，再启用 **直连与中转是同一曲库**。可选只用直连、只用中转、保持原连接或自动切换。自动模式遇到断线时会核对备用线路中的歌曲信息与播放位置。账号失效、曲目不同或信息不足时，先在手机上处理提示。重新配置后请核对同库选项，测试时可以先用自己制作的短音频。
