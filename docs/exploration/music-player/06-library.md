# 06　文件夹怎样好找，索引怎样让人放心

[探索提案](../README.md) · [三方比较与清单](README.md) · 上一篇 [外观与设置](05-appearance.md) · 下一篇 [服务器与离线](07-servers.md)

**从一首歌回到它所在的地方。** 手机和家庭曲库都有一个 Live，里面也各有一个 CD1。用户真正想问的是“这是哪个来源的哪一场”“点播放会包含下面两张碟吗”“为什么昨天的歌今天不见了”。文件夹视图和索引报告要能一起回答。

## 文件夹、专辑与歌单分开

| 用户想做的事 | 应使用的组织方式 | 不能丢掉的上下文 |
| --- | --- | --- |
| 按原来放文件的习惯找歌 | 授权根、父目录、直接子目录和本层歌曲 | 来源、同名上级、目录的位置 |
| 找一张完整发行版 | 专辑标识、专辑艺人、年份、碟号和曲序 | 同名不同版、合辑、封面修订 |
| 整理几天通勤想听的歌 | 用户歌单及每次加入的序号 | 自定义顺序、合法的重复歌曲 |
| 现在想接着听 | 待播条目与已保存的实际顺序 | 当前这一次出现、暂停位置、随机状态 |

**Namida**　[目录树与进出][a-folder-55-197]区分本层和递归查询，可跳过单一路径，返回时恢复原位置。[文件夹页][a-folders-327-441]提供排序、搜索、上级提示和默认位置，[跳转标记][a-folders-193-295]会引导人找到从歌曲跳回来的那一行。[文件夹行][a-ft-23-60]知道这次拿到的曲目是否包含下层。

**NeriPlayer**　[目录读取][n-localaudioimportscanner-32-103]能处理文件夹授权与媒体库读取，[扫描预览][n-localplaylistdetailscanpreview-145-261]允许筛查已有项和重复资料。对 Litz 来说，保留“确认前看差异”很有价值。

**Litz**　[本机遍历][l-phone-174-251]已逐层读取授权目录，记录当前目录名和标识，处理同名歌词，分批入库。[分类索引][l-catalog-129-154]将曲目平铺为文件夹分组，缺文件夹的 NAS 条目会回退为来源组。[持久化][l-data-listeninglibrary-173-194]已有目录与歌曲的记录。要增加层级，扫描时应保留父子关系，不能只把同名标签拆成路径。

### A　先把路径说清楚

示例以虚构资料说明。根目录下面的“本层”只含直接文件，“含子层”沿可读子目录计数，每个文件身份只计一次。

| 看到的位置 | 本层 | 含子层 | 建议显示 |
| --- | --- | --- | --- |
| 手机 · 演出 / Live | 1 | 4 | 返场录音 1 首，另有 CD1 两首、CD2 一首 |
| 手机 · 演出 / Live / CD1 | 2 | 2 | 顶部“手机 › 演出 › Live › CD1”，可返回 Live |
| 书房 NAS · 收藏 / Live / CD1 | 2 | 2 | 独立的根与来源，不能和手机的 CD1 混成一组 |
| 飞牛只提供专辑和曲号 | 未知 | 未知 | 按专辑浏览并提示“未提供目录”，不生成看似真实的文件路径 |

- [ ] **F01 · P0** 扫描时记录来源、授权根、稳定目录标识、父标识和显示名称。测试重名、改名、包含特殊字符的文档标识和多个存储提供者。不能假设所有文档标识都能用斜杠拆开。
- [ ] **F02 · P0** 支持“常用文件夹平铺”和“按目录逐层进入”。两种视图看的是同一批数据。切换前后保留来源范围，平铺重名行补父目录。
- [ ] **F03 · P0** 顶部显示可点的路径。进入子层再返回时回到刚才那一行，连续返回依次退出目录和页面。授权根之外不可继续向上浏览。
- [ ] **F04 · P0** 本层和含子层分别计数。播放、加入待播、另存歌单、保存离线前明确本次范围与实际数量，空目录有子层时仍可进入。
- [ ] **F05 · P1** 仅当中间层没有直接歌曲且只有一个可见子目录时可跳过。仍能展开完整路径，返回时越过同一段。关闭选项后原目录随时可见。
- [ ] **F06 · P1** 从正在播放的歌点“在文件夹中显示”，进入真实来源并定位高亮。来自旧索引或已移动的文件进入重连流程，返回保留播放位置和原列表。
- [ ] **F07 · P1** 目录内分别做本层搜索和含子层搜索。排序可选文件名自然顺序、碟号与曲序、最近加入，用 1、2、10 和 CD1、CD2 检查排序。
- [ ] **F08 · P1** 允许把常用目录设为启动位置和设置独立排序。记住上次浏览的可见项，目录消失时退到最近可访问上层，并给出重连入口。
- [ ] **F09 · P1** 封面优先显示个人指定图，再考虑可读的目录图、代表性专辑或合成占位。授权不覆盖图片时保持占位。快速甩动时不提前下载整库缩略图。

## 索引器怎样做到“快”和“可解释”

Namida 的[启动与刷新][a-ix-249-377]会区分启动补扫与完整重建，启动路径可跳过删除，并在过滤后计算实际新增。[已排除条目][a-ixs-1052-1070]和[过滤记录][a-ix-1165-1225]使用户有地方查“少了什么”。[重复候选][a-ixd-116-188]会考虑标题、艺人、时长和可用的录音编号，该段逻辑跳过网络曲目。[缺失候选][a-missing-61-146]使用文件大小、时长和名称等线索，不能据此认定音频内容完全相同。

Litz 的[扫描循环][l-phone-188-250]当前约每 32 首刷新一批，受访问条目上限和[曲目数量限制][l-data-queuetimeline-14-25]约束。本地扫描能逐批落库，飞牛整库收录已有[预览再确认](../../music.md#把飞牛目录带入手机曲库)。合并思路是共用扫描结果这张表，两种来源保留自己的提交方式。

| 阶段 | 先给什么反馈 | 允许做的决定 |
| --- | --- | --- |
| 选范围 | 已授权根、排除项、预计是否访问网络 | 用户确认扫描哪些来源，先展示上次成功结果 |
| 枚举 | 已发现多少文件、正在检查哪个来源，未知总量就不写假百分比 | 取消、暂停、跳过不可读来源 |
| 提取 | 先读可播放性与基础标签，再按需补图、歌词、波形 | 已出现的条目可先播放，损坏文件单独记原因 |
| 比较 | 新增、变化、未变、被过滤、候选重复、读取失败 | 提供差异样例，冲突交给用户选 |
| 提交 | 已入库数、未完成范围、最后一次完整成功时间 | 仅完整读取的范围允许提出缺失候选，批量影响先预览 |
| 修复 | 定位旧条目、候选来源、差异和受影响的歌单 | 确认关联、保持缺失、撤销，原文件保持只读 |

### B　可执行的索引清单

- [ ] **I01 · P0** 区分刷新、重新读标签、完整重建和仅重试失败项。打开应用优先显示旧索引，启动时无法访问的根目录只标为暂不可用。
- [ ] **I02 · P0** 明确展示选中根、嵌套授权和排除目录。父目录与子目录重复授权时，同一个文件只收录一次，仍保留每条访问来源。
- [ ] **I03 · P0** 本地按批报告真实已入库数。点取消后交代已提交几批、未扫哪些位置，取消不能把剩余部分当作删除。远程预览取消保持原库。
- [ ] **I04 · P0** 扫描碰到数量上限、分页缺失、授权过期、U 盘拔出或服务超时，标记范围不完整。不得按这次缺席清除歌单、喜欢、校准或锁定资料。
- [ ] **I05 · P0** 可选最小时长、最小文件大小、扩展名排除和 .nomedia 规则，先展示会排除多少首。短曲、过场和未知时长可设例外，修改规则后可恢复。
- [ ] **I06 · P0** 提供“为什么没找到”入口。按权限、排除策略、格式、损坏、同一文件重复访问、疑似另一份录音分别看原始理由和处理方式。
- [ ] **I07 · P1** 对比上次成功记录，只补新文件和确有变化的资料。文件大小、修改时间缺失或不可靠时允许手动复检，重建失败保留可用的旧索引。
- [ ] **I08 · P1** 基本标签先返回，[封面请求合并][a-controller-indexer-artwork-extract-strategies-3-32]和[Litz 按需取图][l-phone-87-109]可作为对照。按来源、专辑和封面修订复用结果，文件改变后只更新对应缓存。
- [ ] **I09 · P1** 拆分艺人、流派与 feat. 时预览将得到的组，支持例外名称。改显示分隔符不触发重新扫描。浏览标签不得覆盖已锁字段。
- [ ] **I10 · P1** 对照[专辑身份字段][a-class-album-identifier-wrapper-3-25]，把专辑艺人、发行年份和可用发行编号作为区分线索。合辑、多碟、同名专辑、重制版四类分别验收。
- [ ] **I11 · P1** 区分三种“重复”。同一文件的多条访问路径可合并索引，同一录音的不同码率保留可选版本，歌单或队列重复加入全部保留。相同歌名与近似时长不足以自动删项。
- [ ] **I12 · P1** 移动文件后优先找已知稳定标识，再列大小、时长、名字、发行和版本差异。多解时只建议。确认后修复歌单、喜欢、书签、校准和资料修订，错误关联可撤销。
- [ ] **I13 · P1** 同一曲库经两条线路重复返回时，先核对账号与已确认同库关系。标识相同但录音不同要保留冲突，不能为了去重而切错歌。
- [ ] **I14 · P1** 用短歌、同名现场版、损坏文件、只含歌词目录、双根重复授权和中途取消做回归。核对三次连续刷新不会多出条目、重置人工修订或重复触发网络补全。
- [ ] **I15 · P2** 评估按条件生成歌单。先提供“缺封面、最近入库、仍未听完、待重连”四个本地筛选，显示命中原因。关闭听歌记录时隐藏依赖记录的筛选，避免伪造“从未听过”。

## 一份能对账的扫描报告

**虚构验收样例**　范围内发现 120 个音频候选，90 个未变、12 个新增、4 个修改、7 个被规则过滤、3 个重复访问、4 个读取失败，合计 120。另有上次的 2 个条目未找到。它们属于旧索引，不加进 120。若另一个根失联，把该根的旧条目单列“未检查”，不能算作缺失。

用户点“7 个被过滤”应能看到具体规则，点“4 个失败”只重试这 4 个。更细的入口可对照 [Namida 索引器设置](https://docs.namida.app/settings/2-indexer-settings/)和[原提案的资料修订约定](collection.md#补资料时保护原件)。

[回到总表](README.md) · 下一篇 [服务器与离线](07-servers.md)

[a-folder-55-197]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/folders_controller.dart#L55-L197
[a-folders-327-441]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/folders_page.dart#L327-L441
[a-folders-193-295]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/pages/folders_page.dart#L193-L295
[a-ft-23-60]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/library/folder_tile.dart#L23-L60
[n-localaudioimportscanner-32-103]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/local/src/main/java/moe/ouom/neriplayer/data/local/audioimport/LocalAudioImportScanner.kt#L32-L103
[n-localplaylistdetailscanpreview-145-261]: https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/app/src/main/java/moe/ouom/neriplayer/ui/screen/playlist/LocalPlaylistDetailScanPreview.kt#L145-L261
[l-phone-174-251]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/PhoneAudio.kt#L174-L251
[l-catalog-129-154]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/MusicCatalog.kt#L129-L154
[l-data-listeninglibrary-173-194]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/ListeningLibrary.kt#L173-L194
[a-ix-249-377]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/indexer_controller.dart#L249-L377
[a-ixs-1052-1070]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/ui/widgets/settings/indexer_settings.dart#L1052-L1070
[a-ix-1165-1225]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/indexer_controller.dart#L1165-L1225
[a-ixd-116-188]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/indexer_duplicate_files.dart#L116-L188
[a-missing-61-146]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/class/missing_track_matcher.dart#L61-L146
[l-phone-188-250]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/PhoneAudio.kt#L188-L250
[l-data-queuetimeline-14-25]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/QueueTimeline.kt#L14-L25
[a-controller-indexer-artwork-extract-strategies-3-32]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/controller/indexer_artwork_extract_strategies.dart#L3-L32
[l-phone-87-109]: https://github.com/Tangzishun-Li/Litz-app/blob/ccaeed32a200d4f9219462f12f2d61102aad16a1/app/src/main/java/site/litzs/pulse/data/PhoneAudio.kt#L87-L109
[a-class-album-identifier-wrapper-3-25]: https://github.com/namidaco/namida/blob/15ec3666193b9a3a713f3fab8036e9cfeb6f9bb5/lib/class/album_identifier_wrapper.dart#L3-L25
