# Litz 并行开发指南

[首页](../../README.md) · [仓库规则](../../AGENTS.md) · [架构分工](../architecture/README.md) · [接口约定](../contracts/README.md) · [界面规范](../design-system/README.md) · [测试](../testing.md)

**接手一个任务时，先看它的最新 Issue 或 PR。** 找不到时，从下面的模块入口和实际源码确认当前状态。个人聊天、分支名称和探索文档都不能单独证明某项功能已上线。

## 分工

| 负责人 | 分支示例 | 负责的用户路径 | 从这里开始 |
| --- | --- | --- | --- |
| 总控 | `docs/parallel-development`、`integration/<topic>` | 需求拆分、共享接口、升级验证、审查和发布协调 | [架构](../architecture.md) · [自动测试](../testing.md) · [待审 PR](https://github.com/Tangzishun-Li/Litz-app/pulls) |
| 音乐 | `feature/music` | 从收藏集选歌，经播放栏到队列、歌词与续播，保留本机和 NAS 路径 | [现有音乐库](../music.md) · [播放器设计](../exploration/music-player/README.md) · [飞牛](../../selfhost/fnos/README.md) |
| 阅读 | `feature/reader` | 书架、书源订阅、跨源搜索、阅读、换源和进度同步 | [阅读](../reading.md) · [云端书库](../library.md) · [场景对照](../coverage-52.md) |
| 兴趣馆 | `feature/interests` | 公开收藏与分享导入、专题、兴趣回顾和项目跟踪 | [兴趣馆](../interests.md) · [收藏与时间线](../exploration/interests/README.md) |
| RSS | `feature/rss` | FreshRSS 维护、健康、视频订阅、单源文章预览与后续文章接口 | [刷新计划](../refresh.md) · [文章接入设计](../exploration/reading/reader-integration.md) |

一个分支可以有多次提交。某个 PR 完成后，下一项独立工作可从新主线另开 `feature/<module>-<topic>` 或 `fix/<module>-<topic>`。分支只表达当前任务，聊天可以长期保留。

## 从需求到合并

### 1. 选定范围

跨模块需求、长期探索和历史故障适合开 [Issue](https://github.com/Tangzishun-Li/Litz-app/issues/new/choose)。用一句话写出可验证的结果，例如「播放队列里同一首歌出现两次，重启后仍定位到第二次」。写明本次不做的事、依赖和验收设备。小改动直接使用 [PR 模板](../../.github/pull_request_template.md)。

### 2. 确认工作目录

在 Codex 为同一 Git 项目新建独立 Worktree，或打开已有的任务工作树。侧栏项目名称不能证明工作目录正确。在目标目录核对下面四项。

```sh
git rev-parse --show-toplevel
git status --short --branch
git worktree list
git log -1 --oneline
```

已有任务分支时继续使用。新的独立工作树如果处于 detached HEAD，先确认起点，再在这份工作树内创建具名分支。若自己使用 Git，可以从干净的仓库新建一份，下面以音乐为例。目录与分支已存在时无需重建。

```sh
git fetch origin main
git worktree add --no-track -b feature/music ../litz-music origin/main
```

不同工作树仍共享分支引用和远端。不要在其他人的工作目录运行切换、清理或重置命令。不要复制真实账号、服务配置和签名文件来补齐开发环境。

### 3. 并行实现与验证

1. 按[责任表](../architecture/README.md)划定写入范围。若两个任务都要改模块注册或同一个存档版本，先确定唯一修改者，另一方使用接口替身。只读调研不需要抢占文件。
2. 按独立的行为或修复提交，附上可失败的回归用例。推送前复查差异、提交历史、日志和截图，避免带入私人资料。在根目录运行 `python -B .github/scripts/preflight.py`，再复核改过的界面文字、无障碍标签、参数与测试调用方。小改动在功能分支按可验证场景集中推送，避免让每个调试提交都跑一轮设备。
3. 首个可验证提交推到自己的分支，开指向 `main` 的 Draft PR，写上关联 Issue、变更范围和测试路径。打开 PR 和向其继续推送会触发 [Verify Litz](../../.github/workflows/verify.yml)。单独推送普通功能分支没有这项保障。
4. 看最新提交所对应的检查。发生失败时记录分组、方法、首个实质错误和复现条件。基础设施中断可在记录后重试。产品回归补测试再修。完成自查后把草稿转为可审查状态，并把链接交给总控。

### 4. 总控集成

- 先审共享契约和迁移，再审调用方。无依赖的 PR 按风险和就绪程度排序。核对目标分支、实际差异、最新提交、测试结果与未解决意见。
- 依次合并。每合入一项，重新检查余下 PR 所基于的主线。有关联的分支在自己的工作树同步最新 `origin/main`，解决冲突并重新验证。即使文本无冲突，也要检查两个模块合起来时的行为。
- 合并后观察 `main` 上的 [Actions](https://github.com/Tangzishun-Li/Litz-app/actions/workflows/verify.yml)。失败先定位到提交和场景，暂停受影响的发布。能安全撤销时用独立回退 PR，也可提交带用例的修复。涉及存档时先验证新版数据是否仍能被旧版读取。
- 正式发布单独执行[发布核验](../testing.md#发布)。测试包、未签名产物和正式安装包必须分清。合并功能不会自动签名或更新用户手机。

### 同一期并行交付

5.3.0 的四项功能采用[同批预览](../preview-updates.md)。后续选择这种方式时，按下面的顺序处理。

1. 每条功能分支保留独立 PR。记录模块提交、共同依赖、Actions 运行和待处理意见。四项都验收后，核对每个预览分别使用对应功能提交和相同的更新、兼容及迁移逻辑。
2. 预览使用同一批次的版本号和内部版本号，后缀分别为 `-music`、`-reader`、`-interests` 和 `-rss`。保留原应用标识与安装证书。每份预览单独标记为 GitHub 的 Pre-release，排除在 Latest 之外。先测同批互切，再核对公开包。
3. 在独立集成分支逐项合入已验收的功能提交。保留原始历史，排除预览构建专用的版本修改。核对四个提交均在集成分支内，验收整包后以合并提交进入主线。更新任何模块的提交都要重新核对受影响的组合。
4. 集成后的主线通过检查再单开正式版 PR，提升正式版本和内部版本号。以主线成功构建的原始产物做[整合升级验证](../testing.md#从四个预览回到-53x)，核对安装包、来源与摘要，再离线签名。发布后复查 Latest、预览列表、原签名覆盖和断点续传。

正式版按批次固定版本与前置包。更新 `app/build.gradle.kts` 后，在 [release_history.py](../../.github/scripts/release_history.py) 登记新版本、安装序号、上一个正式版和它的签名 APK 摘要。打包、飞牛套件检查和覆盖安装共用这张表。下一批模块预览另行核对四条通道、安装序号和互切矩阵。

## 交接记录

把下列短记录放在任务的 Issue 或 PR 中。纯本地调研可直接在对话里交接。下一位接手者据此核验代码，无需转发完整聊天记录。

```text
模块与目标
任务链接、工作分支、基线与最新提交
已完成和未完成的用户路径
共享文件、依赖的接口与先后顺序
复现步骤、自动检查链接、真机验证范围
数据迁移、回退限制与隐私检查
下一步交给谁、需要决定什么
```

**例子**　RSS 增加文章收藏入口，兴趣馆准备支持手动关联文章。RSS 先提供只含来源标识和文章标识的合成示例，兴趣馆据此验证去重。总控确认账号切换与撤销关联行为。两边各自交付 PR，任何一方停用时，另一方仍能打开。这个例子描述协作方式，尚未启用跨模块同步。
