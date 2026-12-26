# Litz 发布清单 v1

适用于 Android、Rust 桌面端和发布工具。独立 Swift 菜单栏应用、Windows 接收组件和飞牛模板不参与桌面更新。本文中的版本、文件和命令用于说明格式，不表示对应版本已发布。

## 用户路径

| 入口 | 可选择的版本 | 下载和安装的边界 |
| --- | --- | --- |
| Android → 设置 → 应用更新 → 检查更新 | 正式 APK。可选的每日提醒也只查正式版 | 手动点「下载并校验」。通过后点「安装更新」，应用复核文件后交给 Android 安装器。需要安装来源授权时按系统提示操作，再回到原页确认 |
| Android → 设置 → 应用更新 → 模块预览 → 查看预览版 | 已明确发布的模块或整合预览。点开详情后再次确认 | 沿用下载和签名校验，切换预览前还要成功建立设置恢复点 |
| Windows / Mac → 设置 → 应用更新 | 默认只查正式版。手动选「桌面预览」再点「检查更新」才显示匹配的预览 ZIP。选择只保留在本次会话 | 「用浏览器下载 ZIP」仅向系统浏览器请求下载。下载完成后回到原页点「校验已下载的 ZIP」，选择文件，核对长度、SHA-256 和包内程序架构。不会自动解压、启动或安装 |

桌面应用显示当前程序内置的版本。Windows 的「刷新本机状态」分别读取主程序、固定安装位置的接收程序的文件版本。文件版本来自 Windows 版本资源，不能推断当前进程运行的是哪份磁盘文件。接收端只在核对监听进程路径后显示运行中，未监听不等于进程已停止。读取失败、缺少版本资源、未确认的运行版本均显示未知。没有接收组件也能更新主程序。

Windows x64 预览包未做发布者签名。Apple 芯片 Mac 要求 macOS 14 以上（含 14），使用临时签名，未经 Apple 公证。校验和不能证明发布者身份。需要保留 SmartScreen、Gatekeeper 和系统安装确认。系统拒绝时停止，不要关闭保护。桌面包不更新独立接收组件。

## 发布者生成和复核

1. 在发布工作区外单独暂存已核验的最终文件。先按[正式发布核验](../testing.md)确认同一候选提交和原始构建产物。用现有发行流程核对 APK 的应用标识 `site.litzs.pulse`、版本名、版本码和正式签名，确认可覆盖前置包。核对桌面构建的 `commit.txt`、`SHA256SUMS`、应用版本和架构，保留[原始 ZIP](../../desktop/tools/package.py)字节。不要放入签名材料或个人导出。
2. 使用[发布工具](../../tools/release_gallery.py)的 `manifest` 子命令。传入经核验的 Android 安装序号和桌面实际预览版本。它检查归档布局、CRC、PE 或 Mach-O 架构和 Mac 应用信息，计算最终文件的长度和 SHA-256。例如 `5.3.14-preview.2` 要求 Mac 包内 `Info.plist` 的 `CFBundleShortVersionString` 为 `5.3.14`，`CFBundleVersion` 为字符串 `2`。只改 ZIP 名、缺少构建号或序号不符都无法生成清单。工具不读取签名材料，不替代发行流程对 APK 和程序实际版本的核验。仅发布 Android 时省略 `--desktop-version`。
3. 命令在暂存目录独占新建 `Litz-release.json`，打印其 SHA-256。复核后由发布负责人把清单与原文件放到同一标签的 GitHub Release。不要手改、重新排版或附加换行。生成命令不联网，不会创建发行记录或触发构建。
4. 公开后，由有权限的发布核验负责人对相同输入再加 `--verify`。此时只读固定仓库的公开记录与清单，比较本地最终文件、公开附件元数据和清单。另按原流程重新下载公开包，复核签名和从前置版本覆盖升级。`--verify` 本身不下载整包。

合成示例使用仓库外的独立暂存目录 `../reviewed`，其中有 `Litz-5.3.14.apk`、`Litz-Desktop-5.3.14-preview.1-Windows-x64.zip` 和 `Litz-Desktop-5.3.14-preview.1-macOS-arm64.zip`。

```sh
python -B tools/release_gallery.py manifest --stage ../reviewed --tag v5.3.14 --android-code 54 --desktop-version 5.3.14-preview.1
python -B tools/release_gallery.py manifest --stage ../reviewed --tag v5.3.14 --android-code 54 --desktop-version 5.3.14-preview.1 --verify
```

`select` 是发布后的只读检查。它只查询指定公开标签和清单，输出匹配附件的通道、版本、字节数、摘要和下载地址，或报告不兼容原因。示例中的客户端版本、系统和架构参数在本地比较，不发送给仓库。

```sh
python -B tools/release_gallery.py select --tag v5.3.14 --platform android --arch universal --os-major 37 --current 5.3.13 --code 52
python -B tools/release_gallery.py select --tag v5.3.14 --platform android --arch universal --os-major 37 --current 5.3.14-preview.1 --code 53
python -B tools/release_gallery.py select --tag v5.3.14 --platform windows --arch x64 --current 5.3.13-preview.1 --preview
python -B tools/release_gallery.py select --tag v5.3.14 --platform macos --arch arm64 --os-major 14 --current 5.3.13-preview.1 --preview
```

## 选择与信任边界

[合成 v1 样例](../../app/src/androidTest/assets/release-v1.json)在三端测试中复用。示例摘要对应 `fixture-android`、`fixture-windows`、`fixture-macos` 三段 ASCII 测试数据，不是可安装文件。

- 只从 `Tangzishun-Li/Litz-app` 的 GitHub Releases API 读取元数据。正式检查使用 `/latest`，明确查看预览时读取最近 30 条。拒绝草稿、未识别的标签、预发布标记冲突和同一发行标签的重复候选。桌面以数值比较三段版本和预览序号，同一版本不重复下载。
- 桌面预览在最新适用的基础版本内，按当前平台和桌面完整版本核对所有已验证候选。例如 `v5.3.14` 与 `v5.3.14-preview.1` 都附带 Windows `5.3.14-preview.1` 时，长度和 SHA-256 均相同才合并为一项。任一不符就提示冲突并停止，交换发行顺序也一样。Mac 和 Windows 各自判断。
- 固定文件名 `Litz-release.json`。先对照 API 的上传状态、精确网址、字节数和 SHA-256 核对清单本身，再逐项用同一条 API 记录核对清单列出的附件。下载地址由仓库、标签和受限文件名组成，清单无网址字段。API 请求不跟随重定向。应用内的公开附件请求只允许 HTTPS 跳转到 `release-assets.githubusercontent.com` 或 `objects.githubusercontent.com`。浏览器接手后的网络行为由系统管理。
- 清单最多 32 KiB，紧凑 ASCII JSON，对象键按字典序排列，无 BOM、空格和尾随换行。未知或重复字段、未知版本、错误类型、非法大小、同平台多包、架构不匹配等均拒绝。GitHub 原生元数据中的无关附件不参与选择。
- 顶层字段为 `schema`（整数 1）、`repository`、`tag`、`packages`、`requiredServices`（空数组）和 `optionalServices`（依次为 `desktop-grants-v2`、`sync-grants-v2`）。后两项描述[分项授权](../grants.md)所需的可选服务能力，不是设备授权。客户端不向业务服务探测权限，不据此更改绑定、令牌、同步或业务开关。旧服务和无账号环境保留原能力。
- 每包字段为 `platform`、`arch`、`channel`、`version`、`versionCode`、`minOs`、`name`、`size`（正整数字节）和 `sha256`（64 位小写十六进制）。每份清单有且仅有一个 APK，允许附带桌面预览。

| 平台与架构 | 通道与版本 | 系统门槛与容量 |
| --- | --- | --- |
| `android / universal` | 与标签去掉 v 后严格相同。正式标签取 `stable`，已知预发布标签取 `preview`。正整数版本码还须与实际 APK 相同 | `minOs=26`，最多 300 MiB |
| `windows / x64` | 只接受同一三段基础版本的 `-preview.N`，通道为 `preview`。桌面不使用 APK 安装序号，`versionCode=0` | `minOs=0` 表示本协议没有额外版本限制，最多 512 MiB |
| `macos / arm64` | 与 Windows 相同。即使 Android 发行记录是正式版，两个桌面包仍需明确选择预览 | `minOs=14`，最多 512 MiB |

Android 比较版本名和安装序号。合成的 5.3.13（52）和 5.3.14-preview.1（53）都能直接选中 5.3.14（54）。同一基础版本的正式包不会回退到整合预览。只保留[同批不同模块预览](../preview-updates.md)明确互切且序号相等的例外，整合预览不参与。桌面同名版本即便附件被替换也不会作为新版本推送。

## 失败、重试与回退

- 尚未发布清单时，Android 保留原有 GitHub APK 元数据、包名、版本和签名检查。桌面提示未发清单，没有下载按钮。已公布清单但无法验证时停止，不按旧格式重新解释。旧网关的 APK 缓存和分段接口不变。公开列表请求失败时，手机可从绑定网关获取候选，再按标签向公开仓库核对。公开仓库完全不可达时不能建立新的下载依据，已确认的下载仍可尝试原线路。
- 关闭「每天首次启动时检查正式版」后，在途检查即使在再次开启后才返回，也不会写入或弹出提醒。清单被拒绝时清除旧版本提醒及检查时间，保留忽略记录和升级设置，下次启动可重试。普通断网保留此前的提醒。手动检查和下载独立于该开关。
- Android 暂停或断网后，使用「继续下载」。进程退出后重新检查对应版本，预览需重新选择。部分文件按摘要隔离，206 必须匹配起止和总长，200 从头覆盖，416 清除旧前缀后重试。损坏的内容不能进入安装器，重新检查或切换线路。已绑定网关请求的设备证明不会转交 GitHub。
- [网关缓存](../server.md)的最高版本登记独立于 APK 和当前可见清单。导入时按通道比较版本、长度和摘要，下载后持锁复查再替换。预览撤下后保留版本登记，迟到的旧列表不能撤下新条目或恢复已撤条目。文件丢失或损坏时不提供下载，可同步同版同摘要的原包或更高版本。登记损坏时暂停该通道导入，不能自动从低版本重新开始。
- 桌面断网后可重新检查。浏览器支持时可在那里续传，否则重新下载。选错文件、文件不完整、同长度篡改、ZIP 或架构错误都不能显示校验通过。校验只读所选文件，不上传路径或内容。切换通道和重新检查都会撤掉旧下载入口。
- 旧服务无需先升级。卸载应用、清除资料或重新配对都不是恢复步骤。回退本功能可撤回客户端改动并沿用旧缓存和原有发行附件，旧客户端会忽略额外清单。已升级的设备保留资料和绑定，出现问题时使用更高版本修复，不覆盖降级。桌面手动替换前请另存资料并保留原程序。

## 离线复核

根目录运行 `python -B .github/scripts/preflight.py` 会执行图册、发布清单和网关缓存的合成测试，不请求 GitHub。可分别复查以下用例。

```sh
python -B -m unittest discover -s tools -p "test_release*.py"
python -B -m unittest discover -s selfhost -p test_update_cache.py
python -B .github/scripts/test_baseline.py
```

Android 的 `DistributionTest` 覆盖解析、关闭时迟到的响应和损坏清单后的重试。`PackageStreamTest` 使用原有离线模拟器与合成包，在同一设备连续执行两轮，每轮从零开始，检查切换线路后的 Range 续传、签名与安装目录访问。每轮只清理自己创建的分片、安装文件和设置恢复点目录。实际下载继续使用原有目录。`ReleaseVersionTest` 和 `ReleaseDownloadTest` 覆盖版本与下载规则。Rust 定向测试位于 `shell::settings::updates`，其中 `desktop_identity_is_independent_of_android_tag_and_list_order` 复核两种顺序和两个平台。离线合成测试无法代替真实系统安装、公共下载、接收进程核验或签名覆盖验证。
