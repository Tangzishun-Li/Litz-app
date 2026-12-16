# 模块预览与正式更新

在 **设置 → 应用更新** 选择 **检查更新** 查看正式版本。每天首次启动检查只提醒更高的正式版。未开启提醒时仍然可以手动检查。

## 第一次试用

5.2.3 及更早版本只查询正式版。需要试用时，在 [GitHub Releases](https://github.com/Tangzishun-Li/Litz-app/releases) 找到带有 **Pre-release** 标记的目标版本，下载与标签对应的 Litz APK，保留原应用并覆盖安装。也可以直接等待整合后的正式版。已安装较高版本时，请勿卸载应用尝试降级。

| 版本标记 | 试用内容 |
| --- | --- |
| `-music` | 音乐库与播放体验 |
| `-reader` | 书架、书源与阅读 |
| `-interests` | 兴趣馆与收藏 |
| `-rss` | RSS 订阅与维护 |

## 更换预览

1. 打开 **设置 → 应用更新 → 模块预览 → 查看预览版**。手动查询会读取最近 30 条 GitHub 发行记录。连接失败时，已绑定的服务器可以提供[另外缓存的预览列表](server.md#可选的模块预览缓存)。
2. 查看当前版本、模块名称、安装包大小和可用状态。点选同批的另一个模块，确认版本变化，再选择 **下载并校验**。取消不会开始下载。切换期间某一预览独有的入口可能暂时不可见。
3. 下载可暂停或更换线路。校验通过后选择 **安装更新**。Android 会要求你确认安装，部分系统还要单独允许此来源。更新完成后重新打开 Litz。

同一批只有一个应用实例。四份 `5.2.4-模块` 预览包使用相同的应用标识、安装签名和内部版本号 38。切换会替换当前安装，不能把多个预览叠加。可从 5.2.3 或预览版直接更新到内部版本号 39 的 5.3.0。已安装 5.3.0 后，5.2.4 预览会显示为「较早版本」，无法通过应用覆盖回去。[Android 更新规则](https://developer.android.com/google/play/app-updates)也适用于手动安装。个别厂商的安装器可能另有确认步骤。

下图来自模拟器，使用本地生成的发行记录演示当前版本和可选项。实际大小以查询结果为准。

<img src="screens/previews.png" alt="应用更新中的正式版和四个模块预览，音乐在用" width="320">

## 5.2.4 这一批怎样验证

| 模块 | 发行页 | 对应源码 | 独立检查 |
| --- | --- | --- | --- |
| 音乐 | [5.2.4-music](https://github.com/Tangzishun-Li/Litz-app/releases/tag/v5.2.4-music) | [423be0bf](https://github.com/Tangzishun-Li/Litz-app/tree/423be0bf6b8053f026051a21b2b94d3e12a42cbc) | [验证记录](https://github.com/Tangzishun-Li/Litz-app/actions/runs/49684453150) |
| 阅读 | [5.2.4-reader](https://github.com/Tangzishun-Li/Litz-app/releases/tag/v5.2.4-reader) | [97d4c53a](https://github.com/Tangzishun-Li/Litz-app/tree/97d4c53a1527c8be1e74eb8907c30e2f1b6275c9) | [验证记录](https://github.com/Tangzishun-Li/Litz-app/actions/runs/49684451707) |
| 兴趣馆 | [5.2.4-interests](https://github.com/Tangzishun-Li/Litz-app/releases/tag/v5.2.4-interests) | [9ef70c19](https://github.com/Tangzishun-Li/Litz-app/tree/9ef70c19e614ef09cfd4678d6972b765e184d695) | [验证记录](https://github.com/Tangzishun-Li/Litz-app/actions/runs/49684452413) |
| RSS | [5.2.4-rss](https://github.com/Tangzishun-Li/Litz-app/releases/tag/v5.2.4-rss) | [1599e852](https://github.com/Tangzishun-Li/Litz-app/tree/1599e8526720c1286ed8a7fb6e4f2f0590dee04b) | [验证记录](https://github.com/Tangzishun-Li/Litz-app/actions/runs/49684452917) |

[Android 17 切换记录](https://github.com/Tangzishun-Li/Litz-app/actions/runs/49687636417)使用上述四次构建的原始产物和同一个临时测试签名。模拟器从 5.2.3 出发，中途不清除数据，连续安装各个预览包，覆盖每个模块到其余三个模块的全部 12 种方向。对每次安装核对身份、书架、批注、进度、规则订阅、播放队列和底栏。还检验了同一条订阅在两个账号下的不同抓取权限，并且每次回到兴趣馆时都能解密之前写入的收藏与备注。

四份安装包都包含账号隔离和阅读存档修复，模块入口各有区别。发布时另用原签名包检查 5.2.3 到每个预览的实际安装。模拟器只使用合成资料，无法确认特定厂商安装器或用户设备上的所有行为。

## 更新前后的资料

保留应用安装即可沿用本机资料和绑定。建议先按[隐私与备份](privacy.md)另存重要内容。更新页会在安装预览前建立设置恢复点。建立失败时可释放空间后重试。设置恢复点只覆盖部分偏好，不能替代书籍文件、音乐文件、私有服务凭据或整个书库的独立备份。手动在系统文件管理器打开 APK 不会触发应用内的恢复点。

应用只允许当前项目的指定附件，核对文件长度、SHA-256、应用标识、声明版本、内部版本号和签名。仅同批不同模块可在明确选择后使用相等的内部版本号。包名、签名或校验失败时不要卸载原应用，重新查询目标发行版即可。预览不是正式更新提醒的一部分。
