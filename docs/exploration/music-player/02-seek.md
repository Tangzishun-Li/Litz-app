# 02　进度条既能看见音乐，也能准确落点

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [播放布局与手势](01-player.md) · 下一篇 [待播与重排](03-queue.md)

**试一个动作**　上一遍听到副歌前有半秒停顿。想再听时，你会先找那段相对安静的形状，在它前面按住，确认时间，再松手。若误触，可以在放手前取消。判断波形是否值得做，就看这件事有没有更容易。

## 三种进度条各解决什么

| 证据 | 实际做法 | 对 Litz 有用的部分 |
| --- | --- | --- |
| [Litz 现有定位][l-play-282-297]与[播放服务的位置采样][l-service-835-853] | 有时长且可寻址才提供滑块。拖动有独立时间，结束才定位。播放期间服务周期更新 | 沿用可寻址判断和松手提交。不要为动画把整个会话改成逐帧发布 |
| [NeriPlayer 的状态和预测][n-waveformslider-133-215]与[曲线绘制][n-waveformslider-266-342] | 此组件以相位和正弦生成波浪，播放、等待、拖动有不同表现，还有平直样式 | 学它区分等待与播放，以及让稀疏进度更新看起来连续。规则波浪不能据此当作一首歌的音量分布 |
| [Namida 的幅度读取][a-we-14-45]、[缓存与缩减][a-we-117-168]及[当前曲校验][a-wc-39-80] | 在后台读取或生成音频强弱的概览，按用途缩到不同规模。结果回来还要确认仍在播这首 | 有真实数据才展示音量轮廓。整首形状为找段落服务，当前位置的强弱可供可选封面律动使用 |

**原理**　RMS（均方根）是对一小段采样幅度做能量概括。波形柱展示时间段之间的强弱关系，无法证明哪段一定是副歌，也不表示音质。频谱显示不同频率的强弱，等待动画只说明还没准备好。三者要用不同的呈现方式。这里依据公开的调用和数据处理说明，未检查私有解码库。

## 为什么看起来细腻

1. **先有完整轮廓，再用颜色表达时间。** [底色和已播层][a-w-114-169]共享同一组柱形。低对比的未播部分保持可见，已播颜色取自当前主题。手指预览优先于播放进度，避免两条互相拉扯的游标。
2. **细节按屏幕算。** [绘制与像素对齐][a-w-231-391]集中绘制圆角柱，尽量让柱边和间距落在物理像素上。它还针对渲染后端选择绘制方式。可借鉴的是减少每帧布局和不均匀的细缝，具体实现应在 Compose 上另测。
3. **手指触发的反馈有起点和终点。** [按压与回弹][a-w-405-519]只在触摸附近出现凹陷、回弹和向邻近柱传播的形变，静止后停掉更新。[定位结束][a-mp-2256-2287]才触发用户主动跳转的波纹。普通播放经过同一位置不应一直震动。
4. **困难的地方才多帮一步。** [回到开头的吸附][a-sm-8-24]与[手势取消和标记][a-mp-2324-2374]降低了找零点和误触拖动的代价。提示范围和真正跳转的范围分开。长有声书还必须限制吸附的时间跨度。

## Litz 的四个位置

| 值 | 谁决定 | 哪些时候可以变 |
| --- | --- | --- |
| 真实进度 | 同一 Media3 播放会话 | 播放、暂停、定位、切歌、恢复 |
| 画面进度 | 最近一次可靠位置、经过时间、实际倍速 | 只在正常播放时短距离平滑推进，缓冲或暂停立即停，定期对准真实进度 |
| 预览进度 | 当前手指或无障碍调整 | 优先显示目标与时间差，不写播放历史、不更新跨设备断点 |
| 待确认目标 | 松手后的一次定位请求 | 收到新位置确认后撤去，失败回到真实位置。换曲、换版本、路由失效时旧请求作废 |

**例子**　暂停在 01:12，拖到 02:08。按住阶段只显示“定位至 02:08　+56 秒”。取消后回到 01:12。松手后服务器需要等待时，显示目标和等待状态。收到 02:08 的实际落点仍然保持暂停。若曲目在等待时换成下一首，上一首的完成通知无效。

### A　先保证能准确操作

- [ ] **W01 · P0** 为本机、已保存离线、直连、中转各跑一次按住、移动、松手。移动期间底层定位请求为零，松手最多提交一次，暂停状态不变。
- [ ] **W02 · P0** 拖出热区向上取消，预览变成“松开取消”。来电、系统取消和切歌也清空预览。确认没有调用换歌、收起或定位。
- [ ] **W03 · P0** 无时长、直播型输入或明确不可定位时展示已播时间和原因，不提供假滑块。能恢复定位能力后再启用，不需要返回重进。
- [ ] **W04 · P0** 画面插值仅用于显示。暂停、缓冲、后台、倍速变化、连接切换和跳转后重新取基准。听歌时长与续播只看实际播放事件。
- [ ] **W05 · P0** 点按容易落在开头附近时，先显柔光再吸附。用 12 秒提示音、4 分钟歌曲、90 分钟讲座试验。以触摸宽度和最大秒数共同约束，能到零也能到第 5 秒。
- [ ] **W06 · P0** 给读屏提供当前值、总长、前后小步和直接输入。小步不受整条波形吸附影响。静音段也保留连续可触区域和清楚的当前位置。
- [ ] **W07 · P0** 同曲出现两次、并发换版本或断线恢复时，用当前入队项和请求轮次核对回执。旧预览绝不能落在新项上。

### B　再加入可解释的波形

- [ ] **W08 · P1** 先在已授权本机文件和完整离线副本上生成。先出声，波形晚到时在原高度淡入。过长、权限撤回、损坏和解码不支持都能回到直线。
- [ ] **W09 · P1** 首次听远程歌曲时默认使用普通进度。没有全曲数据，不为画波形额外拉整首。部分缓存只在能准确对齐的已知区间绘制，否则继续用直线。
- [ ] **W10 · P1** 同一录音的相同内容复用幅度概览。文件替换、不同混音、不同剪辑和账号变更要能失效。缓存可清理，不能连带删除离线原音或个人书签。
- [ ] **W11 · P1** 按可用宽度和显示密度计算柱数。缩放、旋转和分屏后重排几何，无需重新解码。对比窄屏与平板的均匀间距、中心线和末柱。
- [ ] **W12 · P1** 波形底图与变化的已播层分离。播放每前进一帧只更新必要区域，检查封面解码、队列条目和歌词排版没有随之反复执行。
- [ ] **W13 · P1** 深色、浅色、灰色和高饱和封面下，已播与未播除颜色外还有亮度、形状或细游标差异。缓冲提示与已播边界不可混淆。
- [ ] **W14 · P1** 预览时间出现在手指上方且避开屏幕边缘。真的跳转时仅给一次局部波纹，滑到一半取消不发成功反馈。关动画后仍可辨认落点。
- [ ] **W15 · P1** 给后台计算设并发与空间预算。切歌优先处理当前曲，退出后释放任务，快速连切 20 首不积压一串整曲解码。

### C　让它也适合听书与练习

- [ ] **W16 · P2** 结合[长按书签][a-ui-widgets-seekbar-bookmarks-57-91]，支持长按空处标记、点标记试听、长按标记改名。靠太近时给列表，标记优先于零点吸附。
- [ ] **W17 · P2** 读取真实章节并显示当前章节名。书签是个人位置，章节来自媒体，歌词是时间行，三者可单独隐藏。缺章节不能凭波形自动编标题。
- [ ] **W18 · P2** 练习模式试用[起止书签][a-bm-127-148]。先校验终点晚于起点，明确显示循环区与退出按钮。切到别的录音或有声书章节不继承上首循环。
- [ ] **W19 · P2** 长音频试验在拖动时切到更短的时间窗口，显示窗口覆盖范围。粗调到第 43 分钟后微调 3 秒，有显式按钮可完成同样操作。

**值得保留的判断**　先用一段自己制作的“轻声 → 静音 → 强音 → 轻声”音频验形状，再盲选三段让人回找。真实波形应让回找更快或更准。若只有视觉偏好，保留为样式选项，避免为了默认开启增加移动流量或首播等待。

[回到总表](README.md) · 下一篇 [待播与重排](03-queue.md)

[l-play-282-297]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt#L282-L297
[l-service-835-853]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt#L835-L853
[n-waveformslider-133-215]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/component/playback/WaveformSlider.kt#L133-L215
[n-waveformslider-266-342]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/component/playback/WaveformSlider.kt#L266-L342
[a-we-14-45]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/waveform_extractor.dart#L14-L45
[a-we-117-168]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/waveform_extractor.dart#L117-L168
[a-wc-39-80]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/waveform_controller.dart#L39-L80
[a-w-114-169]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/waveform.dart#L114-L169
[a-w-231-391]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/waveform.dart#L231-L391
[a-w-405-519]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/waveform.dart#L405-L519
[a-mp-2256-2287]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L2256-L2287
[a-sm-8-24]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/seek_magnet.dart#L8-L24
[a-mp-2324-2374]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L2324-L2374
[a-ui-widgets-seekbar-bookmarks-57-91]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/seekbar_bookmarks.dart#L57-L91
[a-bm-127-148]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/bookmarks_controller.dart#L127-L148
