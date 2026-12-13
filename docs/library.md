# 云端书库与异地副本

## 手机上第一次同步

1. 在 **书房 → 顶部云朵** 或 **设置 → 云端书库** 查看已绑定服务器的状态。仅本机模式可以继续使用原有的本地备份。
2. 默认只选收藏的书，可以切换到全部藏书。书源和规则订阅有单独开关。这些规则里可能含有私人地址或请求头，确认自己的同步范围后再上传。
3. 设置至少 10 个字符的独立口令。请在密码管理器保留一份。换机要使用相同口令，丢失口令后无法靠配对令牌找回。
4. 点 **建立书库并同步**。有异地副本时，可稍后在这里点刷新看最近一次回执。自动同步默认关闭，开启并成功上传后，本机用 Android Keystore 保护口令，约每小时在非计费网络且电量充足时检查。系统可能延迟运行。关闭自动同步会移除本机保存的口令，关闭阅读模块会取消后台任务。
5. 换机先完成新机绑定，再选择版本 **合并**，最后同步本机。已有书保留较新的位置，书签按 ID 合并。已有订阅保留本机配置，恢复的新增订阅默认手动更新。中断后可重复合并。合并旧版本不会删除新阅读进度。

本地原书按文件内容识别，未变动的原件重复使用。书名、文件夹、连载目录、批注与阅读位置放在加密目录中。连载正文缓存、脚本和域名授权、AI 密钥、手机身份、VPN 订阅、NAS 登录口令都不会随书库上传。书库适合阅读同步，完整的应用资料迁移另见[本机资料与备份](privacy.md)。服务器可见对象大小、数量、密文摘要、访问时间和版本对应关系。

## 在自己的服务器开启

更新[自托管网关](server.md)，保留原数据卷。网关复用手机签名通道。若自设反代，请放行 `/pulse-edge/library/` 的 GET 和 POST，每次请求最多 512 KiB。网关保留最近五个已提交版本，默认总额 6 GiB，保留 1 GiB 可用空间。手机支持本地单本 640 MiB，单次目录解压后限 24 MiB，最多 4096 本。上传失败不会发布半份目录。服务器发现基准版本过期会返回 409，先合并最新版本再上传。

## 可选的第二台 Linux 服务器

副本机只主动访问主服务器的 HTTPS，无需对外开放端口。使用独立的复制令牌，权限限读取已提交密文和确认最近的版本，无法以手机身份操作。下面的命令在仓库的 `selfhost` 目录运行。

先在主机执行 `docker compose exec litz python manage.py library-token`。复制令牌到安全位置，避免粘贴到聊天、命令参数或截图。轮换会让旧复制令牌失效。若要完全停用，用 `docker compose exec litz python manage.py library-revoke`。

副本机需要 Python 3.10 或更高版本、systemd 和独立的数据空间。把 `selfhost/` 复制到副本机。在该目录执行以下命令。第一步为新装专用，已经装过可跳过创建账户。

```sh
sudo useradd --system --user-group --home-dir /var/lib/litz-library --no-create-home --shell /usr/sbin/nologin litz-library
sudo install -d -o root -g litz-library -m 0750 /opt/litz-library /etc/litz-library
sudo install -m 0644 library_store.py library_replica.py /opt/litz-library/
sudo install -m 0644 replica/litz-library-copy.* /etc/systemd/system/
sudo python3 replica/configure.py
sudo systemctl daemon-reload
sudo systemctl start litz-library-copy.service
sudo systemctl enable --now litz-library-copy.timer
sudo systemctl show litz-library-copy.service -p Result,ExecMainStatus
```

按提示填写主服务器内容接口，例如 `https://litz.example.org/pulse-edge` 和刚才生成的复制令牌。定时器约每十分钟尝试一次，数据在 `/var/lib/litz-library`。只有完整下载并校验后才切换本地版本。主服务器发生故障时，应先停定时器、保留整个副本目录，再在新网关停机状态下将 `editions.json` 和它引用的 `.blob` 文件恢复到独立的 `/data/library-v1`，属主与网关数据卷一致。请在新网关上重新绑定手机，验证可解密再处理旧副本，保留独立离线备份。
