# Litz for Mac

Apple 芯片 Mac 专用预览。系统要求 macOS 14 或更新版本。主窗口、菜单栏和桌面卡使用 SwiftUI 与 AppKit。未连接服务器时，可以查看本机指标和听本地音乐。

## 先试一试

1. 选一种方式下载并核对文件。校验不一致时请勿打开。
   - **公开预览包**　直接下载 [Litz-5.3.5-macOS-arm64.zip](https://github.com/Tangzishun-Li/Litz-app/releases/download/v5.3.5/Litz-5.3.5-macOS-arm64.zip)，无需登录 GitHub。在下载目录执行 `shasum -a 256 Litz-5.3.5-macOS-arm64.zip`，与 [5.3.5 发行页](https://github.com/Tangzishun-Li/Litz-app/releases/tag/v5.3.5)同名文件的 SHA-256 逐位比对。
   - **开发验证包**　登录 GitHub，在 [Verify Litz for Mac](https://github.com/Tangzishun-Li/Litz-app/actions/workflows/macos.yml) 选已通过的提交，下载 `litz-mac-arm64`。解开外层归档，在包含 `SHA256SUMS` 的文件夹内执行 `shasum -a 256 -c SHA256SUMS`，确认 `Litz-Mac-arm64.zip` 校验成功。`commit.txt` 可用于比对源码提交。
2. 解开核对过的 ZIP，将 `Litz.app` 放进「应用程序」。更新时先退出再原位替换。预览使用 ad hoc 临时签名，尚未获得 Apple Developer ID 签名和公证。系统可能阻止运行或再次询问钥匙串权限。参见[图文指南](../docs/mac-preview.md)和 [Apple 的应用安全说明](https://support.apple.com/zh-cn/102445)，无需关闭防护。也可以按下方步骤从已审核的源码构建。
3. 打开「工作台」观察 CPU 和内存走势。首次采样后才能计算速率。打开「菜单栏」勾选指标、用上下箭头排序，选择常驻 1 至 3 项或轮换。单击菜单栏可以查看已选的其余项目、控制音乐、打开工作台和退出。系统菜单栏空间较窄时，建议选择一项并打开紧凑标签。
4. 打开「桌面小组件」挑选内容、尺寸、颜色和设备，点「添加到桌面」。直接拖动卡片即可移动。在该页编辑、移除或暂时隐藏。关闭工作台窗口后，桌面卡与菜单栏继续运行。退出应用后桌面卡消失，下次打开会按记录恢复。
5. 在「音乐」多选 Mac 或已挂载共享目录中的音频，使用播放、暂停、上一首、下一首、停止和进度条。文件需系统解码器支持。播放队列只在这次运行中有效。不会上传音频，不从其他播放器读取曲目信息。

## 通过 Tailscale 操作自己的 Windows 电脑

这项功能需要带「电脑工具」的 Mac 版本和单独安装的「Litz 电脑助手」。5.3.4 及更早的预览包没有这个入口。手机生成的服务器配对码仅用于读取摘要，电脑操作需单独授权。手机上的快捷设置见 [Android 电脑快捷操作](../docs/desktop-actions-android.md)。

1. 首次设置请在 Windows 电脑旁安装「Litz 电脑助手」，在同一 Tailscale 账号下指定这台 Windows 电脑、一部 Android 手机和一台 Mac。请在「Litz 电脑助手」里取用 Mac 专属连接串或二维码，手机使用自己的授权。配好后，使用 Mac 时手机可以离线。
2. 从 Mac 侧栏打开「电脑工具」，也可以从菜单栏点「连接 Windows 电脑」。粘贴连接串后点「核对电脑…」，或用「粘贴连接串或二维码」读取剪贴板里的一张二维码图片。连接串等同于电脑操作凭据，请只用可信方式传递，用完清理剪贴板和临时图片。
3. 与「Litz 电脑助手」逐项核对地址和完整证书指纹，再点「验证并连接」。Mac 会先读取状态，成功后才保存。更换电脑验证失败时保留原连接。重启 Mac 应用后点「刷新状态」查看最新结果，启动和定时刷新服务器都不会访问这台电脑。
4. 在「电脑工具」可以启动 RustDesk 服务，或指定 Bettbox 使用「系统代理」「虚拟网卡」。也可从菜单栏直接操作。每次点菜单栏的 Bettbox 切换，应用都会重新读取当前模式再请求另一种模式。读到未知模式时不会自动切换，请回「电脑工具」指定目标。
5. 「菜单栏入口」「启动 RustDesk」「切换 Bettbox」可分别关闭。「断开并移除」会移除 Mac 上的专属连接。要立即撤销旧授权，请在「Litz 电脑助手」中撤销对应设备。手机绑定、桌面卡和服务器连接均独立保留。

如果切换 Bettbox 后看到「模式未确认，请先刷新」，请先点「刷新状态」查看当前模式。仅在助手确认回退后才会显示「电脑已回退」。应用不会自动重发切换请求。

电脑没有响应时，请检查 Tailscale、「Litz 电脑助手」和对这台 Mac 的授权。读取状态最多等待约 4 秒，执行动作约 12 秒。连接中断或结果未确认时不会自动重发，请先刷新状态。证书更换或地址变化后要从「Litz 电脑助手」取得新连接，再选「更换电脑」。系统询问钥匙串权限时请先核对安装来源。

### 连接与隐私

Mac 只接受 `LITZPC1` 连接串中位于 `100.64.0.0/10` 的 IPv4 和固定端口 `47126`。使用 [Network.framework 的直连设置](https://developer.apple.com/documentation/network/nwparameters/prefernoproxies)，不走 Litz 服务器、系统代理或 HTTP 重定向。只有在核对叶证书 SHA-256 指纹并通过[服务器证书和地址验证](https://developer.apple.com/documentation/security/secpolicycreatessl(_:_:))后才会发送该电脑专用的授权。Mac 只读取状态、启动服务或指定代理模式，不接收任意命令。

Mac 的钥匙串单独保管不参与同步的加密密钥。连接串经 AES-GCM 加密后保存在沙盒内[标记为排除备份](https://developer.apple.com/documentation/foundation/urlresourcevalues/isexcludedfrombackup)的目录。偏好设置只记录三个开关。电脑授权与状态不进入 WidgetKit、桌面卡、服务器快照或日志。二维码在本机识别，只在点击粘贴时读取剪贴板。

## 连接手机已有的服务器

1. 在手机 Litz 的「设置 → 连接设置 → 连接 Mac」点「生成配对码」。手机和服务器均需支持此功能。
2. 打开 Mac 端的「服务器连接 → 手机配对」，照着手机填写 HTTPS 服务器地址和配对码。也可以在手机点「复制地址和配对码」，安全地传到 Mac 后点「粘贴配对信息」。粘贴内容分两行，地址在前，配对码在后。
3. 点「确认配对…」，在弹窗再次核对服务器地址与手机一致。确认后才提交一次。配对码 20 位，15 分钟内有效。新 Mac 配对成功后原 Mac 将失去权限，手机保持绑定。连接中断或响应丢失时，请回手机生成新码。不要向其他人转发配对信息和剪贴板内容。

已有独立 Mac 令牌的用户可选「高级 · 独立令牌」。自托管用户在 [Litz 服务端](../docs/server.md) 的 Compose 目录执行下面的命令即可签发。生成新令牌将使旧 Mac 令牌失效。请勿将手机的绑定令牌填到这里。

~~~sh
docker compose exec litz python manage.py desktop-token
~~~

Mac 端只接受 HTTPS 域名根地址及其 `/pulse-edge` 路径，可以带端口。自定义前缀和其他路径当前不支持。手填或粘贴时会提示「当前支持 /pulse-edge，未发送配对码」，不会猜测其他地址或回退重试。终端不输出访问地址或授权结果。新连接在钥匙串中将服务器地址和凭据作为同一项保存，不同步到 iCloud。切换服务器后会清除旧数据、固定的设备和额度选项，并关闭系统组件摘要共享。桌面卡的样式与位置保留。断开连接会移除本机的钥匙串项目。要使旧 Mac 凭据在服务器上立即无效，可在手机「连接 Mac」中点「撤销 Mac 授权」，或使用下面的命令。

~~~sh
docker compose exec litz python manage.py desktop-revoke
~~~

### 数据范围

| 功能 | 范围 |
| --- | --- |
| 服务器在线、CPU 与内存 | 使用设备采样时间。超过 35 秒的在线读数标为待更新，无样本时保留缺失状态。可在「设备」页或「菜单栏」选择节点 |
| AI 剩余额度 | 选择服务以及具体周期。已过重置时间的额度保留为上次读数 |
| RSS 未读 | 只显示服务端提供的总数，不读取正文、不修改已读状态。缺失、零篇与未刷新分开显示 |
| 这台 Mac | CPU 取相邻采样间的忙碌比例，内存按活跃页、驻留页和压缩页估算，与活动监视器统计口径可能不同。网速取启用中的 en 接口进出字节差，单位按十进制显示，不再次累计虚拟隧道 |
| 音乐 | 仅本地播放队列。默认在菜单栏和桌面卡隐藏曲名、设备名和服务商名称，主窗口仍可查看详情 |

无需替换手机绑定。Mac 的服务器连接只在配对时发出 `POST /pulse-edge/desktop/pair`，之后只用专属 Bearer 凭据读取 `GET /pulse-edge/desktop`。使用反向代理时请保留配对请求的 `Content-Length`，不要记录请求头、配对码或响应正文。Mac 无权管理服务器、修改账号、取其他平台凭据、写 RSS 或领取下载任务。禁止非 HTTPS、含账号或查询参数的地址及重定向。网关需支持[桌面只读服务](../docs/server.md)，旧服务返回拒绝时仍可使用本机功能。可以在连接设置选择「仅手动」关闭定时查询。切换账号、关闭自动刷新后，之前请求的迟到响应会被丢弃。

## 两种桌面组件

- **应用内桌面卡**直接由 Mac 应用绘制，不依赖共享容器。可分别设置多张服务器、额度、本机、RSS 和音乐卡。实时性取决于本机采样、服务器上报及刷新间隔。睡眠唤醒后会重新采样。
- **WidgetKit 系统小组件**支持小、中、大尺寸。在系统允许加载扩展的情况下，打开「编辑小组件」搜索 Litz。未签发团队共享容器的构建只提供独立本机负载，系统可能不会注册 ad hoc 扩展。用同一团队签署主程序和扩展、启用摘要共享后，系统小组件可以显示服务器、AI 和 RSS。只交换展示摘要，无令牌、地址、歌曲和队列。应用约每 30 分钟写一次，实际呈现由系统调度，旧快照会标出时间。停用分享和切换连接会移除共享文件并请求刷新，已有的系统快照可能延迟清除。参见 [Apple App Groups](https://developer.apple.com/documentation/xcode/configuring-app-groups) 与 [WidgetKit 刷新策略](https://developer.apple.com/documentation/widgetkit/keeping-a-widget-up-to-date)。

## 从源码构建

需要 Apple 芯片 Mac 和完整的 Xcode 16 或更新版本。使用仓库内的 Swift 源文件、苹果系统框架和 Android 版所用的霞鹜文楷，无需第三方包管理器。在仓库根目录执行。

~~~sh
bash macos/build.sh
open macos/build
~~~

本地输出 Litz-Mac-arm64.zip、SHA256SUMS 和提交标识。要执行核心测试、打包、解压后签名校验、冷启动探测、带共享组的组件编译检查和合成界面渲染，可在有图形会话的独立测试账号下执行 `bash macos/verify.sh`。该命令会启动构建出的应用，已有 Mac 连接时请使用独立测试账号。测试渲染入口只编入单独的 Capture 程序，不进入分发包。

本机持有 Developer ID Application 证书的维护者可通过本机环境变量 LITZ_MAC_IDENTITY 和 LITZ_MAC_TEAM 提供签名身份名称和 10 位团队 ID，再执行 build.sh。脚本校验两个签名的团队，使用 macOS 支持的团队前缀容器，启用 Hardened Runtime。签名、Apple 公证、装订凭证和真实 Mac 安装验收是不同步骤。构建流程不会上传证书、提交公证或发布。不要在 PR 工作流中传递身份或证书。

本目录遵循仓库的 [GPLv3](../LICENSE)。内置的霞鹜文楷保留[原字体声明与 OFL 许可](../app/src/main/assets/licenses/LXGWWenKai-OFL.txt)。
