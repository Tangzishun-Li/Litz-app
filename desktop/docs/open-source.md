# Litz 桌面版组件及许可归档

Windows 本机助手沿用锁文件中的 [windows-sys 0.61.2](https://github.com/microsoft/windows-rs) 访问 Windows 本地服务与监听信息。许可为 MIT 或 Apache-2.0，具体校验值和许可正文随 Windows 包提供。

每个桌面发行包附上对应目标的 `THIRD-PARTY-NOTICES.txt`、应用的 [GPLv3 许可](../../LICENSE) 和[霞鹜文楷许可](../../app/src/main/assets/licenses/LXGWWenKai-OFL.txt)。Litz 源文件、构建脚本及依赖锁文件见[项目仓库](https://github.com/Tangzishun-Li/Litz-app)相应版本的源码归档。各第三方项目保留自己的许可条款。

PDF 显示由操作系统处理，Windows 使用 [windows 0.58.0](https://crates.io/crates/windows/0.58.0) 的 Data_Pdf 和 Storage_Streams 接口（MIT 或 Apache-2.0）。macOS 直接启用原锁文件中的 [objc2-core-foundation 0.3.2](https://crates.io/crates/objc2-core-foundation/0.3.2) 和 [objc2-core-graphics 0.3.2](https://crates.io/crates/objc2-core-graphics/0.3.2)（Zlib、Apache-2.0 或 MIT）。这些绑定未修改，校验值和许可正文随对应桌面包提供。不随包分发系统 PDF 引擎。

## 查找原文与源码

在清单里搜索包名及版本。每项包含 Cargo 声明、源码下载地址和锁定的 SHA-256。用 `Source` 链接下载指定版本的 `.crate`，核对摘要后按 gzip 压缩的 tar 归档解包。上游仓库链接供浏览，遇到分支移动以锁文件对应的发布源码为准。许可与声明按正文去重，沿条目中的 `T` 编号可定位到文末原文。同名包的不同版本分别列出。

| 范围 | 对应项目与材料 |
| --- | --- |
| 原生窗口与图形 | [egui 与 eframe 0.31.1](https://github.com/emilk/egui/tree/1669e52a7ccfc3489c1b0999b9ed48894a0b3887)、[wgpu 24.0.5](https://crates.io/crates/wgpu/24.0.5)、glow 及平台库。Windows 构建还使用 winresource 0.1.34 生成程序资源。GL 注册表的额外声明来自 khronos_api 的 XML。 |
| 字体 | [霞鹜文楷 Regular v1.530](https://github.com/lxgw/LxgwWenKai/releases/tag/v1.530) 沿用项目字库，许可为 SIL OFL 1.1。另有 [epaint_default_fonts 0.31.1](https://crates.io/crates/epaint_default_fonts/0.31.1) 的 Hack、Noto Emoji、Ubuntu Light 和 emoji-icon-font。清单逐一列出字库摘要和专属条款，含 Bitstream Vera、DejaVu、SIL OFL、Ubuntu Font Licence 和 MIT 声明。 |
| 播放与解码 | [rodio 0.20.1](https://crates.io/crates/rodio/0.20.1) 使用 CPAL 和 [Symphonia 0.5.5](https://github.com/pdeljanov/Symphonia/tree/6d533f26150953a882a6a111ebd13f0abf7129d5)。各项解码器、容器和元数据包按其发布源码使用，清单包含实际启用的 Cargo 特性、逐包下载链接和 MPL-2.0 原文。PCM 的 G.711 转换另保留 Sun Microsystems 的源码声明。 |
| 其他组件 | 清单同时覆盖网络、证书、二维码、文本解析、图片、压缩、系统接口与构建辅助包。包含 ring 的 BoringSSL、Fiat 和 once_cell 声明，以及 encoding_rs 的 WHATWG、Unicode 数据、W3C 等附加条款。 |

三个目标当前各有 19 个 MPL-2.0 包。Symphonia 系列占 14 个，清单按各包的作者字段列出 Philip Deljanov，以及部分包的共同作者 Kostya Shishkov、Johannes Hackel 和 dedobbin。其余为 cssparser 和 cssparser-macros（Simon Sapin）、dtoa-short（Xidorn Quan）、option-ext（Simon Ochsenreither）、selectors（The Servo Project Developers）。每个包的 `Source` 链接均指向本次构建使用的未修改源码。以后如引入本地补丁或更换来源，需同时提供对应修改后的源码、修改说明和许可材料。

webpki-roots 的 CDLA-Permissive-2.0 和 ICU4X 等组件的 Unicode-3.0 条款取自各自归档。unicode-ident 的组合许可另含 Unicode 声明。三份清单当前各有 19 个声明 Unicode-3.0 的包。第三方包的许可表达式均未声明 GPL 系列许可，MPL 正文中保留了对 GNU 许可的引用。根目录的 GPLv3 单独随应用分发。

## 离线生成

使用 Python 3.11 或更新版本、Cargo 和已缓存的 crates.io 源码归档，在组合后的 `desktop` 目录执行。联网准备缓存时可在构建阶段使用 `cargo fetch --locked`。归档脚本只运行离线的 Cargo 元数据查询，无需编译或执行第三方构建脚本。

```sh
python tools/notices.py --target x86_64-pc-windows-msvc --output dist/windows-msvc/THIRD-PARTY-NOTICES.txt
python tools/notices.py --target x86_64-pc-windows-gnu --output dist/windows-gnu/THIRD-PARTY-NOTICES.txt
python tools/notices.py --target aarch64-apple-darwin --output dist/macos-arm64/THIRD-PARTY-NOTICES.txt
```

[生成器](../tools/notices.py) 读取 `cargo metadata --locked --offline --filter-platform` 的解析节点与 `Cargo.lock`。统计包含构建依赖和 Cargo 解析到的可选组件，不能等同于二进制实际链接的库数。归档逐包校验缓存中 `.crate` 的 SHA-256，在内存中读取许可文件和已识别的源码声明。缺包、校验失败、未知来源、缺少已登记的专属条款或构建输入在生成过程中变化时，脚本返回失败，原有输出保留。输出为 UTF-8 纯文本。

有些包没有独立许可文件，或归档只保存了指向仓库上层许可文件的相对路径。此类条目保留上游声明、可获取的作者及版权信息、来源和版本，并明确标记使用[标准条款](../licenses)。标准文本按原许可内容保留，仅统一换行和行尾空白。MIT 条款取自 rodio 0.20.1，Apache-2.0 取自 encoding_rs 0.8.44，MPL-2.0 取自 cssparser 0.35.0，BSL-1.0 取自 error-code 3.4.0，Zlib 取自 glow 0.16.0。[CC0 1.0 Universal](https://creativecommons.org/publicdomain/zero/1.0/legalcode) 采用 libb2 随附的标准文本，供 hexf-parse 使用。

例如 egui 0.31.1 的包内未附顶层许可文件，清单保留作者 Emil Ernerfeldt、发布提交和 MIT 或 Apache-2.0 两套标准条款。macOS 的 [objc2](https://github.com/madsmtm/objc2) 按版本保留 Steven Sheldon、Mads Marquart 等作者信息。缺少作者字段的 objc2 子包按项目署名，并按各自声明附 MIT、Zlib 或 Apache-2.0 条款。项目署名和补充标准文本单独标识，不推定缺失的版权年份或权利人。发布前可用 `Upstream` 和 `Packaged VCS revision` 追溯上游仓库相应修订，补核工作区一级的声明。

更新依赖后，分别核对三个目标的包名和版本集合、锁定摘要、附录编号、字体文件及音频特性。自动收集不能识别任意源码注释中的授权条件。引入新资源或上游声明变化时，请复核原归档并相应更新收集规则。此清单供归档和复核使用，未进行法务审查。
