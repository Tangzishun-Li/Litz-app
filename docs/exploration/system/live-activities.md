# OPPO 流体云调研记录

[探索提案](../README.md) · [项目首页](../../../README.md)

目前保留为待办。本版没有接入厂商 SDK、增加推送或悬浮窗权限，也没有启用额外后台进程。

[ColorOS 介绍](https://www.coloros.com/article/A00000075/)说明了系统胶囊、卡片及用户开关。系统设置中能看到支持的应用和服务。公开的接入资料显示厂商提供对接渠道。Litz 的场景能否获批、哪些具体系统版本可用，仍需厂商确认和真机测试。

## 候选方案

1. 先以用户主动发起、有明确结束时间的单次任务为候选，例如一次书库传输或飞牛入库。卡片只显示「传输中」、百分比和取消入口，完成或失败立即收起。播放沿用 MediaSession，设备常态监控与未读数量沿用桌面卡。
2. [接入准备](https://open.oppomobile.com/documentation/page/info?id=13572)和[厂商联系入口](https://open.oppomobile.com/documentation/page/info?id=13560)用于确认包名、任务场景和授权。[阿里云的渠道指南](https://help.aliyun.com/zh/document_detail/2997310.html)列出了任务类型、本地与远程两条路径。应用活跃时可评估[端侧意图共享](https://open.oppomobile.com/documentation/page/info?id=13558)和[数据结构](https://open.oppomobile.com/documentation/page/info?id=13565)。
3. 如需离开应用后由服务器更新，先确认[正式渠道凭证和服务标识](https://cloud.tencent.com/document/product/548/36658)。应用不得内置服务端凭证。系统通知和厂商授权须可独立关闭，撤销时一并停止更新。
4. 可独立评估 [Android Live Updates](https://developer.android.com/develop/ui/views/notifications/live-update)。需要用户发起、正在进行且有时效性的活动。系统会判断是否提升通知，厂商可附加条件。Android 的资格判断不能保证 ColorOS 显示胶囊。

真机验收应覆盖支持与不支持的 ColorOS 版本、系统开关、撤销权限、锁屏隐私、断网重连、进程重启、任务取消和超时清理。未获授权时继续使用普通通知与应用内进度。不读取其他应用通知，不申请无障碍权限，不模拟系统浮窗。
