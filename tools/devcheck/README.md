# 开发验证

先在可信工作树中确定基线，执行轻量预检。建议使用 Python 3.11 或更高版本。脚本不推送代码，不主动派发消息。

```sh
git rev-parse origin/main HEAD
python -B tools/devcheck/check.py --base origin/main
python -B -m unittest discover -s tools/devcheck -p "test_*.py"
```

预检使用本地已有的基线。确认它和计划集成的主线一致，必要时先更新远程跟踪引用。预检包含基线差异、仓库已有 preflight、Android 资源名称及常用图片头、测试范围建议和 Kotlin 静态检查。提交前先暂存自己的新增文件，再核对 `git diff --cached --check`。暂存前，原 preflight 的文档、冲突标记和脚本检查只覆盖已跟踪文件。

- Kotlin 检查对比基线和工作树。发现新增的同名类型通配导入歧义会返回 1，输入或扫描失败返回 2。参数、调用方、可见性提示供交叉审查，实际编译仍以 Gradle 为准。图片头通过也不保证能正常解码。
- `python -B tools/devcheck/route.py --base origin/main` 单独输出 JSON。关注 `full` 和 `reasons`，程序正常退出只说明已生成建议。静态工具给出的 `full` 表示需人工复核影响范围。普通 PR 自动做[快速预检](../../docs/testing.md#开发与交付)，按风险补足直接相关的检查。
- 需要查某个历史工作树时，执行 `python -B tools/devcheck/kotlin_check.py --root ../candidate --base origin/main`。只处理经过确认的本地仓库。不要执行来源不明的脚本或 Gradle 构建。

## Windows 上的 Android 反馈

可信工作树需要 JDK 21、Android SDK 37.0 和 Build Tools 36.0.0。使用项目自带的 Gradle Wrapper。只在专用开发环境运行，避免全局 Gradle 凭据、初始化脚本、签名材料、个人配置和真实服务。脚本筛选环境变量，单独设置 Android 用户目录，复用本机 Gradle 依赖。它不能隔离任意构建代码。

```powershell
python -B tools/devcheck/local_android.py fast --plan
python -B tools/devcheck/local_android.py fast
```

默认给 Gradle 传入 `--offline`。缺少 Wrapper 或依赖时，在确认项目依赖来源后显式加 `--online` 预热一次。Gradle 的离线参数无法约束所有插件的网络行为，尤其要留意 Lint 的依赖版本查询。

| 模式 | 适用场景 |
| --- | --- |
| compile | 编译 Debug 业务和仪器测试 Kotlin，检查接口修改 |
| fast | 在 compile 上加 JVM 单测，适合返修 |
| packages | JVM 单测、Debug 和仪器测试包，不安装到设备 |
| full | 在 packages 上加未签名 Release 和 Lint，开发对照用 |

同一 Windows 用户下所有工作树共用一个文件锁。排队默认最长 900 秒，`--wait 0` 表示忙时直接返回。准入时检查可用内存至少 3 GiB，采样 CPU 空闲至少 15%。每次最多 4 个 Gradle Worker，Gradle 堆上限 4 GiB，Kotlin 使用进程内编译。堆限制不包含进程的其他内存。请统一使用这个入口，直接执行 Gradle 的进程不受锁控制。

排队和执行前后检查 HEAD 与 Android 输入摘要。排队期间输入改变会中断，执行期间改变会使结果无效。记录保存在当前用户本地应用数据目录的 LitzDevCheck 下。返回 0 代表所选任务通过，1 代表构建失败或结果已失效，2 代表未能运行。工具不启动本机模拟器，不连接手机，不使用生产签名。

建议从独立的干净工作树运行。源码或资源中出现 Git 忽略的内容、本地属性文件或未覆盖的构建逻辑时，验证会拒绝启动或拒收结果，不读取忽略文件的内容。现有开发目录可保留原样。

若启动器意外关闭，文件锁可能先于 Gradle 释放。本机队列还会保留 `android.running`，后续入口发现标记会停止，不按超时猜测构建结束。由协调者核对该标记的启动时间、提交和进程，以及对应工作树的客户端、Gradle 任务和日志。确认残留任务已结束后，仅清除该用户 LitzDevCheck 目录下的这一个标记，再重新验证。无法确认时保持阻塞。不要停止其他项目的 Gradle 进程。

## 托管专项与正式回归

工作流进入默认分支后，可在 GitHub Actions 手动选择 **Litz development check**、受信分支及一项开发检查。只在本地证据不足且没有覆盖相同提交的检查时使用。

- compile 编译 Debug 和仪器测试 Kotlin，再运行 JVM 单测。
- reader、workspace、startup、upgrade、music17 复用仓库的合成测试包流程，只启动一台临时托管模拟器，运行所选的一组。它仍有准备完整测试包的成本。
- desktop、macos、gateway 和 playback 等建议按各自原有流程验证。原有六项检查和下面的界面预览都只供开发使用。

### Android 界面快速返图

在受信分支上手动运行 [Litz development check](../../.github/workflows/devcheck.yml)，选择一个 `preview-` 选项。也可将下面的 `BRANCH` 换成已推送的分支名，用 GitHub CLI 启动。每次运行都会占用一台托管构建机，不会调用本机的 Android SDK、模拟器或已连接手机。

```sh
gh workflow run devcheck.yml --ref BRANCH -f suite=preview-music
```

| 选择 | 预期画面 |
| --- | --- |
| `preview-workspace` | 首页首屏、关注动态、提醒与时光、设备、设置、RSS、书架，共 7 张 |
| `preview-reader` | 阅读工具栏、页面设置、整页预览，共 3 张 |
| `preview-music` | 音乐首页、首次使用、整理面板、播放条、窄屏、曲库、搜索、播放器，共 8 张 |
| `preview-all` | 共用一次 Debug 构建和一台临时模拟器，返回以上 18 张 |
| `preview-hosts` | 仅拍主机概览 1 张，检查同排告警卡与正常卡高度、磁盘指示条和底部留白 |
| `preview-details` | 另取工具组、RSS 阅读首页、仓库原刊、刷新计划、主机健康、备份与留存、三张卡的组合画面、网易云收藏、歌曲详情及换源，共 10 张。使用合成账号和内存数据，桌面卡由真实渲染器在应用内绘制，暂不含桌面宿主或真实同步 |

在 Actions 的本次运行中核对提交，下载 `android-preview-场景-运行号-尝试次数` 附件。附件保留 3 天。解压后的 `manifest.json` 列出完整提交、运行号、尝试次数、画面名、大小和 SHA-256。比较前先确认 `sha` 与要看的提交一致。计时从任务首步到首张 PNG 传入构建机、全部图片校验完成，均不含排队和附件上传。

预览只构建 Debug 和仪器测试包，使用离线 Android 15 模拟器（API 35，864 × 1840，320 dpi）和合成数据。沿用既有场景断言及实际方法核对，缺图、损坏、重复或跳过用例均会失败。失败时先查看对应步骤的日志，模拟器阶段另保留 1 天的失败阶段记录。不要把预览图用于正式图册或认定真机体验、Android 17、升级、音频传输和其他回归已通过。正式候选仍须运行完整的适用检查。

## 交接核验

`python -B tools/devcheck/handoff.py sample.json` 读取外部提供的脱敏快照，输入契约见 [handoff.py](handoff.py)，合成样例见 [test_handoff.py](test_handoff.py)。只读取单个文件，不连接聊天或 GitHub。命令能生成报告不表示任务已通过。

执行协调核对原请求和原会话，再将真实答复、完整提交号、检查结论与证据时间交给判定器。投递回执与实际回复分开。未收到回复先查原请求，禁止盲目重发。失败交回原岗位，候选改变后重新核验。完成后仍由独立岗位审查，签名、发布和部署各有单独授权。
