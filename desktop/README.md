# Litz Desktop

在 Windows x64 和 Apple 芯片 Mac 上独立使用的 Rust 桌面预览。工作台、书房、音乐和 RSS 各有原生界面。可以先导入电脑上的一本书或一个音乐文件夹，再按需连接设备、订阅或账本。没有手机和服务器也能打开本机内容。

## 先打开应用

已有管理员为这台电脑单独准备的加密连接文件时，在工作台点 **导入连接**，也可从 **设置 → 常规 → 从服务器接入** 进入。详见[初始化和授权边界](docs/setup.md)。只有手机配对码的用户仍可按各模块说明单独连接。

1. 核对构建附件里的 `SHA256SUMS`，将 ZIP 完整解压。Windows 打开 `Litz Desktop/Litz.exe`，Mac 把 `Litz Desktop.app` 移到「应用程序」再打开。Mac 预览包使用临时签名，未经 Apple 公证。不要关闭系统安全保护。
2. 在「工作台」选择常用入口，在「设置 → 常规」调整主题、比例和启动页面。**登录后启动默认关闭**，开关只影响当前系统账户。移动程序前请先关闭，搬好后再打开。
3. 如果只在同一网络下传书或歌曲，两台设备进入「同步 → 局域网互传」即可。选择自建同步时，先读[跨设备同步](docs/sync.md)，在手机和电脑分别确认需要的范围。

在 **设置 → 应用更新** 手动检查。桌面仍为预览，选择 **桌面预览 → 检查更新** 才能看到适合本机的新包。点 **用浏览器下载 ZIP** 后，回到同一页选 **校验已下载的 ZIP**。Windows 可分开查看主程序与接收组件的安装和运行状态。详见[发布清单、核验与回退](../docs/contracts/release-manifest.md)。

原有 [Mac 菜单栏版](../docs/mac-preview.md) 和 [Windows 电脑助手](docs/computer-tools.md) 可继续使用。新应用使用自己的系统凭据和本机目录，不自动复制旧应用的设置。仍在使用旧 Mac 监控授权时，请不要在只有一个授权名额的旧网关里重新兑换监控码。启用新的跨设备同步不要求重新兑换监控授权。

## 功能与限制

| 入口 | 这版可以做什么 | 使用时注意 |
| --- | --- | --- |
| [工作台、收藏馆和小组件](docs/workspace.md) | 自定义常用模块、搜索、快捷键和独立置顶卡片 | 退出进程会同时关闭卡片。旧版 Mac 的菜单栏和 WidgetKit 单独保留。 |
| [书房和 RSS](docs/reading.md) | 导入本机原书、书架归档、续读、OPML、FreshRSS 或 Google Reader 兼容账号、图文阅读 | 原书通过局域网或本机导入。RSS 同步已读和星标，同一来源的文章仍从各自账号读取。 |
| [音乐](docs/music.md) | 电脑曲库、飞牛 Subsonic、歌单、封面、歌词、播放队列和接续 | 电脑单独连接飞牛。服务端可给已配对的桌面开启只读网易云歌单，登录凭据留在服务端。 |
| [兴趣馆和博客工作室](docs/interests.md) | 收藏整理、历史回顾、Markdown 编辑和本机保存 | 账号按设备独立配置，发布操作需单独确认。 |
| [设备、AI 订阅、节点](docs/devices.md) | 按需本机采样、授权上报、只读监控、额度和流量快照 | 原有只读授权支持的接口有限，节点的手机专属接口不会自动开放。 |
| [电脑工具](docs/computer-tools.md) | Windows 工作台可查看本机接收和服务状态并打开配对面板。远程页可查询自己的电脑、启动 RustDesk 及切换 Bettbox | 被控电脑需已配置助手，使用独立的电脑配对。 |
| [蜜蜂记账](docs/ledger.md) | 本机多账本、跨币转账、日历统计、预算和周期记账、账单导入与加密备份、工作台速记。可单独连接 BeeCount Cloud 查账、记账和管理资料 | 默认关闭。本机账目与云账本分开。跨端合并本机流水需另设[加密文件同步](../docs/beecount.md#跨端加密流水同步)。升级前请阅读[回滚限制](docs/ledger.md#升级与回滚)。 |
| [同步与互传](docs/sync.md) | 自建中转、前台更新、离线待办、冲突核对及同网文件互传 | 每台设备单独授权。中转不传音乐或原书文件，也不能代替备份。 |

## 构建与验证

在目标操作系统上安装稳定版 Rust、Python 3.12。Windows 的官方构建使用 MSVC、Windows SDK 与资源编译器，Mac 使用 Apple 芯片与 Xcode 命令行工具。用 `rustc -vV` 检查 host。在本目录运行以下命令，Windows 用 `x86_64-pc-windows-msvc`，Mac 用 `aarch64-apple-darwin` 替换 `TARGET`。Windows 上 Python 命令通常为 `python`。

```sh
cargo fetch --locked --target TARGET
cargo fmt --check
python3 -B -m unittest discover -s ../selfhost/sync -p test_relay.py
cargo test --release --locked --offline
cargo build --release --locked --offline
python3 -B tools/package.py --target TARGET
```

打包器要求空的 `dist` 目录，也可以传入 `--dist` 指定新的输出目录。它核对原生架构和打包前后内容，解压后用合成资料各走一遍标准与紧凑布局，保存窗口截图、提交号和 ZIP 摘要。测试从内存资料库开始，无法验证真实钥匙串、登录项、音频设备、个人数据或真机网络。

- [双平台工作流](../.github/workflows/desktop.yml)仅生成验证附件，不会发布或安装。
- [依赖许可与源代码](docs/open-source.md)说明第三方授权和包内清单。
- [Android 端配置](../docs/realtime-sync-android.md)和[独立部署服务](../selfhost/sync/README.md)可分别使用。
