# 04　耳机适配、均衡器与每首歌的设置

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [待播与重排](03-queue.md) · 下一篇 [外观与设置](05-appearance.md)

**听到变化，也能解释变化。** 拿同一首现场录音，用书桌耳机听时需要一条校正曲线，换到车上不想沿用。与此同时，这首歌有一处单独调低的音量。用户需要一眼认出哪一项跟着设备走，哪一项属于歌曲，哪里能恢复。

## 先拆出四件事

| 任务 | 读到的做法 | Litz 的选择 |
| --- | --- | --- |
| 输出选择 | [Litz 耳机按钮][l-play-334-341]目前进入[系统输出选择][l-strip-127-134]。Namida 将输出、路径和声音控制放在同一流程 | 保留一键选择输出，旁边增加“声音与耳机”。选择耳机和改变声音是两个独立动作 |
| 耳机校正 | Namida [设备与预设关联][a-ae-16-43]跟随[实际输出切换][a-ao-231-280]，找到预设时应用到全局 EQ。NeriPlayer [输出与具体设备][n-audioeffectsmodels-139-181]在[路由变化][n-audioeffectsowner-70-92]时重新计算 | 学习跟随路由和作用域提示。建议 Litz 在计算生效值时叠加设备选择，不把最后一副耳机的选择写回通用默认 |
| 单曲覆盖 | Namida [当前项与全局][a-ct-82-119]按当前项取覆盖，与默认值合成。[单项修改和清除][a-audio-296-393]允许单独恢复速度、音高等 | 修改一项只保存一项。当前录音有独立值时，在曲名旁显示可点标记 |
| 生效说明 | Namida [声音路径][a-path-45-116]和[采样率变化][a-path-250-325]按处理步骤展示变化。Litz 已有[音频格式和定位信息][l-service-418-435] | 在现有详情中扩展，用“检测到、设置为、实际生效、无法确认”区分证据层级 |

[官方声音控制](https://docs.namida.app/features/playback/#sound-control)还包含保存整组声音预设、强制忽略单曲修改和快速调用。**一条 EQ 曲线**只管均衡与前级等校正参数，**整组声音预设**可能还带倍速、音高和跳过静音。导入一副耳机的曲线，不应意外让下一首歌加速。

## 从“会调”到“敢调”

**第一屏建议**　上方写“输出　书桌耳机　更换”，下一行写“均衡　轻微修正 · 来自这副耳机”，再写“本曲　音量 −2 dB · 其他继承”。提供“按住听原声”或显式旁路开关、恢复和保存。先让人听出差别，再按需打开曲线。

**第二屏建议**　曲线、频段列表和数值输入编辑同一份草稿。[频率坐标和拖点][a-eq-193-339]用对数横轴给低频足够的操作空间，[频段属性][a-eq-1414-1524]按滤波类型显示频率、增益、Q 值、斜率或声道。频率决定改哪里，增益决定增减多少，Q 值通常影响范围宽窄。别把不适用的参数也塞给用户。

**听感与余量**　[自动前级][a-eq-775-832]体现的是给提升频段留出余量。多个频段叠加可能使组合曲线的峰值高于单个滑块。预览应同时呈现合成响应、前级和可用的削峰保护。响一些容易被听成更好，A/B 试听应尽量匹配音量，不能只比较两根曲线。

### A　耳机与输出

- [ ] **E01 · P0** 分开显示当前真实输出、用户期望输出和当前生效预设。系统不提供可靠设备身份时，显示“跟随系统”或设备类型，不按相似名称猜曲线。
- [ ] **E02 · P0** 拿两副同名蓝牙耳机先后连接，验证能否区分。身份不稳定时先让用户选，支持“仅本次、记住这台设备、取消关联”。设备标识只留本机。
- [ ] **E03 · P0** 从耳机 A 换 B、拔线到扬声器、再连 A，分别验证绑定和无绑定两种状态。无绑定时回到默认，断开后不得把耳机增益留给扬声器或自行复播。
- [ ] **E04 · P1** 预设改名、删除和复制时显示影响的设备数。用稳定标识保住关联，删除后给默认值与撤销，不能悄悄套用后来同名的预设。
- [ ] **E05 · P1** 输出路径依次展示文件或流、解码、处理、系统路由和可确认的设备信息。未知蓝牙编解码、混音器或 DAC 状态明确留空。仅凭 FLAC 标记不能宣布位完美输出。

### B　均衡器

- [ ] **E06 · P1** 起步只显示关闭、平直、我的预设、导入和试听。平直仍可能存在其他效果，旁路需标出究竟关闭 EQ 还是关闭全部处理。
- [ ] **E07 · P1** 提供粗调和精调。拖频点时同步显示 Hz、dB 和 Q，可以直接输入。列表模式支持逐个禁用、重置、删除和撤销，不要求用户只能画曲线。
- [ ] **E08 · P1** 显示总响应和被选频段的独立影响。密集节点提供放大或列表选中方式，手指移开后仍能读数。显示频率上限和声道能力以实际处理链为准。
- [ ] **E09 · P1** 预览正增益时显示使用的自动前级和手动覆盖。用有已知峰值的合成音频测输出峰值、削波和切换瞬态。没有实际限幅能力时不显示保护已开启。
- [ ] **E10 · P1** 对照[Namida 的导入入口][a-eq-1077-1158]和[NeriPlayer 的文本解析][n-autoeqimport-34-100]，分别识别参数式与图示式输入。预览前级、有效频段、停用项和不支持的类型，未确认前不写入。
- [ ] **E11 · P1** 用空文件、超长内容、非法数字、超出范围、未知类型和部分可用的 AutoEQ / Equalizer APO 文件测试。拒绝无效配置，保留上一次能播放的设置，避免悄悄丢掉若干频段。
- [ ] **E12 · P1** 试听只改当前会话。切歌、断开设备或取消时回到原状态。保存时明确选择“新建、覆盖、绑定当前设备”，覆盖前显示受影响范围。
- [ ] **E13 · P2** 左右声道独立、搁架和高低通滤波等功能先核对实际支持。高级功能展开前先展示用途与回退办法。设备选择与导入曲线不等于对耳机做过实测校准。

## 单曲设置应该放在哪

[Namida 单曲资料][a-ui-dialogs-track-info-dialog-219-402]将文件信息、听歌记录、书签和标签放在可追溯的详情里。[高级文件操作][a-ui-dialogs-track-advanced-dialog-446-490]另有入口。[NeriPlayer 的编辑界面][n-nowplayingsongeditsheet-131-174]同时考虑封面和多种歌词。Litz 适合在现有歌名详情中保留以下分组，避免让听歌时的调节直接改原文件。

| 入口 | 字段与动作 | 归属和恢复 |
| --- | --- | --- |
| 本次播放 | 播放位置、播完停止、临时倍速、试听、下一首 | 当前会话或本次入队，结束后清除 |
| 这条录音 | 倍速、音高、相对音量、跳静音、选用的声音预设、书签、循环段 | 绑定已确认的录音，可逐项清除 |
| 歌词 | 手选副本、主词、翻译、音译、校准、纯音乐 | 复用[现有按录音保存](../../music.md#歌词跟唱与双语)，保留校准和恢复查词 |
| 资料 | 标题、歌手、专辑、专辑艺人、年份、碟号、曲序、封面、锁定和修订 | 沿用资料层，预览后修改，可按批撤销 |
| 来源和文件 | 手机、飞牛、在线、对应版本、离线大小、真实编码、定位能力 | 仅展示有依据的属性，更换版本和清理离线需独立确认 |
| 当前设备 | 已选输出、校正预设、设备关联 | 本机管理，不能随一首歌传到另一台手机 |

**Litz 建议的优先规则**　先确认输出能否处理该效果。对同一字段，临时试听优先，其次为本录音的明确覆盖，再看适用的设备预设，最后取全局默认。设备预设只提供它负责的字段。第一版让单曲 EQ 和设备 EQ 二选一并说明替代关系，避免两条曲线意外相加。这是给 Litz 的独立设计，Namida 的设备应用方式见上表。

| 事件 | 全局速度 1.0、默认平直，耳机 A 有专用 EQ，录音 X 只改为 0.9 倍 | 预期 |
| --- | --- | --- |
| 先播 X，再播 Y | 设备不变 | X 用 0.9，Y 用 1.0，均用耳机 A 的曲线 |
| X 换到无绑定扬声器 | 路由已确认 | X 仍为 0.9，EQ 回到平直，暂停状态不变 |
| 给 X 单独选“人声” | 再接 A | 展示“本曲已替代设备 EQ”，清除单曲 EQ 后立刻显示耳机 A |
| 删除 X 的速度修改 | 再把全局改到 1.1 | X 也变为 1.1，证明恢复的是继承关系 |
| X 的现场版、同名翻唱或另一账号出现 | 只凭歌名相同 | 均不带走原 X 的修改。A₁ 与 A₂ 属同一录音时可共享设置 |

### C　逐项继承、保存与核验

- [ ] **E14 · P0** 编辑前显示“全局、本录音、仅试听”，每项旁边写清当前值从哪里来。试改时若切歌，草稿不得跟着转写下一首。
- [ ] **E15 · P0** 原版、现场版、同名翻唱、同一录音的两次入队分别做一次修改。验证录音标识、入队编号、文件来源和设备关联没有混用。
- [ ] **E16 · P1** 支持速度和音高独立调节、联动预览与一键复位。歌词、定时、统计和续播按正确的媒体时间或经过时间工作。跳静音时不计入跳过的听歌时长。
- [ ] **E17 · P1** “恢复本项、清除本曲设置、暂时忽略全部单曲修改”分开。暂时忽略后再开，原值仍在。[命名预设][a-preset-172-216]的应用目标在确认时再显示一次。
- [ ] **E18 · P1** 区分录音增益、均衡器前级、响度归一和系统音量。优先读取有效 ReplayGain 标签，整张专辑与随机混播可选择不同策略。无数据时显示未应用。
- [ ] **E19 · P1** 备份前明确列出是否包含单曲设置与自建预设。换手机只预览可匹配项，跳过不确定版本，设备关联和试听状态留在原设备。
- [ ] **E20 · P2** 对比[无缝、淡入淡出、跳静音和交叉淡化](https://docs.namida.app/settings/3-playback-settings/)。现场连续曲、古典乐章、普通单曲与有声书分开测。重叠不能吞掉首尾台词，冲突项写清哪一个生效。
- [ ] **E21 · P2** 给练习、夜间和有声书准备可编辑的整组预设。先列覆盖字段，避免只想调倍速却把设备 EQ 或播放历史一起改掉。

## 技术上先验证哪一条路

Android 的[系统均衡器](https://developer.android.com/reference/android/media/audiofx/Equalizer)能查询频段数量、中心频率与增益范围，先验证能满足哪些设备。自定义参数式处理需要另测 [Media3 的 PCM 处理链](https://developer.android.com/reference/androidx/media3/exoplayer/audio/DefaultAudioSink.Builder)，尤其要确认硬件卸载、直通与浮点输出时是否绕过效果。界面只有在处理链真正生效时才显示“已应用”。首次原型优先做旁路、回退与路由变化测试，再开放导入和精调。

[回到总表](README.md) · 下一篇 [外观与设置](05-appearance.md)

[l-play-334-341]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt#L334-L341
[l-strip-127-134]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicWindow.kt#L127-L134
[a-ae-16-43]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/settings.equalizer.dart#L16-L43
[a-ao-231-280]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/audio_output_controller.dart#L231-L280
[n-audioeffectsmodels-139-181]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/model/src/main/java/moe/ouom/neriplayer/data/model/playback/effects/AudioEffectsModels.kt#L139-L181
[n-audioeffectsowner-70-92]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/runtime/src/main/java/moe/ouom/neriplayer/core/player/audio/effects/AudioEffectsOwner.kt#L70-L92
[a-ct-82-119]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/class/player_config_target.dart#L82-L119
[a-audio-296-393]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.dart#L296-L393
[a-path-45-116]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.signal_path.dart#L45-L116
[a-path-250-325]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.signal_path.dart#L250-L325
[l-service-418-435]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicPlayback.kt#L418-L435
[a-eq-193-339]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.parametric.dart#L193-L339
[a-eq-1414-1524]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.parametric.dart#L1414-L1524
[a-eq-775-832]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.parametric.dart#L775-L832
[a-eq-1077-1158]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.parametric.dart#L1077-L1158
[n-autoeqimport-34-100]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/model/src/main/java/moe/ouom/neriplayer/data/model/playback/effects/AutoEqImport.kt#L34-L100
[a-ui-dialogs-track-info-dialog-219-402]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/dialogs/track_info_dialog.dart#L219-L402
[a-ui-dialogs-track-advanced-dialog-446-490]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/dialogs/track_advanced_dialog.dart#L446-L490
[n-nowplayingsongeditsheet-131-174]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/nowplaying/edit/NowPlayingSongEditSheet.kt#L131-L174
[a-preset-172-216]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/sound_control_page.presets.dart#L172-L216
