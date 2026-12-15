# 探索与设计提案

[项目首页](../../README.md) · [现行架构](../architecture.md) · [功能验证](../testing.md)

这里收录尚在比较、设计或等待验证的方案。先看各专题的结论，再按需要读操作清单。已能使用的功能以[音乐](../music.md)、[阅读](../reading.md)和[刷新](../refresh.md)指南为准。

| 主题 | 从哪里读起 | 需要决定什么 |
| --- | --- | --- |
| 音乐播放器 | [三方比较与清单](music-player/README.md) · [从收藏集到续播](music-player/collection.md) | 怎样把 Namida 的定位、队列、调音体验和 NeriPlayer 的原生交互经验用在 Litz 上，同时保留飞牛双线路 |
| 兴趣馆 | [收藏与时间线](interests/README.md) | 如何把仓库、视频和笔记带回同一专题，区分当年的收藏和今天的导入 |
| 文章阅读 | [Read You、AI 与桌面卡](reading/reader-integration.md) | 如何复用订阅与刷新设置，隔离账号、正文和翻译请求 |
| 系统集成 | [OPPO 流体云](system/live-activities.md) | 哪些有明确结束时间的活动适合系统展示，未获支持时怎样退回普通通知 |

## 原提案去向

[音乐库与兴趣馆原稿](https://github.com/Tangzishun-Li/Litz-app/blob/a77df4a7df7e8f6e15054ffc68fedc13945479dd/docs/music-and-interests.md)的收藏、音源、Android 17 和迁移用例保留在[音乐专题](music-player/collection.md)，兴趣归类与长期回顾移到[兴趣馆](interests/README.md)。两者只通过用户选定的专题和歌单关联。阅读与系统调研各自归档，版本验收表仍在[原位置](../coverage-52.md)。
