<p align="center">
  <img src="docs/brand/Litz.png" alt="Litz 翻起的书页" width="112">
</p>

<h1 align="center">Litz</h1>
<p align="center">把正在读的书、常看的订阅和自己的服务器放在同一个 Android 工作台。</p>
<p align="center">
  <a href="https://github.com/Tangzishun-Li/Litz-app/releases/latest">下载 Android 安装包</a> ·
  <a href="docs/server.md">部署自己的服务器</a> ·
  <a href="docs/architecture.md">架构与存档</a> ·
  <a href="docs/privacy.md">隐私与备份</a> ·
  <a href="docs/open-source.md">开源组件</a>
</p>

## 从一本书开始

在 Android 8.0 及以上安装正式版 APK，打开后点 **仅本机使用**。进入 **收藏馆 → 阅读**，从文件管理器导入一本 EPUB，或者打开随包的《北岬来信》。下次从阅读小组件点封面，就能接着读。

其他应用若允许导出 EPUB，可以在分享菜单选 **存入 Litz 书房**，也可以在系统的“打开方式”中选择 Litz。确认后会把书复制到应用内。同一份文件再次分享时会接着上次的位置打开。仅有网页链接、加密书籍或没有授予文件读取权限的分享无法直接导入。

想直接从书库取书，打开 **阅读 → 找书**。选择“中文公共书目”再点“浏览”，选定可用的 EPUB 后点 **下载并阅读**。也可以选择 **接入自己的书库 → OPDS 书库**，填入个人书库提供的目录地址。已保存到书架的文件支持离线阅读。

有些长篇 EPUB 把几十章放进同一份正文，目录却只收录了出版说明。Litz 会尝试从正文标题补出目录。点阅读页中间打开 **目录**，输入目录序号跳到对应条目，或点“上节”“下节”在同一文件里的不同章节间切换。想让翻页更快，可以在 **排版 → 翻页** 选择“轻快”或关掉动画。

要查看服务器的负载，可以稍后在 **设置 → 连接设置** 输入自己的 HTTPS 服务地址和一次性令牌。项目没有公共监控账号。部署方法、Windows 主机接入和飞牛 Docker 配置见[服务器指南](docs/server.md)。

| 工作台 | 书房 | 收藏馆 |
| :---: | :---: | :---: |
| ![主机负载和订阅摘要](docs/screens/home.png) | ![书架和继续阅读](docs/screens/books.png) | ![模块入口](docs/screens/library.png) |

## 让桌面只留下常用的东西

**设置**里可以改底栏中间的三个位置。把阅读、音乐、RSS 放在手边，或留在收藏馆。左右滑动切换主页面，屏幕边缘保留给 Android 返回手势。关闭模块时，手机会撤掉相应的轮询和卡片刷新，原有资料会保留。独立运行的服务器和已经提交的 NAS 任务仍按各自计划运行。

**小组件**里可选外观、设备组合与标题，添加新卡或编辑桌面上已有的卡。桌面是否允许直接固定，由启动器决定。也可以长按桌面，从小组件列表里找到 Litz。

![同一组三台演示主机的六种卡片](docs/screens/device-cards.png)

| 设备总览 | 小组件 | 模块与底栏 |
| :---: | :---: | :---: |
| ![设备总览](docs/screens/devices.png) | ![小组件样式](docs/screens/widgets.png) | ![设置](docs/screens/settings.png) |

## 可用模块

| 模块 | 能做什么 | 需要什么 |
| --- | --- | --- |
| 阅读 | 书架与分组、目录、搜索、批注、书签、阅读记录、书源和桌面续读。TXT 使用中文原生排版，EPUB 使用 Readium 解析 | 本地文件可离线阅读。联网书源按需添加 |
| 设备与电脑通道 | 负载曲线、内存和磁盘、阈值、设备分组、卡片选择。电脑通道可独立关闭 | 自建服务与自有主机采集器。远程桌面另装 RustDesk |
| RSS | 分类、未读数、服务状态、重命名、移动、视频订阅、刷新计划 | FreshRSS API。哔哩哔哩和主动抓取需要额外配置 |
| 节点管理 | 多份订阅的余量、手动到期日、提醒、复制和组合卡片 | 自有订阅链接。流量读取取决于服务商提供的响应头 |
| AI 订阅 | 按服务选择显示项，展示余额、配额窗口和重置时间 | 自建服务代查，部分服务只有控制台入口 |
| 音乐库 | 搜索、试听、歌词、派单、查看入库结果 | 自建服务、可选音乐后端和 NAS 接收端。仅处理有权使用的内容 |
| 博客 | 草稿、编辑、版本检查和提交 | 本地可写草稿。联机功能要求兼容的 Studio 接口 |

| RSS 维护 | 多份订阅 | 阅读正文 |
| :---: | :---: | :---: |
| ![FreshRSS 模拟订阅](docs/screens/feeds.png) | ![服务商流量与提醒](docs/screens/traffic.png) | ![EPUB 正文](docs/screens/reader.png) |

以上截图均来自隔离的 Android 模拟器和示例资料。卡片图由应用的实际绘制代码生成。

## 架构与存档

```mermaid
flowchart TB
    UI["工作台 · 收藏馆 · 桌面卡片"] --> M["模块开关 · 导航 · 刷新计划"]
    M --> R["书房 · 本机排版 · EPUB"]
    M --> D["设置 · 书籍 · 摘录 · 草稿"]
    D --> P["本机设置恢复点"]
    D --> Z["密码加密的 ZIP"]
    Z --> F["手机文件夹 或 自选备份服务"]
    M --> A["可选的 HTTPS 签名请求"]
    A --> S["自建 Litz 网关"]
    S --> Q["FreshRSS · AI 服务 · 音乐后端"]
    N["Windows 或 Linux 主机"] -->|主动上报| S
    B["NAS 接收端"] -->|主动领取任务| S
```

正式版只携带程序、字体、图标和示例书。个人连接、设备密钥、书库及设置在本机单独存放。换机前请在 **设置 → 本机资料与备份** 导出加密 ZIP。详见[目录与数据模型](docs/architecture.md)和[恢复范围](docs/privacy.md)。

## 更新和自行构建

- **正式版**可从 **设置 → 关于 Litz 与更新** 检查 GitHub Releases。下载时可暂停或离开本页，在同一版本继续。下载后校验长度、SHA-256、包名、版本与签名，安装由 Android 确认。更新同签名版本请直接覆盖，避免卸载导致设备密钥丢失。
- **自行构建**请准备 JDK 21、Android SDK Platform 37.0（`platforms;android-37.0`） 和 Build Tools 36.0.0，设置 `ANDROID_HOME` 或使用 Android Studio。仓库包含 Gradle Wrapper。Windows 将 `./gradlew` 换成 `.\gradlew.bat`。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
./gradlew :app:assembleRelease :app:lintRelease
```

调试包在 `app/build/outputs/apk/debug/`。自行构建的 release 默认为未签名包，需用自己的密钥签名。请固定保管该密钥，以便今后覆盖更新。自签版本不能用官方签名的安装包直接覆盖。

[贡献与验证](docs/architecture.md#开发验证) · [问题反馈](https://github.com/Tangzishun-Li/Litz-app/issues) · [开发者 Tangzishun-Li](https://github.com/Tangzishun-Li) · [GPL-3.0-only](LICENSE)

提交反馈前，请遮盖设备地址、令牌、订阅链接和私人内容。
