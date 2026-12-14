# 飞牛家庭音乐库

手机的 **音乐库** 有两条独立通道。可以只装播放服务，已有歌曲无需重新入库。

| 需要做的事 | 手机入口 | NAS 一侧 |
| --- | --- | --- |
| 服务器搜歌，交给飞牛保存 | 连接飞牛、任务、飞牛曲库 | `compose.yaml` 接收端主动领任务。按[安装步骤](../../docs/server.md)配对 |
| 听已有歌曲、歌单和专辑 | 飞牛播放 | `listen.yaml` 启动只读挂载的 Navidrome |
| 在外面听歌 | 飞牛播放 → 服务器中转 | 在播放服务上加 `relay` 配置。飞牛主动出站，家里无需公网地址 |

## 第一步　只在家里试播

1. 把整个目录复制到 fnOS。保留现有的 `library` 和 `existing`，没有时再创建。前者用于接收端下载，后者可挂已有曲库。在 `listen.yaml` 里替换左侧路径，右侧保持 `/music/…:ro`。播放服务只扫描和读取音乐。
2. 新建 `player-data`，在飞牛文件权限里给运行容器的账号读写权限，同时给两个音乐目录读取权限。在该目录的 `.env` 中**追加**下面三行，按实际情况替换。保留原有接收端变量。UID 和 GID 是能访问这些文件的普通用户编号，可在 NAS 终端用 `id` 查看。
   ```dotenv
   LITZ_LAN_IP=192.168.1.20
   LITZ_UID=1000
   LITZ_GID=1000
   ```
3. 在飞牛 Docker 的 Compose 页面从 `listen.yaml` 建立单独的播放项目，也可在本目录运行 `docker compose -f listen.yaml up -d`。示例中用浏览器访问 `http://192.168.1.20:4533`。只在可信家庭网络初始化，第一时间创建管理账号，再新建一个没有管理权的听歌用户。请勿在路由器上对外转发 4533。
4. 在 Litz **音乐库 → 飞牛播放 → 家庭直连** 填写该根地址和普通音乐用户名、密码。如需用 HTTP，请确认内网选项。HTTP 内容未加密，建议配置 HTTPS。有 HTTPS 时还可以使用 Navidrome 的 API 密钥。应用只在连接测试通过后用本机密钥加密保存凭据。
5. 在「最近入库」打开专辑，或在「歌单」「喜欢」「找歌」里选曲。点歌曲从该首开始，点加号插到下一首。播放器支持切歌、拖进度、队列、顺序、循环、随机和定时停止。歌词随曲库提供，带时间的歌词可点行跳转。大歌单超过一千首时分页。账户的歌单和喜欢在 Navidrome 管理。原来的服务器「我的歌单」继续独立工作。

## 第二步　可选的异地播放

选择一台你控制并信任的 Linux VPS，例如离你较近的中转机。需要 Docker Compose 和专门的 HTTPS 域名。这里使用 [frp 的 TLS 验证](https://gofrp.org/en/docs/features/common/network/network-tls/)和独立的中转口令。VPS 会转发请求和音频，能接触到解密后的表单内容。请使用单独的普通音乐账号，关闭请求体和头部日志。VPS 不需要 NAS 登录权限。

1. 只把 `relay/` 装到中转机。在该目录运行 `sh setup.sh` 后再运行 `docker compose up -d`。脚本会拒绝覆盖已有材料。放行 TCP 17441 供飞牛主动连接。代理的 17443 只监听容器内回环，过滤后的 17845 只映射宿主机回环。不要把这两个端口直接公开。
2. 在 VPS 的 HTTPS 管理面板建独立域名，例如 `music.example.org`，目标填 `http://127.0.0.1:17845`。面板运行在容器里时，须让它能在隔离网络内访问目标。代理保留 POST、请求体、Range、Content-Type、X-Litz-Gate 和响应的 Content-Range，关闭缓存。不要直接转发到原始音乐端口。中转侧只处理播放、专辑、搜索、封面和歌词等指定只读接口。
3. 只把 `to-nas` 内的 `server.crt` 和 `link.token` 安全传到飞牛的 `bridge/`。给运行播放容器的用户读取此目录和这两个文件的权限。中转机的 `.env` 默认由脚本按当前 UID 和 GID 创建，如已有文件请确认 UID 和 GID 与 `private/` 所有者相符。私钥和 `private/` 整个目录都留在中转机。证书有效期 825 天，轮换时同步更新飞牛的证书。妥善保管和备份这些文件。
4. 在 NAS 的 `.env` 追加 `LITZ_TUNNEL_HOST=music.example.org`，域名要直接指向该 VPS，能连接 17441。运行 `docker compose -f listen.yaml --profile relay up -d`。默认不会启动中转。使用图形面板时需要启用 relay 配置或设置 `COMPOSE_PROFILES=relay`。
5. 在中转机上查看 `private/gate.env`，将等号后的中转访问码填入 **飞牛播放 → 服务器中转**。地址填 `https://music.example.org`。另填 Navidrome 的 API 密钥或普通音乐账号。NAS 的配对码、手机的绑定码、音乐访问码和隧道令牌各有用途。
6. 测试成功后关闭手机 Wi-Fi，用流量播放一首自己的歌并拖动进度。若报 404，检查访问码和 HTTPS 路由。若报 502，检查飞牛的 outbound 容器和 17441。关闭中转可在飞牛执行 `docker compose -f listen.yaml --profile relay stop outbound`。家庭直连仍可使用。

实现依据包括 [Navidrome Docker 安装说明](https://www.navidrome.org/docs/installation/docker/)、[Navidrome 的 OpenSubsonic 支持范围](https://www.navidrome.org/docs/developers/subsonic-api/)、[Subsonic 兼容认证](https://www.subsonic.org/pages/api.jsp)和[逐行歌词接口](https://opensubsonic.netlify.app/docs/endpoints/getlyricsbysongid/)。只接入你有权保存和播放的音源。媒体服务与 Litz 独立部署。
