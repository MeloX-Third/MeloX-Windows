# Android 最新基线 → Windows 全量迁移计划

## 基线与规则

- Android 唯一功能基线：`D:\MeloX-Android` 当前 `main`，提交 `5b60a408`（MeloX 0.7.5+）。相对旧基线 `37e352d` 前进 **170 个提交**，覆盖 254 个文件（+14,290/−3,186）；`70f69074..5b60a408` 仅 README 文档，无功能差异。
- 本基线比原活跃基线 `53244b9` 前进 **428 个提交**（`37e352d` 为 258）；不能把旧矩阵中的 `IMPLEMENTED` 当作对最新源码的验收结论。
- 桌面 UI 另以 `parity/desktop-a41ea0e/MATRIX.md` 锁定的 MeloX Desktop `a41ea0e1e1fa69fb543d827b853fe3aff5420951` 为唯一桌面视觉/交互真源。Android 手机页面不得直接充当 Windows 桌面页面模板；业务、模型、持久化及服务可以复用。
- 手机 UI 在桌面完成并回归后，以 Android `5b60a408` 的 Android 页面与交互为真源，独立实施和验收。
- Android 工作区存在用户未提交修改。只读比较提交内容，不覆盖、不暂存、不清理 Android 工作区。
- 原子提交：每完成一个独立功能或修改一个功能，验证后立即本地 commit；计划和文档另行提交，不混入无关功能。不自动 push。
- 本计划按“已实现 / 部分实现 / 缺失 / 平台不适用 / 受外部验收阻塞”逐项登记。代码存在不等于迁移完成；需要测试、桌面生产场景或设备证据的分别验证。

## 已知起点

收藏完整性增量：`07e7e91` 系统歌单 specialType=5 识别/缓存/桌面删除保护已通过库专项与 JAR（2 分 9 秒）；`fc4bac1` like/get 显式游标分页、去重、循环停止和缺失 ids 拒绝，七项协议专项及 JAR 通过（1 分 25 秒）。歌曲详情超过 100 个 ID 的尾部保留与最多三请求挂起补页正在验证；缺歌回填和按服务端数量补缺仍待迁移。

`e573b58` 完成缓存新鲜度与分类键：30 分钟内磁盘缓存跳过自动刷新，缺失缓存继续拉取；首页/探索分类使用 SHA-256，保留旧首页读取兼容。缓存保留、新鲜度、分类 hash 碰撞和首页兼容四项专项及桌面 JAR 通过（3 分 17 秒）。此增量未被前述 631 项完整回归覆盖；系统收藏歌单识别和分页继续实施。

网易库缓存增量：`b4e7540` 已完成收藏快照淘汰保护、歌单独立额度（48 文件/64 MiB）及唯一临时文件/原子写入，缓存保留与旧首页兼容专项三项通过（2 分 4 秒）。30 分钟磁盘新鲜度、缺缓存刷新和 SHA-256 分类键本轮继续验证；收藏 specialType、游标分页和缺歌回填继续保留为待完成。

最新完整回归覆盖至 `585dd55`。`:shared:desktopTest :desktop:desktopTest :desktop:desktopJar` 用时 10 分 10 秒。共享层 679 项通过（含插件 108 项、歌词 66 项），桌面 13 项通过、6 项条件跳过，零失败。桌面 JAR 已生成。真实账号的 401/403/410 重解析、OAuth 刷新和物理网络切换验收仍登记在 `53244b9/COMPLETION_LOG.md`。

前次完整回归覆盖至 `8031044` 的代码。共享 631 项通过，桌面 13 项通过、6 项条件跳过，JAR 构建成功，用时 7 分 28 秒。`cdf571e` 的 1 GiB 暂存预算及幂等释放已纳入。`8031044` 完成同会话公开插件媒体强 ETag/Range 续传，账号媒体及跨重启续传仍待迁移。网易库缓存淘汰/新鲜度、收藏分页与系统歌单识别见对应审计记录。

打包运行时：`f36ba8e` 保留 jlink 的 Java 启动命令；实际分发 app-image 已成功生成，`4c02768` 用产物 runtime/JAR 验证 RX bundle→AppContainer→JVM/V8→Provider 搜索。复现脚本与限制见 `edc829e/app-image-without-wix.gradle` 和证据文档；EXE/MSI 仍受 WiX 下载阻塞，窗口内插件管理、bundle 复用/清理和强 ETag 下载续传继续保留为未完成。

最新完整回归覆盖代码至 `5026908`：共享层 626 项通过、0 跳过；桌面 13 项通过、6 条件跳过；JAR 成功，耗时 3 分 22 秒（`f039354`）。媒体租约 `1b80539`、播放单次重解析 `2f8ec55`、下载单次重解析 `5026908` 已有专项与完整回归证据。新增审计确认推荐行为生产记录及插件强 ETag 续传/1 GiB 暂存预算缺口，详见 `ANDROID_EDC829E_AUDIT.md`；不能将已有重解析或历史清单状态当作这些行为已完成。

最新增量：Windows AppContainer 受限启动器（`9cc247c`）、真实 JVM/V8 与宿主存储 IPC（`6a9b8a6`、`fc90f7e`）、OS 权限探针（`c5cc0bd`）、Provider 工厂（`81c307c`）和原子 RX bundle 部署（`643f3c7`）已完成专项验证。覆盖至 `643f3c7` 的完整回归共享 618 项通过，桌面 13 项通过／6 条件跳过，JAR 成功（证据 `f85dfc1`）。账号调用上下文（`d406f84`）、调用前 OAuth 刷新（`1b02dee`）、生产初始化（`39bcfaf`）和桌面插件管理/账号弹窗（`25fd768`）随后通过相关专项/桌面回归；真实窗口操作与公网 OAuth 仍待验收。当前补启动帧兼容性、媒体账号租约与重解析，继续剩余桌面审计；全量迁移仍未完成。

- Windows 仓库位于 `D:\MeloX-Windows`，工作分支浅克隆，本地已验证代码提交为 `585dd55`，与 Android 历史不共享 Git ancestry。
- 默认电脑布局已改为新安装/无设置时启用；显式存量偏好保持原值。
- 已迁移并通过 `:shared:compileKotlinDesktop`：循环模式持久化/恢复、上一首/下一首 300ms 防抖。
- 上述既有工作区改动是用户工作成果，后续保留。
- Android 最新提交本身修复 AutoMix 状态竞争和系统歌词旧 Job 泄漏；Windows 没有 Android `MediaSessionService`/`systemLyricsJob` 对应实现，需先检查 Windows PCM AutoMix 所有权和歌词加载取消生命周期，再决定等价修复，不能照搬 Android 锁代码。

## 执行阶段

### 动态来源完成条件

按 Android `5b60a408` 锁定以下交付顺序。每个独立功能通过相关测试后提交代码，验证记录另行提交。

1. 补齐插件清单、返回模型和账号、歌单、页面调用的协议。验证来源身份、分页、能力门控及旧包兼容性。
2. 完成 Windows 隔离进程的宿主功能及入口。逐项验证声明式页面与操作、交互登录和临时 Cookie 容器、LAN 授权、本地媒体及歌单成员操作。页面提交的资源身份须归属对应插件，账号或插件实例变化时失效。
3. 用生产播放和下载入口验证受控传输。覆盖匿名和账号授权、拒绝后单次重解析、授权撤销、暂存预算和续传。真实账号的 401/403/410、OAuth 刷新及物理网络切换结果登记在 `53244b9/COMPLETION_LOG.md`。
4. 跑共享层、桌面端及桌面 JAR 回归，核验生产入口和用户侧操作。动态来源闭环后继续每日推荐与桌面阶段，桌面完成并回归后再进入手机 UI。

`f999cda` 在下载重建任务后验证账号归属，保留旧账号的续传记录，并在切回原账号后重新解析媒体。受控 HTTP 夹具验证强 ETag、`Range` 和 `If-Range`，同时检查磁盘任务与续传记录未写入解析 URL 或令牌。OAuth 夹具验证首次 403 后刷新一次，同一私有输入后续打开使用新令牌，退出后拒绝打开。`0d83c9f` 通过 AppContainer 插件和生产 resolver 读取索引 WAV，验证 FFmpeg 从 0 和 250 ms 输出逐字节匹配的 PCM。

D 盘运行于 2026-12-07 通过共享层全量 686 项（167 组，零跳过），桌面 JAR 任务为 `UP-TO-DATE`。同次桌面测试为 14 通过、6 条件跳过、1 失败。截图显示原生点击夹具窗口被浏览器覆盖。实际扬声器输出、现场登录和写操作、NAS、识曲以及用户侧网络切换继续按对应验收项登记。

`f0d9e4c` 接入桌面搜索、首页、探索、库、歌曲和播放器菜单、歌单、专辑、歌手、歌词、队列、导航、播放器页面及服务页的插件入口。Compose 场景指针回放验证专辑入口能加载页面并提交按钮动作，两个调用均携带同一来源的原始专辑 ID。D 盘桌面重跑 15 项通过、6 项条件跳过，JAR 构建成功。原生窗口点击仍待实测。

覆盖至 `1e1962e` 的 D 盘全量命令用时 4 分 28 秒。共享层 687 项通过、零跳过。桌面沿用 15 项通过、6 项条件跳过的结果，JAR 为 `UP-TO-DATE`。歌单夹具经生产 Provider 分页读取重复歌曲，按成员 ID 移动及移除单次出现，验证只读与跨来源写入被拒绝。下载夹具确认 403 后请求刷新并重解析，连续 401 在第二次拒绝后停止，410 重解析时不请求刷新。真实账号和物理网络切换仍登记在 `53244b9/COMPLETION_LOG.md`。

`e3eba1f` 对齐 Android `f95a4d5b`：插件媒体入口除自适应流外，同时拒绝以 200 返回的 HTML、JSON 和 XML 正文，避免把登录页或接口错误当作音频写入下载。D 盘全量命令覆盖该提交，用时 6 分 0 秒；共享层 688 项通过、零跳过，桌面 15 项通过、6 项条件跳过，JAR 成功。

每日推荐增量：`8b1afd5` 对齐 Android `db2220fe`，训练来源改为当前注册表（含用户在聚合搜索中勾选的插件），读取期间来源被停用或替换时丢弃结果，外来音源身份被拒绝；原先只遍历内置音源的训练缺口关闭。`a11c960` 对齐 `ff10ad9c` / `34b150fb`：切到无记录月份时清空选择并显示专用提示，未归档日期不可点；Windows 的替换式移动在目标被占用时会先删除目标，失败后旧记录丢失，现改为显式替换并在失败时写回上一份完整记录。`58539c7` 在桌面首页快捷入口与推荐歌单之间新增「MeloX 为你推荐」条，保持固定 macOS Home 源的分区顺序，并消费 Android 已有的本地推荐结果；点击打开歌曲详情、播放走动态音源队列；设置页打开时触发快速更新。

覆盖至 `58539c7` 的 D 盘全量包含 JAR，共享层 690 项通过、零跳过，桌面 22 项通过、6 项条件跳过，其中 `DesktopHomeLocalRecommendationTest` 用 Compose 场景真实指针验证本地推荐条渲染、双语标签、桥接 ID 不碰撞及点击打开。真实账号下的本地推荐生成、开关/撤回和首页视觉验收仍待补，未列入像素完成。

桌面 UI 回归增量：`416e14e` 用生产 `DailyHistoryStore` 写入生成归档，再由真实 `MeloXDesktopDailyHistory` 指针回放日历、翻月、空月提示、日期预览、歌单往返和返回，14 scenes／10 assertions 通过，归档不含账号数据。`023ac54` 修复启动恢复竞态：恢复 effect 可能先于页签校验 effect 首次执行，校验 lambda 会把新的 `selectedTab`（Local 下的 Settings）与按临时 Home 计算的可用性比较，错误跳到首个页签；现改为在 effect 内计算可用性，并让 controls／restore 的 `current-default` 断言 `settings-root`。覆盖该修复的完整 8 模式桌面回放为 90 scenes／167 assertions，独立 verifier 校验 source geometry、PCM 字节／频谱及 home 配对后 PASSED；共享层 691 项通过、零跳过，桌面 22 项通过、6 项条件跳过，`desktop-desktop.jar` 200,927,979 bytes。首次全量运行中 `DesktopAutoMixIntegrationTest.softwareMuteReachesPcmPromptlyWithBufferedOutput` 等待 30 秒超时，单测与随后全量重跑均通过，继续按偶发项跟踪。

当前增量顺序：首页/排行榜（`54f897d`）、动态音乐库（`8400662`）、集合详情分页（`6de9bad`）、探索（`5be06e0`）与全局插件选择（`ebca6f6`）已完成本轮接线及桌面测试。普通/双解码/分析共用的插件播放私有管道（`9c3593d`）、LAN/DLNA 私有流转发（`8476d2a`）已通过专项，媒体账号租约、重解析及真实服务仍待补。当前推进 IPC 帧（`eab352f`）、独立脚本进程及 Windows 受限启动器，再接安装/账号生产入口。首页推荐池已完成整队列贡献（`e17ec01`）和首页种子（`a5ec929`），手机推荐卡片消费仍未完成；桌面视觉继续遵循独立 Desktop 真源。

### A. 桌面 UI 与桌面体验（最高优先）

1. 以固定 Desktop 真源矩阵和 Windows 最新 Android 基线差分重新盘点桌面页面、弹层、菜单、动画、控件、导航、键盘/鼠标/触屏、字体/图标/玻璃。
2. 独立完成桌面根框架、首页/探索/搜索/音乐库、专辑/歌手/歌曲/歌单详情、账户/消息/共同聆听、设置/关于/引导、播放器/歌词/队列/音频输出/桌面歌词窗口。
3. 按页面补生产入口与状态（loading/empty/error/登录态/分页/返回保持），优先修复不可达或错误路由，再做布局、控件和动态细节。
4. 每批运行相关桌面测试及 capture/reload 场景；能自动化的语义、真实指针、偏好重载、截图均记录。固定源同内容参考图和 Windows 实机输入独立标记。

### B. Android 0.7.5+ 共享业务与桌面平台适配

按依赖顺序审计和迁移：

1. 播放可靠性、provider fallback/质量协商、网络与媒体缓存、会话安全、下载与播放身份。
2. 音乐 Provider/统一收藏/聚合搜索/第三方 resolver/插件协议和隔离运行时；保留 Windows DPAPI、进程隔离、HTTP、文件选择器等安全边界，不能降低安全等级。
3. 歌词来源、自动选择/翻译语言/伴唱/日语 ruby/文件编码/系统歌词对等入口，以及 Windows 可用的桌面歌词呈现。
4. AutoMix/Smart Queue/分析缓存、播放器输出、LAN/DLNA/MiPlay、MCP/CLI、推荐与每日推荐历史、各服务/设置页。
5. 对 Android 专属功能明确分类：无 Windows 等价硬件/API的，记录 `PLATFORM_ADAPTATION_REQUIRED` 或 `NOT_APPLICABLE`，不伪称迁移；如用户可见且有桌面等价能力则实现等价入口。

### C. 桌面 UI 与业务整体验收

- `:shared:desktopTest`、`:desktop:desktopTest`、`:desktop:desktopJar`，再运行针对高风险播放器/provider/插件/歌词/设置的专项回归。
- 验证默认电脑 UI、设置即时切换与重启恢复；桌面路由不落入手机 split/detail 页面。
- 校验发行包资源、FFmpeg/本地音频、偏好独立 JVM 重载、生产页面输入回放。
- 真实账号、Windows 麦克风/扬声器/USB/DLNA 设备、DPI/触屏及固定 Android/桌面参考截图单列阻塞，不以软件仿真冒充。

### D. 手机 UI（桌面阶段关闭后开始）

- 逐页面对照 Android `5b60a408` 的主导航、首页、搜索、探索、音乐库、详情、设置、登录、播放器、歌词、队列和弹窗。
- 复用 Windows 已完成的业务层，手机布局分支独立实现；不可回退或覆盖电脑 UI。
- 对 Android 专属通知、系统歌词、悬浮窗、MediaProjection、前台服务等，只实现 Windows 手机形态可支持的等价物，或明确不适用。
- 每页补状态恢复、真实输入/动画测试、截图；最终运行全套 Windows 构建与回归。

## 验收口径

- 功能迁移：真实生产路径可达；成功/失败/取消/重试/持久化边界有测试；provider/network 逻辑使用真实协议 fixture，不注入伪造生产状态。
- UI 迁移：独立桌面/手机实现，覆盖正常/空/加载/错误/弹层与返回；捕获尺寸、交互和动效差异。没有固定同内容源帧时保持 `PARTIAL`，不宣称像素一致。
- 回归：测试通过；工作区 diff 无格式错误；构建产物可打包。失败及环境限制照实记录。
- 安全：插件/脚本/账号/HTTP/更新迁移不得放宽签名、权限、隔离、超时、大小限制或秘密存储。

## 进度记录

| 阶段/范围 | 状态 | 证据/备注 |
|---|---|---|
| 基线锁定 | DONE | Android `5b60a408`；相对 `37e352d` 170 commits / 254 files；`70f69074..5b60a408` 仅 README；相对 `53244b9` 共 428 commits；旧矩阵只作历史证据 |
| 基线重定差分 | IN_PROGRESS | `37e352d..5b60a408` 的插件媒体域名后缀、词级歌词、共享译文和 AutoMix 速度/EQ 对齐已验证。交互登录、声明式 UI 页面执行、本地媒体与 LAN 授权继续迁移。离线下载统一、乐观定位、字体和歌词视觉继续逐项审计 |
| 默认电脑 UI | DONE | `MeloXSettingsRuntime.kt` 两个缺省读取均为 `true`；显式偏好不覆盖 |
| repeat 持久化 + 切歌防抖 | DONE | `MeloXPlaybackModePreferences.kt`、`PlaybackCommands.kt`；桌面编译成功 |
| 最新提交 AutoMix race / system lyrics job | AUDIT | 先按 Windows PCM/歌词任务模型做生命周期审计，再落等价修复和测试 |
| AutoMix 状态读改写竞争 | IMPLEMENTED | `a812694` 使用 StateFlow 原子更新；10,000 轮 status/handoff 并发回归及完整快照测试通过；不代表所有 PCM 生命周期竞争已关闭 |
| AutoMix 速度/EQ 过渡 | IMPLEMENTED | 对齐 Android `cb2d5199`。Android 在 Media3 Sonic 变速触发 `onFlush` 时保留 EQ 历史，仅在 configure／flush／discontinuity 标记的真实流边界清零；Windows 双解码会话不逐帧调用 `setPlaybackSpeed`，速度由预计算 FFmpeg `atempo` 100 ms 命令斜坡完成，EQ 由每个 revision 的单一 `MeloXPcmMix` 持有，`BassShelf` 系数随包络更新但 `z1/z2` 跨块保留。`bassExchangeUsesAStableEnvelopeThroughSmallSuccessiveBlocks` 以 3528-byte 分块对比整段混合，实测 drift 0.0；真实听感／硬件输出仍待验收 |
| 桌面音量条显示开关 | IMPLEMENTED | `084544e` 对应 Android `c82ac33` / `6b26dc3`；保存/即时状态/桌面完整播放器和底部播放器接线；偏好重载测试及 `:desktop:compileKotlinDesktop` 通过，实际 UI 输入验收待补 |
| 桌面 UI 全量差分 | IN_PROGRESS | 逐页盘点和实现，完成后才进入手机 UI |
| 首页推荐桌面详情 | IMPLEMENTED | `9bf5ce6` 将每日推荐/私人漫游/相似歌曲从手机列表分流至独立桌面 collection，接通播放/随机播放/歌曲菜单；`58539c7` 在同一 Home 消费本地算法推荐，点击/播放入口走动态音源身份；Compose 场景真实指针回放通过。真实账号内容与固定桌面源同帧像素验收待补 |
| 每日推荐历史 | VALIDATED_SCOPE | `0e34d0a` 存储、`7aac795` 桌面入口、`186e593` 月历/账号订阅、`49c45d5` 设置页面入口、`04ab8ee` 背景修复、`7e1630f` 日期预览/打开歌单/返回；`a11c960` 对齐 Android `ff10ad9c`/`34b150fb`：无记录月份清空选择并提示、未归档日期禁用、替换失败保留上一份完整记录（Windows 替换语义夹具）。历史专项及 1280×800 首页入口/月份切换/设置入口/日期预览真实指针回放通过。真实账号记录详情验收及手机阶段尚未完成 |
| 本地推荐候选播放身份 | IMPLEMENTED | `d3bf0de` 保存完整 track 并校验内外身份，避免重载丢失 QQ mediaMid 等播放元数据；两项专项覆盖元数据/音质保留、旧记录兼容、身份不匹配/未知音源/损坏嵌套拒绝；动态 SourceId 仍待迁移 |
| 歌词本地编码 | IMPLEMENTED | `abe2e8f` 有效 UTF-8 优先、非法 UTF-8 回退 GB18030；UTF-8/BOM/GBK/GB18030 中文与扩展字符专项通过 |
| QRC 解压边界 | IMPLEMENTED | `ac179e7` 将 QRC 解压限制为 4 MiB 并关闭 inflater；正常文本/上限/超限 zlib 专项通过，KRC 已有同等大小限制 |
| 歌词翻译语言与补译 | IMPLEMENTED | `26dee80` 按正文/目标语言去重或筛选译文、简繁转换、已完成跨来源候选按时间/文本补译；歌词专项及随后共享层/桌面完整回归和 JAR 均通过。拉丁文字无法可靠区分英/土等语言时保留来源已选译文；不等待慢候选以保持首次展示时序 |
| 每日历史日期预览 | IMPLEMENTED | `7e1630f` 选中日期高亮、月历下歌曲预览、打开歌单及返回；1280×800 隔离归档 fixture 的生产指针回放与截图通过，扩展覆盖无记录日期/今天按钮。证据在 `edc829e/evidence/daily-history`；不替代真实账号验收 |
| 下载歌词时间语义 | IMPLEMENTED | `a6e6d96` 持久化伪时间轴开关及行同步/精确类型，保留旧文件兼容；两项往返专项通过 |
| 音频下载大小限制 | IMPLEMENTED | `d70d261` 对 NetEase/Provider、HTTP 声明长度/实际流量及本地文件 URI 统一限制 512 MiB；下载包专项及 `04c7cf9` 完整回归通过 |
| Provider 下载索引保留 | IMPLEMENTED | `64f4305` 保留未知音源/非对象行/未知字段，显式删除优先；写入锁内取最新记录并原子替换文件，恢复不复活已删除身份。两项 codec 专项通过，Provider 任务持久化及动态 SourceId 仍待迁移 |
| 桌面下载暂停与继续 | PARTIAL | `fdd0ee2` 为 NetEase 下载页增加暂停/继续/取消，继续从头下载并等待旧任务完成临时文件清理；暂停保留歌单关联，取消阻止排队重启。并发时序专项 1 项通过，下载包共 7 项通过，桌面编译及 `04c7cf9` 完整回归通过；其余入口与真实传输输入验收待补 |
| 下载进度显示 | IMPLEMENTED | `a76406d` 对齐 Android `6d1f1847`：共享 `computeDownloadFraction` 及字节/速度/明细格式化；网易下载初次、64 KiB／120 ms 节流及完成前强制发布；Provider 活动进度、聚合速度和清理；插件传输按断点偏移回调。桌面/手机歌曲菜单与下载页显示百分比、明细、2 dp 进度条及暂停/取消/恢复，暂停列表与 Provider 活动列表补齐。下载专项及共享层 696 项通过、桌面 22 通过/6 条件跳过、JAR 成功；完整桌面回放 8 组 90 scenes／167 assertions 通过。真实账号传输、窗口输入和像素验收待补 |
| QRC 回退解压边界 | IMPLEMENTED | `0e56cb6` 补第二条 QRC 解码路径的 4 MiB 解压限制；两项 QRC 专项通过 |
| 最新源码文件清单 | INVENTORIED | `android-edc829e-file-inventory.json` 登记 398 个变更 Kotlin 文件，同名候选不代表语义一致；`ANDROID_EDC829E_AUDIT.md` 记录已核对行为与缺口，其他文件仍 UNREVIEWED |
| 动态音源身份基础类型 | PARTIAL | `70ac17a` 迁移 SourceId 和严格 SourceResourceUri；`fdd6d93` 将 MusicResourceId 接到完整身份，保留内置构造兼容，未知来源旧 API 明确拒绝。完整回归共享层 498 项通过、桌面 10 通过/6 条件跳过、JAR 成功；Provider、持久化及 UI 接线仍在迁移，不能视为插件可用 |
| 存储设置下载控制 | IMPLEMENTED | `69a36ca` 增加暂停/继续/取消和暂停任务展示；暂停专项两项及桌面编译通过，真实传输/指针回放待验收 |
| 动态 Provider 注册与搜索 | PARTIAL | `64ab50f` 注册表生命周期、`33c0a90` 共享动态注册及 SourceId 搜索分发、`c5e059d` 来源选择与聚合白名单持久化、`1d3d5d1` 桌面聚合查询及推荐候选收集校验；完整回归共享层 511 项通过、桌面 10 通过/6 条件跳过、JAR 成功。实际插件加载、动态来源管理控件、播放/下载解析及手机 UI 仍待迁移 |
| 动态来源打包运行时 fixture | IMPLEMENTED | `dafce70` 用生产 `WindowsPluginWorkerBundle`+AppContainer 启动，安装打包 `manifest.json`/`index.js` 归档并经 `PluginManager.install/enable` 触发真实 JVM/V8 搜索；插件专项 34 suites / 98 tests 通过。仅覆盖匿名 search，账号/凭据/受控传输仍未覆盖 |
| 插件清单与协议对齐 5b60a408 | IMPLEMENTED | `1008685` 对齐 `70f69074`：新增 ui/localMedia/playlistWrite/Create/Rename/Delete/RemoveMember/Reorder 能力，`contributions`/`PluginUiContract`、session 认证、LAN cookie/token、`mediaDomainSuffixes`、`albumTrackId`/`isrc`、`isEditable`/`memberIds`、词级歌词与 `localTrack` 结构校验；歌单写入接口与 `PlaylistWriteCapability` 接线。插件专项 34 suites / 98 tests 通过；本地媒体、LAN 和 UI 页面执行仍未迁移 |
| 插件会话凭证与签名请求 | IMPLEMENTED | `47f2ef1` 迁移 session 认证字段与 DPAPI 保存、Cookie 模板、`{{auth}}`/`{{now}}`/`{{var}}` 绑定，md5/sha1/sha256/djb2/AES-128-ECB/URL/JSON 变换，PUT/DELETE 账号写、16 次调用配额、96 KiB 响应、base64 响应、媒体域名后缀 DNS/授权与匿名流；插件专项 35 suites / 106 tests 通过。`3a0b1c3` 桌面管理界面支持 session 字段/Cookie 导入并展示完整权限；`host.auth` 交互登录、登录 cookie jar 和 LAN NAS 授权仍待迁移 |
| 插件词级歌词映射 | IMPLEMENTED | `2282dc2` 将协议 `syllables` 映射为 `LyricSyllable`，按是否有逐字数据设置 `Precise`/`LineSynchronized` 与 `WordSynchronized`，校验每行 512、总计 8000、逐字起点和结束边界、未同步歌词禁止逐字。插件专项 35 suites / 107 tests 通过，桌面逐字视觉验收待补 |
| 插件解析媒体域名 | IMPLEMENTED | `5816a69` 在播放和下载解析入口接受已声明的匿名 HTTPS 媒体域名后缀。账号凭据仍限定在精确授权域名，解析结果禁止自定义 Cookie 请求头。全量回归覆盖插件专项 35 suites / 108 tests，真实账号传输待验收 |
| 插件声明式页面运行 | PARTIAL | `81ce657` 接通插件管理中的扩展、详情和服务入口。生产 Windows AppContainer fixture 验证 `uiPage`、`uiAction`、资源归属和停用门控，生命周期专项验证账号切换后丢弃旧实例返回。插件专项 109 项通过，桌面 13 项通过、6 项条件跳过，JAR 成功。其余页面入口及实际窗口输入待验收 |
| 插件交互登录 | VALIDATED_SCOPE | `43ceeaf` 在隔离进程接通 `host.auth` 和临时 Cookie 容器。验证授权域名及 Cookie 路径、重定向限制、Cookie 过期、非 UI 调用拒绝、无效操作结果拒绝入库、DPAPI 登录及登出、旧实例失效。D 盘构建的插件专项 110 项通过，无失败、错误或跳过。真实服务扫码和窗口输入待验收 |
| 桌面插件歌单操作 | VALIDATED_SCOPE | `678b9af` 接通创建、添加、重命名、删除、单成员移除和排序。分页按成员标识保留重复歌曲，成员标识不完整时禁用成员操作。分页专项 6 项通过；桌面 13 项通过、6 项条件跳过，JAR 构建成功。真实服务的写入和原生窗口操作待验收 |
| NAS 插件授权 | VALIDATED_SCOPE | `dd1a0ff` 接通桌面 NAS 地址授权、撤销和隔离进程的 `host.lan` 会话操作。测试覆盖指定私有 IPv4 源站、托管令牌、禁止重定向、DPAPI 持久化及地址变更时的会话失效。D 盘构建耗时 6 分 6 秒，插件专项 112 项通过，桌面 13 项通过、6 项条件跳过，JAR 构建成功。真实 NAS 设备和原生窗口操作待验收 |
| 插件本地媒体 | VALIDATED_SCOPE | `2d2542c` 接入曲库搜索、歌词、收藏、歌单、专辑、歌手、扫描和识曲宿主操作。`localTrack` 只允许解析当前歌曲的索引 ID，音频由宿主读取。`b064c91` 用 AppContainer 夹具验证 UI 操作触发实际目录扫描，搜索返回新索引的曲目及元数据，随后验证收藏、索引 ID 校验、FFmpeg 解码和跳转，以及停用撤销。扫描和集合分页专项在 D 盘运行，8 项通过且无跳过，用时 1 分 11 秒。实际扬声器输出和识曲待验收 |
| 共享歌词翻译与重叠行 | IMPLEMENTED | `585dd55` 对齐 `ab348115` / `70f69074` 的共享逻辑。逐行及逐声部筛选译文，保留 TTML 声明语言，按 YRC/LRC 原文时间轴对齐网易译文，并按主唱逐字区间计算重叠行高亮。全量回归覆盖歌词专项 16 suites / 66 tests，桌面视觉及 Android 页面验收待补 |
| 动态媒体生产入口 | PARTIAL | `634c025` 下载身份与完整索引；`1df68a6` 动态播放解析、本地下载优先及来源变更拒绝，18 项播放专项通过；`94cfbf5` 桌面列表/收藏/菜单/音质动态身份接线，桌面测试和 JAR 通过；`9349aac` 推荐生产候选白名单；`31e9a3e` 动态歌曲 JSON 解析边界。实际插件运行时/受控传输、歌词身份和其余页面待迁移 |
| Provider 下载任务恢复基础 | PARTIAL | `38910c1` 任务存储、PluginJson/PluginErrors；`bba0598` 生产恢复、手动重试、临时文件提交、HTTP 取消与等待所有者清理；`d40efe5` 桌面任务入口。下载专项 12 项通过，桌面 10 通过/6 条件跳过、JAR 成功。账号系统及受控插件媒体传输仍待完成；Android Provider 下载只提供重试/取消，暂停继续属于独立网易下载路径 |
| 当前回归待查 | OPEN | 最新完整命令覆盖 `a76406d`：共享层 696 项通过、0 跳过，桌面 22 通过/6 条件跳过，`desktop-desktop.jar` 200,964,651 bytes（12:51）。完整桌面回放 8 组 90 scenes／167 assertions 通过；回放夹具现按模式自动播种 onboarding/布局状态以便复跑。`023ac54` 首次全量运行中 `DesktopAutoMixIntegrationTest.softwareMuteReachesPcmPromptlyWithBufferedOutput` 等待 30 秒超时，单测及随后全量重跑均通过；`a76406d` 全量运行未复现，仍按偶发项跟踪 |
| 网络音质策略 | PARTIAL | `15540f9` 按 `edc829e` 默认关闭、保留显式音质、未知网络回退；Windows 使用 INetworkCostManager 首选互联网路由的计费状态映射网络预设。队列入口、5 秒后台监听及设置接线已实现；共享音频/播放专项 104 项通过，桌面 11 通过/6 条件跳过，JAR 成功。回归验证默认值不被覆盖、暂停队列身份和进度保留。真实计费/非计费路由切换及窗口输入验收待完成 |
| 插件包与协议前置 | PARTIAL | `2c0d6e9` SemVer；`fcd9ea6` manifest/有界压缩包/完整性和发布者签名；`379ffa3` IPC 与权限比较；`39e1bd3` 包仓库事务恢复；`87615d8` 共享注册表生命周期与账号撤销顺序，插件专项 15 项通过。生产启动、隔离运行时、诊断、账号与受控媒体传输待接入，独立进程强杀和签名轮换事务验收待完成 |
| 动态歌词与界面更新 | PARTIAL | `5efda2f` SourceId 加载/绑定及 generation 缓存；`02c71b3` 音频/显示身份兼容；`4a078c9` 注册表变化清除旧歌词；`6e75097` 强绑定撤销检查；`e6afe5b` 桌面搜索/逐字预览/绑定与解除、绑定后即时重载；`402e76e` AMLL 预览及绑定。歌词专项和桌面测试/JAR 通过。插件真实运行时、实际窗口输入、真实服务及视觉验收待完成 |
| 插件能力与返回协议 | PARTIAL | `8412162` 认证/下载能力及接口校验；`f2241a4` 全部 22 个方法结构校验；`6b1d8ae` 账号 SourceId；`35589f8` 实际 Provider 统一校验接线、榜单目录与详情 hasMore，插件专项 28 项通过且桌面编译成功。生产隔离运行时、凭据引用与受控传输仍待接通 |
| 插件目录模型 | PARTIAL | `165ab01` 歌曲及相关资源身份与封面来源封装；`4e64fc8` 目录/账号 codec 与分页一致性；`35589f8` Provider 接线、28 项专项与桌面编译通过。封面网络加载、缓存撤销、凭据仓库和隔离进程仍待完成 |
| 插件私有数据与诊断 | PARTIAL | `99fbebf` 按来源/账号隔离的有界键值存储、原子替换和仅宿主字段诊断环，专项 31 项通过；`e035e8a` 管理器诊断读取/清除、损坏提示与卸载清理专项通过。运行时 host call、运行时日志与管理 UI 待完成 |
| 插件宿主调用分派 | PARTIAL | `99b9246` 每次调用独立的 token/ID 去重及配额窗口，接通 HTTP 与账号存储，关闭和撤销拒绝；58 项插件专项与桌面编译通过。进程 IPC、隔离运行时和生产工厂仍待连接 |
| 插件媒体流与下载传输 | PARTIAL | `e6fb2ef` 有界渐进媒体流；`14edfaa` 动态下载生产分流至私有 broker；`ee1158a` 媒体长流超时与真实阻塞 socket 读取取消；`e1eda90` 本地真实 TLS/默认拒绝不可信证书；`90f9735` 来源变化主动关闭下载 broker。174 项播放/插件/下载专项与桌面测试/JAR 通过。播放解码传输、账号租约、真实插件服务与窗口验收仍待完成 |
| 插件网络与图片传输 | PARTIAL | `5b822f8` DNS 全部地址检查；`55a1453` 独立 HTTP/图片 broker、逐跳授权、配额/大小/MIME/撤销检查；`1a60ba6` 桌面图片/调色板/分享入口、禁用缓存与来源变更检查，41 项插件专项、桌面测试/JAR 和图片尺寸专项通过。凭据、OAuth、媒体流与运行时 host call 待接通 |
| 插件账号安全存储 | PARTIAL | `2350574` Windows DPAPI 每账号独立记录、来源/账号绑定、原子保存、会话摘要与刷新比较交换；`ad20096` 共享凭据租约与 HTTP 注入边界，45 项插件专项与桌面编译通过，其中 3 项账号测试在 Windows 执行且无跳过。账号 UI、OAuth 和运行时待接通 |
| 插件 OAuth 登录 | PARTIAL | `dde35c3` 受控交换；`dc346e3` 会话与回环适配；`29a4ab1`/`1793416` 重新授权/刷新与旧会话拒绝，54 项插件专项、真实回环 HTTP 回调及桌面编译通过。token 服务仍为 fixture；真实浏览器/服务授权及生产 UI、运行时仍待完成 |
| 插件事务及生命周期故障验证 | VALIDATED_SCOPE | `b730c87` 独立 JVM 在三个持久化边界非正常退出，真实 RSA 发布者轮换后包/指纹一致恢复；`0c8ff33` 启用持久化失败关闭候选、停用失败保留运行实例。后续完整共享回归 577 项通过。磁盘断电与生产管理 UI 批准仍未验收 |
| 动态来源旧入口清理 | PARTIAL | `52dac0a` LAN；`55cfd57` 页面；`f5c3644` 共享分页/歌曲门控；`c880c92` AutoSync/DLNA；`39f5993` 桌面聚合白名单；`bd78218` 菜单单来源导航；`a03a130` 桌面目录网格；`29922b9`/`d964980` 详情撤销及错误处理；`e54fd19` 服务页插件单来源搜索；`f2e4721` 插件选择不隐式查询内置来源。各项专项/桌面编译测试成功；生产插件启动、全局动态来源选择和真实窗口验收仍待完成 |
| 播放全量回归 | VALIDATED | 2026-11-25 最新完整运行共享层 474 项，0 失败/0 错误/0 跳过；包含 `02af178`。历史：首轮上一首测试受防抖影响，`6911501` 隔离场景；第二轮 PCM 缓冲静音等待超时，随后修复引擎启动暂停/恢复竞争。单轮通过不等于所有并发问题已关闭 |
| 桌面测试和 JAR | VALIDATED | 同轮 `:desktop:desktopTest` 16 项，10 项通过、6 项按环境条件跳过，0 失败/0 错误；`:desktop:desktopJar` 成功。跳过项不能当作真实窗口输入验收，JAR 构建不等于 MSI/EXE 安装包验收 |
| 双解码引擎启动暂停/恢复竞争 | IMPLEMENTED | `02af178` 将引擎发布和暂停状态读取、引擎暂停/恢复调用纳入同一 playbackLock；AutoMix 12 项专项通过，包含 20 次真实 FFmpeg 启动恢复/PCM 写入；随后共享层完整 474 项回归通过 |
| Android 0.7.5+ 255 提交全量差分 | IN_PROGRESS | 逐 subsystem 比对；不按提交数机械复制 |
| 手机 UI 全量差分 | BLOCKED_BY_PHASE_A | 桌面阶段结束后执行 |
| 真实设备/账号/像素验收 | EXTERNAL_ACCEPTANCE | 代码与自动化可先完成；无设备/账户/固定源帧的项保持 PARTIAL/BLOCKED |

## 本机 D 盘构建

本机使用 `D:\jdk`、`D:\Android\Sdk`、`D:\Gradle\gradle-9.5.0` 和 `D:\Gradle\user-home`。以下命令从 `D:\MeloX-Windows` 运行。`TEMP` 和 `TMP` 指定当前构建的子进程临时目录，Gradle JVM 参数显式指定守护进程临时目录。已通过 `gradle --no-daemon --info ... help` 核实新进程启动参数含 `-Djava.io.tmpdir=D:/Gradle/tmp`。

```powershell
$env:JAVA_HOME = 'D:\jdk'
$env:GRADLE_USER_HOME = 'D:\Gradle\user-home'
$buildTemp = 'D:\Gradle\tmp'
New-Item -ItemType Directory -Path $buildTemp -Force | Out-Null
$env:TEMP = $buildTemp
$env:TMP = $buildTemp
$env:JAVA_TOOL_OPTIONS = ($env:JAVA_TOOL_OPTIONS + ' -Djava.io.tmpdir=D:/Gradle/tmp').Trim()
$gradleJvmArgs = '-Dorg.gradle.jvmargs=-Xmx1024m -XX:+UseSerialGC -Dfile.encoding=UTF-8 -Djava.io.tmpdir=D:/Gradle/tmp'
& 'D:\Gradle\gradle-9.5.0\bin\gradle.bat' --no-daemon $gradleJvmArgs :shared:desktopTest :desktop:desktopTest :desktop:desktopJar
```

## 变更日志

- 初版：锁定 Android 最新提交 `edc829e` 和独立 Desktop UI 真源；纠正旧计划仍以 0.6.5 为活跃 Android 基线的问题。
- 原子提交约定已落地：计划 `4bb6237`、默认桌面布局 `30f35c9`、循环模式持久化 `9df75fe`、切歌防抖 `12cc1bb`、AutoMix 状态原子更新 `a812694`。原合并播放提交已拆分为两项独立提交。
- 基线更新至 `5b60a408`：相对 `37e352d` 170 个提交、254 个文件；`70f69074..5b60a408` 仅 README。新增插件会话认证/签名请求、歌单写入、声明式 UI、本地媒体、LAN token、媒体域名后缀、词级歌词与播放/下载修复纳入缺口登记。
- `dafce70` 新增生产打包运行时 fixture；`1008685` 将清单、能力、UI 契约和 wire 校验对齐新基线，插件专项 34 suites / 98 tests 通过。
- `47f2ef1` 接通 session 凭证、签名绑定、账号写请求、媒体域名后缀和受限大响应，插件专项 35 suites / 106 tests 通过；`3a0b1c3` 桌面管理界面支持 session 字段/Cookie 导入和完整权限展示，交互登录与 LAN 仍待迁移。
- `2282dc2` 映射插件词级歌词并校验逐字边界，插件专项 35 suites / 107 tests 通过。
- `5816a69` 补齐插件媒体解析入口的域名后缀与凭据校验。`585dd55` 迁移混合语言译文、网易时间轴对齐和重叠歌词的共享处理。共享及桌面全量回归和 JAR 构建通过。
- `a76406d` 对齐 Android `6d1f1847` 的实时下载进度：共享格式化、网易/Provider 进度发布与聚合速度、插件传输回调、桌面/手机菜单与下载页明细和进度条；专项及完整回归通过，桌面回放 8／90／167 复验通过。
