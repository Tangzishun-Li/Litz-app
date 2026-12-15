# 05　外观、专辑、迷你播放器与设置

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [耳机与单曲设置](04-sound.md) · 下一篇 [文件夹与索引](06-library.md)

**把注意力放在正确的地方。** 展开时背景退后，封面成为焦点。拖进度时，最醒目的是手指附近的时间。读歌词时，最醒目的是正在唱的那一句。三处都能发光，三个地方同时发光就很难判断该看哪里。

## 五种容易混在一起的效果

| 外观属性 | Namida 中的依据 | 为什么有用 | 给 Litz 的起始选择 |
| --- | --- | --- | --- |
| 模糊 | [小卡片的背景来源][a-art-494-529]与[播放器背景][a-custom-441-456]分开 | 卡片下的细碎纹理弱化，字和时间更清楚 | 保留原有浅底，先加局部遮罩。模糊作为可选效果，文字保持清晰 |
| 发光 | [图像的柔和投影][a-blur-331-391]和[暂停时的弱化][a-mt-1512-1566] | 把主体从背景分离，还能暗示播放状态 | 播放时少量同色光，暂停后变弱。海绿色暂停键与文字仍独立可辨 |
| 视差 | [底层缩放][a-ui-pages-main-page-1571-1624]与[横滑图文位移][a-mp-1690-1728] | 纵向展开表达前后层次，横向滑动表达正在换歌 | 优先只试纵向。取消手势时背景同步复位，正文阅读中关闭额外运动 |
| 圆角倍数 | [圆角与字号入口][a-custom-97-126]和[展开中的封面][a-mt-1035-1064] | 同一风格能覆盖大小不同的组件，过渡时边缘连贯 | 给唱片套、封面、行和小标签分配基础圆角，再用一个系数调整，圆形图标不变 |
| 字体缩放 | [全局设置与专辑行高][a-setting-130-147]、[歌词不同场景][a-setting-548-555]和[应用整体缩放][a-core-ui-scale-10-25]是不同控制项 | “多放几行”和“看清歌词”是不同要求 | 先尊重系统字号，再给播放信息与歌词分别调节，密度另控 |

### 一次换封面发生什么

Litz 已在[唱片封面加载][l-play-143-155]后取色，[现有绘制与手势][l-motion-74-146]可沿用。Namida [复用同一张小图][a-blur-1-20]、[随解码图维护缓存][a-blur-198-219]，NeriPlayer [把离线限制和效果参数放进图像请求][n-nowplayingblurimagerequests-11-65]。这解释了为何要把**封面变化**和**每帧运动**分开处理。

建议顺序为“本地底色立即显示 → 已有封面优先 → 缩小图估色并生成背景 → 确认还是这张图 → 背景渐变至新色”。横滑时只动已有图层。动效不能派发新下载、重复读标签或触发整页重新排版。

### A　视觉层次清单

- [ ] **V01 · P0** 用全白、全黑、低饱和、霓虹、纵版、无图六种封面试同一首歌。歌名、时间、播放、喜欢和失败操作都可读，不能靠封面刚好够暗。
- [ ] **V02 · P0** 切歌时封面和底色绑定同一版本。慢图晚到、封面修订、切账号和关闭联网封面后，旧图颜色不回灌。无图用 Litz 原有唱片。
- [ ] **V03 · P0** 减少动态效果开关一次关闭持续缩放、视差和粒子，保留暂停标记、手柄落点、进度与选中态。暂停、后台、遮挡或阅读时停止不必要的绘制。
- [ ] **V04 · P1** 局部模糊与全屏背景分开控制。复用低分辨率背景，首张图未就绪时用固定底色。切换模糊后检查歌词边缘没有糊、封面没有二次下载。
- [ ] **V05 · P1** 封面发光与边缘呼吸分开。常规界面只开弱投影，跟唱时降低亮度。关闭发光后主控和选中项仍有轮廓。
- [ ] **V06 · P1** 视差只随展开进度变化。拖一半、反向、系统返回取消后底页大小和点击目标一致。横滑时相邻封面不穿插，标题不叠字。
- [ ] **V07 · P1** 圆角预览同时放大封面、专辑行、缩略图、进度柱。试小、标准、大三档，分别限制极值，窄柱不消失，小图不把角落的年份切掉。
- [ ] **V08 · P1** 固定主题、按封面取色、跟随系统三种来源讲清优先级。原图小字难读时优先改善背景与文字对比，不修改用户收藏的封面。
- [ ] **V09 · P2** 把按钮按压水波、波形落点回弹、随音频强弱变化的封面和持续频谱列成四项。前两项确认操作，后两项营造氛围。无真实幅度数据时不假装识别了节拍。

## 专辑和曲目列表的密度

[Namida 专辑卡][a-ui-widgets-library-album-card-56-125]与[专辑设置][a-custom-178-232]把“封面什么比例、卡片多高、要不要日期、点了哪里开始放”拆成不同选择。[单曲行设置][a-custom-245-402]允许单独设置行高、显示字段、分隔和滑动动作。Litz 已有[专辑墙](../../screens/albums.png)、[网格入口][l-library-235-272]和[碟号曲序][l-catalog-138-154]，适合在同一个入口预览。

| 场景 | 优先信息 | 次要或可隐藏信息 |
| --- | --- | --- |
| 找熟悉的专辑 | 封面、专辑名、专辑艺人 | 年份、首发或重制、离线标记 |
| 逐张整理同名专辑 | 专辑、发行年份、版本、来源 | 多碟标识、缺封面、待校对 |
| 单手选歌 | 歌名、歌手、时长、下一首 | 收藏、来源、版本标记 |
| 查音源 | 版本、来源、是否离线、编码 | 码率、采样率、碟号、文件名 |

- [ ] **V10 · P1** 网格、列表和可选原比例展示共享同一份专辑顺序。切换模式时以专辑标识找回位置。原比例图先占位，异步加载后避免整列跳动。
- [ ] **V11 · P1** 歌单和专辑保留“点封面进入、点播放开始”。测试图上叠加年份、离线、已选三种状态，优先级明确，不能挤占播放入口。
- [ ] **V12 · P1** 提供紧凑、常规、详细三种曲目行样例，允许自选第三行或关闭。曲序在专辑内有意义，在待播中显示出场序号，二者不可互换。
- [ ] **V13 · P1** 歌手显示分隔符只改变排版。测试中英文混排、合唱者、带斜线的乐队名和超长标题，切换样式后歌手分组、搜索与资料值保持原样。
- [ ] **V14 · P1** 曲库行左右滑可选“下一首、加入歌单、查看资料、无动作”。在队列重排和多选状态禁用冲突滑动。清理离线和删除原文件不能成为默认滑动结果。

## 给经常调的人一条近路

[播放器专属设置][a-custom-413-581]将底栏、展开和歌词的封面律动强度分开，还提供背景、手势、波形密度、音频信息和艺人与标题顺序。[设置搜索][a-ssearch-170-240]保留父级位置和修改状态，[已修改与复位][a-changed-161-211]能直接找回刚改的东西。这比只罗列可配置项更值得借鉴。

| 建议设置分组 | 优先显示 | 再展开的内容 |
| --- | --- | --- |
| 外观与字级 | 跟随主题、封面取色、字体、减少动态 | 背景明暗、模糊、发光、圆角倍数、视差 |
| 播放栏与封面 | 信息顺序、按钮、点击和上滑后的去向 | 长按、双击、横滑、不同状态的律动强度 |
| 时间与波形 | 直线或真实波形、已播与剩余 | 柱密度、时间差、触感、章节和书签 |
| 专辑和歌曲 | 方图或原比例、密度、显示曲序 | 角标、缩略图、第三行、滑动动作 |
| 声音与耳机 | 输出、总开关、生效预设 | 导入、参数式 EQ、当前项覆盖、音频路径 |
| 曲库与服务器 | 授权根、扫描报告、连接状态 | 排除、缺失重连、离线空间、网络偏好 |

- [ ] **V15 · P0** 预览同一首歌在底栏、全屏、歌词、队列和紧凑模式的效果。设置页不接管播放，不因预览修改当前歌、音量或网络选择。
- [ ] **V16 · P1** 迷你栏单独设置艺术家在前、显示时间、音频信息和队列按钮。按钮装不下时先隐藏次要字段，保留暂停。对照[NeriPlayer 的空间取舍][n-neriminiplayer-124-164]。
- [ ] **V17 · P1** “单击、双击、长按”分别注明是曲库缩略图还是播放器大封面。出现重复绑定时先预览冲突，提供“恢复此区域手势”。下划清空队列不作为默认动作。
- [ ] **V18 · P1** 支持从播放器直接进入该区域的设置，退出回到原面板。搜索“弧度、圆角、耳机、均衡器、波纹、进度条”能落到对应项目并显示完整路径。
- [ ] **V19 · P1** “我改过的”列出原值、当前值和作用范围。单项复位只影响该项，整组恢复给出变更预览。复位外观不得清除声音预设、歌词校准或曲库。
- [ ] **V20 · P1** 系统字体放到 1.3 倍及 2 倍，验证中文标题、英文长歌名、时钟与触摸目标。按 [Android 交互尺寸建议](https://developer.android.com/develop/ui/compose/accessibility/api-defaults)保留至少 48 dp 的可触区域，检查相邻图标的热区不重叠。
- [ ] **V21 · P2** 强度分“收起、展开、歌词”三处。默认收起安静、展开轻微、读词更弱。保存为显示组合后可预览再覆盖，不能将设备标识、账号或访问地址写进外观方案。

**先试两种组合**　“安静”保留原色、直线和静态封面。“跟随封面”启用色调、弱投影和有数据时的波形。用同一条曲目重复开合、读词、切歌，对照误触、文字辨认、最慢几帧与电量代价，再选默认。更多取舍可对照[官方个性化说明](https://docs.namida.app/settings/4-customization-settings/)。

[回到总表](README.md) · 下一篇 [文件夹与索引](06-library.md)

[a-art-494-529]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/artwork.dart#L494-L529
[a-custom-441-456]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/settings/customization_settings.dart#L441-L456
[a-blur-331-391]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/baked_blur.dart#L331-L391
[a-mt-1512-1566]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer.dart#L1512-L1566
[a-ui-pages-main-page-1571-1624]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/main_page.dart#L1571-L1624
[a-mp-1690-1728]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer_base.dart#L1690-L1728
[a-custom-97-126]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/settings/customization_settings.dart#L97-L126
[a-mt-1035-1064]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/packages/miniplayer.dart#L1035-L1064
[a-setting-130-147]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/settings_controller.dart#L130-L147
[a-setting-548-555]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/settings_controller.dart#L548-L555
[a-core-ui-scale-10-25]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/core/ui_scale.dart#L10-L25
[l-play-143-155]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicPlayer.kt#L143-L155
[l-motion-74-146]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/RecordMotion.kt#L74-L146
[a-blur-1-20]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/baked_blur.dart#L1-L20
[a-blur-198-219]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/baked_blur.dart#L198-L219
[n-nowplayingblurimagerequests-11-65]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/playback/visual/NowPlayingBlurImageRequests.kt#L11-L65
[a-ui-widgets-library-album-card-56-125]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/library/album_card.dart#L56-L125
[a-custom-178-232]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/settings/customization_settings.dart#L178-L232
[a-custom-245-402]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/settings/customization_settings.dart#L245-L402
[l-library-235-272]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/ui/MusicLibrary.kt#L235-L272
[l-catalog-138-154]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicCatalog.kt#L138-L154
[a-custom-413-581]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/settings/customization_settings.dart#L413-L581
[a-ssearch-170-240]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/settings_search_controller.dart#L170-L240
[a-changed-161-211]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/settings_search_page.dart#L161-L211
[n-neriminiplayer-124-164]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/component/playback/NeriMiniPlayer.kt#L124-L164
