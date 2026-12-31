# Litz for Mac 预览版

[返回首页](../README.md) · [安装与源码构建](../macos/README.md) · [手机与服务器](server.md) · [隐私与备份](privacy.md)

适用于运行 **macOS 14 或更新系统的 Apple 芯片 Mac**。初次打开可先不配对，在工作台观察这台 Mac 的 CPU、内存和网速。采样需要一点时间，缺少读数时会显示横线。

## 下载和安装

1. 在[公开发行页](https://github.com/Tangzishun-Li/Litz-app/releases/tag/v5.3.5)选 [Litz-5.3.5-macOS-arm64.zip](https://github.com/Tangzishun-Li/Litz-app/releases/download/v5.3.5/Litz-5.3.5-macOS-arm64.zip)，无需登录 GitHub。
2. 在下载文件所在目录执行 `shasum -a 256 Litz-5.3.5-macOS-arm64.zip`。将输出的 64 位十六进制摘要与该发行页同名文件的 SHA-256 完整比对。若不一致，请勿打开该包。
3. 解压后将 `Litz.app` 放进「应用程序」。更新时先退出 Litz，再在原位置替换应用。无需删除本机设置和钥匙串条目。

预览版采用临时签名（ad hoc），尚未获得 Developer ID 签名和 Apple 公证。不同构建的[临时签名身份会变化](https://developer.apple.com/documentation/technotes/tn3127-inside-code-signing-requirements)，系统可能重新询问钥匙串访问权限或阻止运行。遇到系统提示时请核对来源，参阅 [Apple 应用安全说明](https://support.apple.com/zh-cn/102445)，无需关闭安全防护。

## 工作台

图册取自 [5.3.5 的 Mac 界面演示](https://github.com/Tangzishun-Li/Litz-app/actions/runs/50018931213/artifacts/17099890884)。设备状态、额度与时间均为合成资料。点图可查看原尺寸。

| 浅色工作台 | 深色工作台 |
| :---: | :---: |
| [![浅色工作台中的本机负载趋势、网速、设备和剩余额度](screens/mac-home.png)](screens/mac-home.png) | [![深色工作台，保留同一组读数和图表](screens/mac-home-dark.png)](screens/mac-home-dark.png) |

## 让菜单栏只显示常看的数值

在侧栏选 **菜单栏**，从九项指标里勾选需要的几项，用上下箭头调整优先级。顶部可同时显示一至三项，空间紧张时可启用紧凑标签或轮换。点菜单栏里的 Litz 图标，能看到全部已选读数，也能切换正在本机播放的歌曲。

<p align="center">
  <a href="screens/mac-menu.png"><img src="screens/mac-menu.png" width="65%" alt="选择菜单栏内容、顺序和轮换间隔"></a>
  <a href="screens/mac-menu-popover.png"><img src="screens/mac-menu-popover.png" width="31%" alt="从菜单栏展开九项读数及本机音乐控制"></a>
</p>

## 从菜单栏操作自己的 Windows 电脑

首次配置时，在已单独安装助手的 Windows 电脑旁完成授权。同一 Tailscale 账号下需指定这台电脑、一部 Android 手机和一台 Mac。电脑助手不随 Mac 预览包提供。配置好后，使用 Mac 操作电脑时手机可以离线。

在侧栏 **电脑工具** 粘贴 Mac 专属连接串或二维码。与电脑助手核对地址和完整证书指纹，选择 **验证并连接**。首次连接只查询状态。手机生成的服务器配对码只能用于下方的只读监控。

<p align="center">
  <a href="screens/mac-computer.png"><img src="screens/mac-computer.png" width="65%" alt="电脑工具中启动 RustDesk 服务或指定 Bettbox 模式"></a>
  <a href="screens/mac-computer-menu.png"><img src="screens/mac-computer-menu.png" width="27%" alt="菜单栏显示最近一次读取的状态和两项操作"></a>
</p>

菜单栏下方可以启动电脑上已有的 RustDesk 服务或切换 Bettbox。切换前会查询当前模式。无法识别时，回 **电脑工具** 直接指定「系统代理」或「虚拟网卡」。切换可能中断当前远控，操作结果未确认时请先刷新状态。[配置、撤销授权与故障排查](../macos/README.md#通过-tailscale-操作自己的-windows-电脑)

## 把桌面卡拖到想放的位置

在 **桌面小组件** 选择内容、尺寸和颜色，点 **添加到桌面**。卡片可独立拖动、编辑、移除或暂时隐藏。关掉工作台窗口后，卡片和菜单栏继续更新。退出 Litz 后卡片会消失，再次打开时恢复。

| 挑选内容和外观 | 应用绘制的桌面卡 |
| :---: | :---: |
| [![新建本机负载桌面卡，选择尺寸和颜色](screens/mac-cards.png)](screens/mac-cards.png) | [![四张独立卡片显示本机、服务器、RSS 未读和额度](screens/mac-desktop.png)](screens/mac-desktop.png) |

这些桌面卡由 Litz 管理。macOS 系统的 WidgetKit 小组件另受系统注册和签名限制。预览版没有团队共享容器，即使系统允许添加扩展，也只提供本机负载。上图中的服务器、RSS 和额度卡可从应用内添加。

## 从已绑定的手机配对

1. 独立 Mac 菜单栏版可沿用原连接。已有 Mac 专用只读令牌时，打开 **服务器连接 → 高级 · 独立令牌**。扫码或使用手机选择权限后生成的配对码，请使用 [Litz Desktop](../desktop/docs/devices.md)。
2. 手机仍能生成无需选择权限的旧式配对码时，在菜单栏版打开 **服务器连接 → 手机配对**，填写 HTTPS 地址和 20 位旧式码，或粘贴两行配对信息。核对地址后再确认。配对码一次有效，15 分钟后过期。
3. 菜单栏版可显示设备负载、可用的 Codex 额度和 RSS 未读总数。文章正文和登录信息留在原服务。旧式码兑换成功会替换原有的旧式 Mac 令牌。要撤销该令牌，在手机 **连接设备 → 已授权设备** 中核对并撤销「旧绑定」。

[![服务器连接页，仅使用示例域名，配对码输入栏为空](screens/mac-connection.png)](screens/mac-connection.png)

## 本机音乐

**音乐 → 添加音频** 可以从 Mac 或已挂载的共享目录选曲，支持拖动进度和切歌。队列只在本次运行中保留。Mac 不会上传音频，也不会接管手机的播放队列。
