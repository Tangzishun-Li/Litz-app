# Litz Sync · 单家庭密文中转

此服务独立运行，每个实例只有一个同步空间。设备在本地加密选定的进度、列表与标记。另一台设备可在手机离线时读取并更新这些记录。原书、歌曲、附件、访问凭据、私有订阅地址和飞牛连接配置请留在本地。服务没有文件中转接口。

旧手机网关、Mac 只读授权、云端书库、备份和飞牛服务继续独立运行。安装这个组件不会给旧设备授权。无需中转的用户可不部署，使用客户端另行提供的本地和局域网功能。

## 所需环境

- 一台由自己控制的 Linux 主机，Docker Engine、Compose v2 与同机 HTTPS 反向代理。用 [Docker host 网络](https://docs.docker.com/engine/network/drivers/host/)共享主机网络，进程只监听 `127.0.0.1:17847`。不要改为通配地址，也不要给该端口开公网或局域网访问。主机上的其他进程能够访问此回环端口。
- Python 3.12 与 SQLite 随镜像提供，单进程管理一个本机磁盘上的数据库。容器内存限制 256 MiB。建议为卷、临时恢复文件和快照预留至少 2 GiB。请勿让多个实例共用同一个卷或将活跃数据库放到网络盘。
- 一份可信的 HTTPS 证书。仅将原路径 `/litz-sync/v1/` 下的请求交给中转。客户端填写 `https://sync.example.invalid/litz-sync/v1/`，自行替换主机名。请勿把配对码、账号或令牌放在 URL。

## 获取、隔离验证和启动

从项目根目录生成独立源码包。打包器只读取白名单文件，拒绝覆盖已有包，成功时输出 ZIP 的 SHA-256。数据库、开发者配置、测试输出与旧网关均不打包。

```sh
python3 -B selfhost/sync/package.py Litz-sync.zip
unzip -q Litz-sync.zip
cd Litz-sync
sha256sum -c SHA256SUMS
python3 -B -m unittest -v test_relay
```

也可以直接在源码的 `selfhost/sync` 执行部署命令。先在空白的隔离环境核对测试，使用独立卷，不要在测试中输入私人资料。启动命令构建本地镜像 `litz-sync:1`，不会自动发布镜像。

```sh
docker compose config --quiet
docker compose build relay
docker compose up -d --wait relay
curl --noproxy '*' -fsS http://127.0.0.1:17847/healthz
```

健康检查成功时只返回 `{"ok":true}`。该路径仅供宿主机检查。文件系统默认只读，独立命名卷挂载到 `/data`，实际数据库在 `/data/sync/sync.sqlite3`。容器用户为 10001。若改用专用目录，先核对所有者和权限，目录为 0700、数据库为 0600。启动检查会拒绝其他用户可读的目录或数据库、符号链接及多重硬链接。

## 反向代理

以下片段放进已有的**同机 HTTPS** Nginx 站点。保留路径和 Authorization，覆盖客户端带来的协议头，允许最长 20 秒的等待请求完成。禁用该路径的访问日志、请求缓存、错误详情日志与上游重试。不要让反代记录原始请求、请求头、IP 或响应体。仅在严格的路径前缀上配此规则，原网关保持原路由。

```nginx
location ^~ /litz-sync/v1/ {
    access_log off;
    error_log /dev/null crit;
    client_max_body_size 68k;
    client_body_buffer_size 68k;
    proxy_read_timeout 35s;
    proxy_cache off;
    proxy_next_upstream off;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Forwarded-For "";
    proxy_set_header X-Real-IP "";
    proxy_set_header Connection "";
    proxy_http_version 1.1;
    proxy_pass http://127.0.0.1:17847;
}
```

如果使用同机 Caddy，可用 [handle 与 reverse_proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy) 保留前缀，配合 [request_body](https://caddyserver.com/docs/caddyfile/directives/request_body) 限制请求。确保站点日志与上层代理同样排除身份信息。容器内反代有独立网络时，容器自己的回环地址无法访问宿主机。应先让受控代理位于同一宿主网络。

```caddy
handle /litz-sync/v1/* {
    request_body {
        max_size 69632
    }
    reverse_proxy 127.0.0.1:17847 {
        header_up -X-Forwarded-For
        header_up X-Forwarded-Proto {scheme}
        transport http {
            response_header_timeout 35s
        }
    }
}
```

正式启用前，用空 JSON 确认外部未认证请求只得到 401 与 `{}`，同时确认没有暴露健康检查。反向代理需要做好连接数限制和超时控制。客户端遇到 HTTPS 错误应停止，切勿关闭证书校验。

## 授权和撤销

在私密的本机终端执行下面命令。请勿录屏、共享终端输出或将一次码放进脚本、日志和环境变量。所有一次码最长有效 15 分钟，同一用途再次签发即使旧码失效。

```sh
docker compose exec relay python relay.py owner
```

1. 第一次签发以 `O-` 开头，仅适用于从未配对的空空间。在首台可信设备上确认服务地址、生成同步密钥并妥善另存，再完成配对。初始码可用于设定空间密钥，请像管理凭据一样保护它。
2. 管理设备可邀请其他设备。分别传递 `M-` 邀请和原同步密钥，密钥只在可信设备间线下传递。某台设备输入错误密钥时会收到 403，修正后可在有效期内重试。客户端保留独立令牌，按需选择参与的内容。
3. 同一空间的成员都有读取和修改全部中转密文的权限。类别开关限制客户端同步行为，无法用于隔离互不信任的成员。需要隔离时，分开部署不同实例并使用不同密钥。
4. 管理设备可取消邀请、撤销单台成员。每台设备都可撤销自己。也可以在私密终端运行以下命令查看随机设备号并交互式撤销。剩余设备和旧网关不受影响。

```sh
docker compose exec relay python relay.py devices
docker compose exec relay python relay.py revoke
```

若管理设备丢失，在终端执行恢复命令。执行当刻立即撤销旧管理设备和全部待用码，保留其他成员。新管理设备用 `R-` 码和原密钥重新配对。

```sh
docker compose exec relay python relay.py recover
```

撤销会阻止后续 API 请求，无法收回已送达内容、已授权输出或该设备持有的共享密钥。若密钥外泄，应保留可信设备本地数据，停止旧空间，在独立空卷上重新建空间并生成新密钥。服务端无法找回丢失的密钥。

## 备份与恢复

在已完成首次配对的服务上创建一致的快照。每次换一个新文件名。快照包含原空间号、密钥校验值、最新密文、版本和加密删除记录，排除设备令牌摘要和待用码。请保管到独立安全位置，另存原密钥。原书、歌曲和客户端未发送的更改仍需在原设备保留。

```sh
umask 077
docker compose exec relay python relay.py backup /data/sync/snapshot-01.sqlite3
docker compose cp relay:/data/sync/snapshot-01.sqlite3 ./snapshot-01.sqlite3
sha256sum snapshot-01.sqlite3 > snapshot-01.sqlite3.sha256
```

如需回退，先暂停客户端并另存当前资料。镜像升级可在同一数据库版本上切回已验证的旧镜像。服务启动检查数据库版本，遇到不兼容会拒绝打开。普通重启和镜像更新不需要重新配对。

只有需要恢复快照时才使用以下步骤。先在无对外入口的环境验证快照来源、摘要和密钥。为恢复选择从未使用的项目名称，旧卷保留不动，两个实例不可同时占用端口。以下命令适用于 Linux shell。

```sh
sha256sum -c snapshot-01.sqlite3.sha256
docker compose -p litz-sync-recovered run --rm --no-deps -T relay python relay.py restore - < snapshot-01.sqlite3
docker compose stop relay
docker compose -p litz-sync-recovered up -d --wait relay
docker compose -p litz-sync-recovered exec relay python relay.py recover
```

恢复拒绝覆盖现有数据库，旧授权和旧邀请不会生效。重新配对后从游标 0 核对本地未提交变化与快照。快照之后的变化可能仅存于原设备，请逐项处理冲突。后续命令继续使用 `-p litz-sync-recovered`。若要取消切换，先停新实例再启动旧实例，切换期间的新数据要单独核对。不要使用删除数据卷的命令。

## 本机联调和组件来源

使用 Python 3.12 的合成测试不依赖容器。仅在隔离环境临时验证客户端时，可以先执行 `python -B relay.py --state data owner`，再执行 `python -B relay.py --state data serve --port 17847`。该适配器只绑定回环，接受明文 HTTP，仅供合成测试。正式部署必须使用 HTTPS 代理和镜像内的生产入口。

协议字段、限流、回退和冲突语义见 [PROTOCOL.md](PROTOCOL.md)。镜像与项目使用相同的 [Gunicorn 27.0.1](https://pypi.org/project/gunicorn/27.0.1/)（MIT），依赖固定 wheel 摘要，自带许可证保留于安装包。进程参数见 [Gunicorn 设置](https://gunicorn.org/reference/settings/)。独立发行包附项目根许可证。
