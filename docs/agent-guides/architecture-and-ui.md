# 架构、复用与界面规划

本页是[根规则](../../AGENTS.md)按动作加载的项目约束。仅阅读本次动作适用章节；代码命令与普通路径以仓库根为基准，Markdown 链接按本页位置解析。

规划、实现或审查 capability、共享逻辑、数据或 UI 前使用；Desktop UI 先遵循下文链接的既有实施规范，不另建规范体系。

## 功能规划原则

**规划任何用户可见 capability 时都必须同时考虑用户界面。**

### Desktop UI 规范入口

- 新增或修改 Desktop 页面、导航、弹层、列表交互，或对应 HTML 审阅原型时，先读 [Desktop UI 实施规范](../../docs/design/mihon-desktop-ui/README.md)，再读适用的组件事实表和页面契约；其他页面按同样字段定义本次契约，不机械套用三个样本的业务。
- 实现前固定验收，区分 `SOURCE`、`PROJECT_POLICY` 与 `HTML_ADAPTER`。平台常量按实际消费组件核对，不把 Android 值自动作为 Desktop 值；当前 Desktop 封面 7:10 与 Android Book 2:3 即为已知差异。
- 必做验收不得在实现后改为未实现或不适用以获得通过。行为测试执行真实事件及 wiring，视觉检查记录来源和环境；浏览器原型通过不能代替[原生测试](desktop-acceptance.md)及[正式构建验收](desktop-build.md)。

每项用户可见 capability 必须有入口和反馈；内部基础设施不要求独立 UI，但必须被真实产品链路使用并有集成测试。规划时检查：

1. 用户如何触发？（按钮、菜单、快捷键等）
2. 结果如何反馈？（状态、Toast、对话框等）
3. 危险操作是否需要确认？（AlertDialog）

**用户可见 capability 没有入口或反馈 = 功能未完成；内部基础设施没有 production wiring 或集成测试 = 功能未完成。**

### 复用优先

新增功能前必须检查项目内是否已有相同或相近能力可复用，包括：

- 已有 Use Case、Manager、Repository、Service
- 已有搜索、分页、错误处理、缓存、同步、下载、解析流程
- 已有 Screen、Tab、Composable、导航入口
- 已有数据模型、数据库表、查询、状态管理、测试工具

规划时必须回答：

1. 能否直接复用现有功能？
2. 不能直接复用时，是否应抽取公共能力供新旧功能共用？
3. 新特性应追加到已有链路，还是确实需要独立维护？
4. 若独立实现，必须说明不能复用的技术原因和用户体验原因。

**能复用却另起一套实现，默认不允许。**

上游对齐与共享契约的常驻约束见[根规则](../../AGENTS.md#上游对齐原则)，本页补充规划及架构事实。

## 架构

Mihon 是由 Android 应用、Mihon Desktop 和共享 Kotlin 模块组成的多平台代码库，采用分层架构：

| 模块 | 职责 |
|---|---|
| `app/` | 表现层：Compose 页面、Activity、DI wiring |
| `app-desktop/` | Desktop 表现层、平台 adapter、运行时 wiring 与桌面端测试 |
| `test-desktop/` | Desktop E2E 测试客户端与 Robot API |
| `domain/` | 业务逻辑：用例、领域模型、仓库接口 |
| `data/` | 数据层：SQLDelight 数据库、仓库实现、映射 |
| `presentation-core/` | 跨页面复用的 Compose 组件 |
| `core/common/` | 公共工具与 Kotlin 扩展 |
| `source-api/` | KMP 漫画源抽象，供扩展复用 |
| `source-local/` | 本地文件源 |
| `i18n/` | Moko 字符串资源 |

### 包名

因 Tachiyomi → Mihon 迁移历史，仓库存在多个包名前缀：

- `eu.kanade.tachiyomi.*`：app 模块和多数旧代码
- `tachiyomi.domain.*` / `tachiyomi.data.*`：domain 与 data 模块
- `mihon.domain.*` / `mihon.feature.*`：较新的 Mihon 功能
- `mihon.desktop.*`：Mihon Desktop 的 UI、平台 adapter、运行时与独有能力

### 关键模式

- **依赖注入**：Android 与 Desktop 均使用 Injekt。Android 模块注册在 `app/src/main/java/eu/kanade/tachiyomi/di/`；Desktop wiring 位于 `app-desktop/src/main/kotlin/mihon/desktop/di/` 和 `DesktopUiDependencies.kt`。使用 `Injekt.get<T>()` 获取依赖，使用 `by injectLazy<T>()` 延迟注入。
- **导航**：Android 与 Desktop 均使用 Voyager（`cafe.adriel.voyager`）。Screen 实现 `cafe.adriel.voyager.core.screen.Screen`，导航通过 `Navigator` / `LocalNavigator`。
- **数据库**：SQLDelight + 协程。schema 与 migration 的唯一权威位于 `data/src/commonMain/sqldelight/`，生成查询在 `tachiyomi.data.*.db`；不得重建 `data/src/main/sqldelight/` 镜像。
- **图片加载**：Coil 3，自定义 fetcher / decoder 位于 `app/src/main/java/eu/kanade/tachiyomi/data/coil/`。
- **偏好设置**：`tachiyomi.core.common.preference` 封装 AndroidX DataStore / SharedPreferences。

### 构建逻辑

自定义 Gradle 插件位于 `buildSrc/src/main/kotlin/`：

- `mihon.android.application`：应用基础配置
- `mihon.library`：库模块配置
- `mihon.code.lint`：Spotless + ktlint

依赖版本由 `gradle/*.versions.toml` 管理。

### Desktop 阅读器的章节入口

章节位置必须区分初次打开、恢复和阅读中跨章。新开已读章节从首页开始，未读章节沿用共享原子打开结果；恢复位置仍绑定目标章节及其同步快照。阅读区域、键盘或滚轮翻页越界进入上一章末页／下一章首页，不能继承离开章节的页码。页列表尚未到达时保留入口意图，加载后再解析末页。

底栏上一章／下一章按钮与原版 Android 工具栏一致，明确进入目标章首页。`DesktopReaderScreen` 为按钮提供独立回调，`ReaderViewport` 不得把它们与阅读流的越界回调合并。两类入口复用既有章节筛选、身份和激活链路；无目标章节时不激活，加载失败沿用原有重试。不能在章节状态发布后再次套用“已读重开”的规则覆盖已选位置。

`DesktopReaderChapterTransitionIntegrationTest` 覆盖真实挂载 Screen 的底栏按钮点击、异步页列表到达及长短章节交接；`HistoryReaderOpenContextIntegrationTest` 覆盖已读／未读的新开页码和原子同步基线。键盘／滚轮仍沿用阅读流越界语义，方向与分组回归位于 `ReaderKeyboardNavigationPositionTest`。

`ReaderViewport` 在 Compose 指针事件的 Initial 阶段处理已识别的滚轮翻页和 Ctrl 滚轮缩放，并消费已处理事件。带横向滚动量的同一次输入由阅读器解释为离散翻页，避免分页组件再做平滑滚动。长条模式的普通滚轮仍由列表处理。关闭动画后，`ReaderPageTurnPresentationTest` 检查失焦视口收到滚轮时的实际分页偏移和绘制帧。

### 双击缩放偏好

阅读器「常规」按当前阅读器选择两项全局偏好之一。条漫（含页间有空隙）沿用原存储键，逐页纵向、横向单页、双页和自动布局共用翻页键。Android 的两个开关默认开启，Desktop 的两个开关默认关闭，设备已有设置优先。模式改变不复制偏好，也不重置已有缩放。Android 的 E-Ink 控件在阅读器内随设备探测结果显示，主设置仍允许访问原偏好。Desktop 尚无墨水屏识别，因此阅读器内隐藏 E-Ink 控件，已保存的偏好值继续保留。

Android 分页阅读器在每次按下时读取双击缩放偏好。关闭后，只有当前导航配置下的翻页区在系统识别有效点击并抬手时立即执行，按下位置决定方向，短间隔的连续点按逐次生效。菜单区、禁用点按导航和开启双击缩放时保留系统单击确认。单页和双页共用此入口，双指缩放、长按、拖动与条漫保持各自的手势处理。回归时同时检查切换设置、取消手势和延迟回调，避免误翻或重复翻页。

Desktop 的双击在画面为默认比例时按偏好以指针为焦点放大，已缩放时可双击复位。Desktop 手势确认窗口内保留单击导航意图，实际识别为缩放的双击取消此意图。关闭放大且处于默认比例时，单击导航立即提交。

### Desktop 阅读器放大平移边界

Desktop 的 `ReaderPanBounds` 是阅读器视口交互策略：放大后，拖动产生的单侧留白最多为对应视口尺寸的三分之一；小图或偏置布局原本不可避免的留白保留，不能继续向该方向扩大。边界复用 `resolveReaderRegionDrawGeometry` 的实际绘制范围，包含适配比例、对齐、裁白边及分割后的图片尺寸，不能以图片容器空白代替漫画边缘。

单页由 `ZoomablePageBox` 限位；双页由 `DualPagePagerViewer` 将已加载图片映射到整组视口后合并外框，共用一次手势和限位。未取得任何图片几何时不猜测边界；另一页待加载或失败时保留其加载/重试槽位范围，避免把整组误当成单张并丢失合法的双页焦点；就绪后更新实际图片边缘；收紧当前已合法焦点时遵循下述帧内保护。仅当前阅读单元可回写缩放状态，预加载单元不能改动当前视图。手势内部也保存限位后的状态，避免持续越界拖动积累隐藏位移；缩放和视口变化后重新计算。长条模式沿用原有滚动，本策略不改变 Android 缩放语义或持久化设置。真实指针与像素回归位于 `SharedDualPageNativeStablePresentationTest`，几何策略回归位于 `ReaderPanBoundsTest`。

双页以稳定物理 frame 身份记录最近一次受限后的合法焦点。后台图片到达、重试或未绘槽撤销使实际边界收紧时，真实几何继续更新，但允许保留已显示焦点，不能自动搬动画面。用户继续向留白方向拖动不能超过该焦点；回拖立即跟随并收紧这份临时余量，不能积累隐藏位移或在松手后重新扩大。背景几何与同帧输入合并时仍以此前合法显示值为边界，不把新的越界输入当成许可。主动缩放、视口尺寸变化及更换物理帧按实际几何重新限位；首次尚无真实边界时不凭空保留越界焦点。此状态只保存当前组件的有限几何／焦点元数据，不影响配对、图片身份、读取预算或阅读进度。背景到图与真实拖动的组合回归保留在上述原生测试，合帧状态回归执行 production `ReaderPanBoundsState`。

后台邻页解码回报的宽图集合属于图片元数据。Desktop `ReaderScreenModel.setSpreadPages` 只更新该集合，不能借用主动呈现变更入口清空当前显示单元、已绘页集合或推进外部输入版本；共享原图事实与稳定帧协议负责后续配对。用户切换方向、模式、自动布局、拆页以及真实几何上下文变更仍走各自原有失效与重新定位流程。处理方法回归使用真实HTTP／Skia目标像素，再调用生产元数据入口检查选中帧及几何；完整邻页异步回调还须由当前候选窗口另行验证。

### 同步面板的打开时序

同步工具栏的 `Open` 与面板的 `Close` 在 `SyncPanelController.dispatch()` 中立即更新可见状态，不能等待安全存储、数据库、诊断报告或其他串行命令。状态读取和关闭后的任务清理仍通过原命令队列执行；可见请求版本保证旧的打开、关闭或返回操作不覆盖用户后来的打开意图。同步图标转动只表示后台活动，不是允许打开面板的条件。初次读取尚未完成时，复用现有的连接检查状态；已停止的 controller 不再接收打开请求。回归入口是 `SyncPanelStorageContract` 中安全存储读取暂停期间的打开、关闭与重新打开测试。

已连接面板的手动开始同步也不排在完整刷新队列后。dispatch 先发布易失 `syncStartRequested` 和忙碌反馈，再通过面板生命周期内的独立任务进入既有协调器；协调器开始后转交真实活动状态，结束、失败或取消时清理请求反馈。准备期间显示“正在准备同步”和不定进度，不复用上一次成功结果，也不开放尚未可用的暂停操作。同一手动任务未结束时拒绝重复点击，已暂停的 run 必须经继续入口，空间切换期间不受理新开始。Runtime 仍按当前持久绑定、授权和恢复权限验证，不以展示快照授权远端写入。未连接时沿用原设置入口。对应契约覆盖慢凭据读取、连续点击、用户暂停及原有面板打开/关闭。

暂停同样通过独立控制任务即时受理，`syncPauseRequested` 期间统一显示“正在暂停”，禁用重复暂停及开始/继续；迟到进度和定时刷新不能覆盖请求反馈。点击固定空间、run 和 operation 身份，运行时只停止对应本地投影及协调器 owner；明确的 local-only 目标不能回退为执行时的新远端任务。先停止本地投影再读取数据库，避免投影持有数据库时控制入口反过来等待它；取得停止标记后，取消或失败都必须在 finally 释放。

暂停不读取安全存储或请求远端授权。取消并等待目标任务后，在数据库事务内重新核对活动空间、run、owner 和状态，再保存暂停检查点；成功后通过既有局部数据库刷新发布已暂停结果。权限、协议、上传对账与数据确认语义保持原样。失败保留真实运行事实，清除请求和临时暂停提示，允许再试；不能以点击反馈冒充已持久暂停。

初次连接检查不能阻塞本地待确认列表。活动空间和队列的数据库订阅在 `loaded == false` 时通过本地队列读取活动身份、仓库元数据及待确认快照，沿用现有列表展示，也持续展示检查期间新产生的条目。这只是数据库投影，不表示凭据、保护模式或连接已经核验；`loaded` 仍为 false，连接检查及其失败重试入口保留，完整检查完成后才补齐连接信息。单条操作继续使用事务内的活动空间和 binding 校验；无活动空间时清空初始本地投影，不读取或合并历史空间条目。初始快照与完整快照共用现有发布锁，完整检查完成后不允许迟到的初始投影覆盖它。回归测试在重建 controller 后挂起真实安全存储读取，覆盖已有条目、检查期间新条目、两种单条决定，以及真实指针点击的 UI 接线。

待确认条目的保留/取消属于本机数据库决定。单条按钮直接生效，不弹确认窗：dispatch 固定当前空间和条目 binding，交给独立的本地串行队列，不能排在完整同步状态、凭据或恢复读取之后；projector 复用既有事务，再次校验数据库活动身份和 binding。批量操作仍冻结条目集合并显示确认窗，提交时以及每页处理前校验 active space。空间切换仍先取消本地批处理，切换准备期间不启动新的本地决定。

本地决定完成后立即读取数据库局部快照并更新条目和计数，不重读 GitHub 凭据、加密空间记录或生成诊断报告。局部读取/发布与完整刷新最后的数据库快照读取/发布共用互斥锁，慢凭据和恢复读取不能持锁，避免旧快照重新显示已处理条目；选择引用等命令队列内部状态仍由原队列维护。数据库订阅使用同一局部刷新，授权、空间变更与同步结果仍走完整刷新。失败或失效的决定不得通过提前隐藏条目伪装成成功。`SyncPanelStorageContract` 覆盖完整安全存储读取挂起期间两种单条决定直接提交及刷新、零额外凭据读取和零 GitHub 请求，以及既有的批量确认、失败重试和空间切换回归；真实指针点击到 production controller 的 UI 集成测试覆盖单击即生效且没有确认窗。

### 同步决定收尾、旧状态恢复与本次计时

取消收藏/关注的本机决定必须在原事务内保存决定、完成实际操作、清除待确认条目并重新投影字段。重新投影复用当前 heads/binding 与既有本地成员状态规则；已经保存的决定不能冒充对新 binding 的许可。没有有效决定且仍需取消本地成员关系时恢复待确认；本地关系已不存在时不再要求无意义的确认。作者的 `INVALIDATED` 本地动作证据沿用原有规则。

旧版可能遗留 `DECISION`、`dirty=0` 且没有待确认行的字段。仅将这种孤儿字段重新标脏并执行真实投影，保留仍有有效待确认条目的 ID 与 binding；不能直接将字段或整个批次标为完成。启动恢复复核连接、空间、run 与 owner 后在本地完成这项修复，不依赖启动时网络同步偏好。仅有已经可确认的接收回执也可通过 `settleLocalReceipts` 的数据库事务完成收尾；该路径不读取安全存储、不请求远端，不将所有待确认回执当作联网重试授权。单条及批量决定后立即调用此本地收尾，之后通过原局部快照锁发布 run、确认数和待确认列表。失败保留回执和检查点；仍有未完成内容时保留实际部分完成状态。

整轮计划、累计确认与本次尝试的显示分别保存。成功 claim 在同一事务记录 `attemptStartedAt`、`attemptConfirmedBaseline` 和 `attemptPausedMillis`；重复/失败 claim 不覆盖现有 owner 的基线。当前尝试展示新增确认数及其耗时，总体进度保留旧检查点；暂停、等待、终态和恢复前按已保存边界冻结，不累计停机时间。schema 47 为既有 pause clock 增加这些字段；旧数据缺少尝试事实时保持未知，不把整个旧轮次年龄或累计确认冒充本次结果。迁移检查拒绝缺失、部分或畸形列组，保留事务回滚与原数据。

共享面板将已接收但暂不能本地应用的数据展示为待恢复，并提供可选的“检查已保存数据”；图源暂不可用时保留内容清单。网络短重试达到阈值后保留任务并转为低频自动重试，展示实际等待时间；旧版已停止的轮次仍按其保存事实显示，不能将历史耗尽记录冒充本次后台活动。无效事件由当前 run 待确认回执的真实计数识别，保留校验问题及诊断入口；用户待决定、授权问题和真实未完成结果不能被归为成功或普通待恢复。

回归由共享 `SyncInboxStorageContract`、`SyncRuntimeStorageContract`、`SyncPanelStorageContract` 覆盖决定、旧状态恢复、纯本地收尾、身份及幂等；`SyncAttemptClockMigrationTest` 覆盖真实旧文件升级和结构拒绝，`SyncProgressPresentationTest`、`SyncPanelContentTest`、`SyncProgressControllerIntegrationTest` 覆盖计时/计数、状态分类与生产点击接线。各平台只执行本次受影响的定向范围。

### 同步批次内进度观察

运行中的紧凑卡片以冻结计划的条目数作分母显示处理计数，不再单列批次信息；总进度另按下文完整活动份额计算。批次内观察由 `SyncLiveProgressSession` 串行维护：下载事件写入、上传准备及带批次身份的请求体传输分别进入既有 exchange；上传字节比例只折算有效处理量，不代表服务端逐条确认。批次失败撤回尚未提交的观察，重试不重复累加。观察异常不得改变数据库事务或同步结果。

组合上传在传输开始时登记所有冻结计划成员。共享 Git tree 请求体的比例按组合内条目数折算，单独上传的批次 blob 按其归属批次折算；每个成员按已观察到的最大值去重。组合失败撤回整组尚未确认的传输量，原确认账本及合并发布方式仍由既有逻辑负责。真实 HTTP 请求体的共享存储契约覆盖确认前出现中间条目数及整组只更新一次远端 ref。

确认账本仍是持久完成数的唯一权威。界面只接受当前 run、当前冻结计划的观察，终态使用持久确认而非乐观处理量；重启后从计划和账本重建。耗时继续遵循当前尝试的持久基线及暂停冻结，条目 ETA 依赖安全确认速度，不能代替全流程 ETA。进度优化不得改变 `local_projection` 和上传只读对账权限。

### 同步总进度的完成边界

总进度以同一次协调器活动为边界，覆盖检查、授权、基线准备、远端发现、冻结计划、条目流程、最终远端复核、完整性检查及持久收尾。条目处理只贡献其中的份额；条目达到计划总数不能直接使总进度满格。阶段份额见 production `SyncOperationStage`，均由真实工作事实推进，不使用经过时间填充进度，也不为展示增加网络请求。

协调器 operation 身份跨排队 segment 保持稳定，后续 segment 从已达进度继续分配剩余份额；过期 token 不得写回当前活动。最后完成份额只在实际持久状态成功且整次活动无后续工作、已结束时释放，面板同一次投影显示 100% 和同步完成。局部数据库恢复使用独立 local-only 活动事实，沿用原恢复权限；历史结果仅接受匹配 run 的已结束事实。高频进度发布不能触发凭据或诊断的完整重读。

活动成功结束与最终数据库快照到达面板可能有先后差异。匹配 run 的成功活动在等待最终快照期间保持“正在结束同步”和未满的末段进度，不能退回通用“正在同步”或用近似满格冒充完成。阶段文字、面板状态和工具栏辅助说明复用同一反馈映射。

暂停、等待、失败和部分完成保留真实状态及已确认账本，不能因条目数已满而转为完成。零条目任务仍执行原有必要检查与收尾，无需执行的阶段以已确认的跳过事实完成。总进度表示本次已接纳任务的工作份额，不承诺剩余时间；条目速率不能冒充包含收尾的全流程 ETA。

已接纳的手动启动从准备阶段即可暂停。新活动进行中，旧轮次的结果不能遮挡当前暂停入口。点击后在原操作位置立即显示正在暂停，实际停止并保存后才显示已暂停和继续入口。连接检查阶段若还没有创建轮次，停止后回到可开始状态；已有轮次仍按其空间、代际和活动身份完成原有暂停收尾。

### 同步故障的后台本地恢复

版本 48/49 的数据库可能缺少收藏日期补录标记表。版本 50 在同一迁移事务中补齐该表，并仅在实际缺表时重新排队该启用空间最近一次、首次尝试且在检查阶段尚无计划或确认的未知失败轮次。客户端沿用后台调度，重新检查原绑定后续跑该轮次。已有补录标记、手动暂停、其他失败阶段及历史轮次不由该迁移改写。

同步主面板只有一个详情展开入口。失败诊断放在展开内容内。原因未分类的终止轮次在原页面保留可选的重试和诊断入口，后台自动恢复仍以可证实的错误类型或持久检查点为条件。

旧 `BLOCKED/UPLOADING/UNKNOWN` 若有冻结计划、未确认的本地 SEALED 批次且缺失 prepared upload，恢复只允许远端对账。`RECOVERY/upload-reconciliation` 的 PENDING 标记独立于运行状态持久保存；手动重试、取消后新建轮次和进程重启都必须继承该标记及原未确认计划。仅在原上传成员全部确认后解除，原计划之外的新排队数据不得夹入只读恢复。

对账从已认证的远端索引恢复原批次密文、原索引密文及前驱，验证 scope、路径和解密后的完整批次与本地相同，并从 live ref 确认发布。只读路径不调用 Git 写接口，不以当前 head 重做发布；远端缺失证明时保留队列并低频复核，同 ID 内容不同则报数据无效。授权、网络及限流错误保留原类型和 Retry-After，不得吞成冲突或 UNKNOWN。共享 outbox 契约覆盖 JVM/Android，Runtime wiring 另覆盖自动、手动、取消和新轮次的权限传递。

已有 `BLOCKED/MERGING/UNKNOWN` 轮次只有在活动绑定可用、同步启用且该轮次持有已接收回执时，才允许后台本地探测。接管复用原 run、检查点、生产投影和回执确认，不新建轮次来掩盖失败。`local_projection` 是持久化的仅本地恢复标记：claim 后、进程中断和重开时都不能丢失，只有本地投影及收尾成功后才允许回到普通同步路径。失败保留事件、回执与业务决定；`local_projection_storage` 保留低频本地复核权限，不等于远端写许可。

本地恢复具有独立可取消子任务与串行准入，普通恢复不得抢占它的 owner。暂停、取消先停止并等待该任务，随后持久化用户状态；启动和周期触发的竞态不能覆盖任务引用或继续投影。断开、空间切换和授权校验仍沿用原绑定与事务栅栏，取消收藏等业务选择不能由故障恢复代答。

Desktop 调度器通过 Runtime 的持久可恢复状态及 deadline 安排唤醒，启动时、每次完成以及等待期间都重新核对；等待可被新完成信号打断，最长每分钟重算一次。定时新轮次关闭不撤销已接受轮次的恢复，停止或显式暂停则不得复活。网络短重试达到阈值后转为十五分钟低频重试，尊重服务端和账户 gate；远端变化也通过同一调度链恢复，不依赖用户打开面板。局部查询失败保留诊断并冷却复核，不能令整个调度器退出。

固定 SQLite 数值错误码可进入脱敏诊断，任意异常文案、SQL 参数和私人对象信息不能进入 journal。完整性或业务约束错误不能仅因需要恢复就被当作网络错误；仍需真实回滚、保全和本地重新验证。对应回归覆盖真实双连接锁、停止与并发、中断标记、启用状态、持久回执及生产 Desktop DI 的到期唤醒。

### Desktop 应用关闭与同步收尾

主窗口关闭由 `DesktopApplicationCloseCoordinator` 先发布 closing，`DesktopApplicationWindow` 将生产窗口设为不可见，保留 composition 和 owner，直到清理结束再在原 UI 上下文调用 `exitApplication()`。清理通过 IO dispatcher 执行，不能让同步等待子进程、保存检查点等阻塞式实现占住 UI 线程。窗口隐藏只表示已接受关闭请求，不表示进程或同步清理已经结束；不通过强制超时跳过数据落盘。`stopForRecovery()` 不隐藏窗口，恢复实例启动失败时仍需原窗口反馈。

`DesktopAppRuntime.closeAndJoin()` 在所有服务收尾期间保留单实例 profile 锁，同时让 broker 拒绝新启动和 URI，不能向停止中的导航链路确认接收。并发的普通 `close()` 不得提前释放该锁；等待结束后才允许关闭 broker。broker 关闭失败保留对象并恢复普通关闭的重试能力；清理和关闭异常按原有顺序聚合。无需等待的失败启动清理继续支持普通 `close()`。回归位于 `DesktopApplicationCloseResponsivenessTest`（UI 响应、退出线程、真实 broker 与失败重试）及 `DesktopApplicationWindowCloseNativeTest`（真实窗口关闭、composition 保留和最终释放），既有 `DesktopAppRuntimeTest` 保护重复关闭与异常传播。

### 同步授权与令牌续期

同步的账户查询、仓库管理、恢复和 Git 数据交换通过 `SyncOnboarding` 的请求级 token provider 获取凭据，不能把会话开始时的访问令牌固定到整轮同步。provider 缓存绑定当前 `authorizationEpoch`；显式重新授权或清除凭据后，旧会话必须停止，不能自动跟随新账号。浏览器返回的候选令牌在身份验证期间固定使用，不得替换成当前已保存账号的令牌。

有效令牌只在内存中复用，临近到期或 `PersistentGitHubCredentialStore.tokenRefreshEpoch` 改变时才重新读取并续期，避免每个请求都启动 Windows DPAPI 解密子进程。刷新 epoch 仅在新凭据成功持久化后更新；续期失败仍保留原凭据，并沿用网络重试或确认失效后的授权恢复路径。身份确认使用授权 epoch，不能把正常令牌轮换当作账号变更。相关行为由 `SyncRuntimeWiringTest` 的会话续期、缓存和身份隔离用例覆盖。

续期接口的 HTTP 2xx 仅表示收到响应。本地同步诊断以固定枚举记录响应解析结果，用于区分 OAuth 拒绝、响应畸形和收到新令牌。诊断不记录服务端文本、响应体或凭据。收到新令牌后仍需持久化并检查账户与空间，才可确认恢复。

旧授权恢复时，`incorrect_client_credentials` 单独出现仍属于暂未确认。对当前绑定的访问令牌先取得可信的 GitHub 401，再收到该续期拒绝，才确认需要重新连接。验证结论仅适用于当前进程、绑定和凭据版本，并清除历史的授权确认。用户从同步面板发起重新连接，授权同一帐号并通过空间校验后，已有授权阻塞的任务重新排队；用户暂停的任务保持暂停。

令牌续期由同步 Runtime 持有。同一凭据版本的在途请求共用结果；暂停或取消同步只取消等待和传输，已经启动的续期仍完成请求和凭据原子写入。续期保存按凭据版本校验，重新授权和断开后，旧请求不能覆盖较新的记录。Desktop 正常退出先停止同步调度，再关闭续期入口并等待在途续期，之后才关闭网络客户端。续期请求从开始执行起最多等待 30 秒，已收到的新凭据仍由安全存储完成写入。突然终止进程或丢失服务器响应仍可能需要重新授权。

### 书架分类标签排序

书架分类标签的直接拖动由 `LibraryCategoryTabs` 适配 Desktop 指针，越过 Compose 水平移动阈值即开始，无需长按；保留 Material
`SecondaryScrollableTabRow`、普通点击、滚轮与现有分类数量显示。拖动期间仅投影标签顺序，
边缘停留可横向滚动；松手才调用现有 `LibraryScreenModel.reorderCategory` / 共享
`ReorderCategory` 保存，索引只计算自定义分类，系统默认分类固定在最前。
选中分类按稳定 ID 保留；保存期间禁止重复操作，失败清除投影、显示原有错误反馈并允许重试。
手势取消、离页或拖动期间收到分类仓库变化时放弃未保存投影。该适配器使用标签实测位置，
不将分类管理页的 LazyColumn 拖动状态套用到 Material TabRow，也不新增排序权威。
`LibraryCategoryDragTest` 通过真实书架指针和 SQLite 覆盖保存、重开、失败恢复、默认分类及窄窗口边缘拖动。

### 书架下载反馈与更新摘要

书架下载数量不使用 `batchCategoryResultMessage`，该字段只负责分类操作反馈。下载结果由 `downloadResultMessage` 保留最近一次文案供离页通知使用，页面通过无 replay 的 `downloadMessages` 事件显示 Material Snackbar；连续请求替换当前气泡，关闭、超时或返回书架不能重播旧事件。下载数量以真实入队接受结果为准；原始目录没有未读时提示没有未读，有未读但被筛选、已下载或已排队时提示没有可添加的未读。部分失败和源不可用保留错误信息，不伪装成没有未读；书签下载为空仍使用章节不可用提示。

更新摘要与“更新结果”在同一行，摘要的各栏在窄窗口内单行横向滚动、按钮保留可访问宽度，不改变现有结果弹窗与任务状态权威。回归位于 `LibraryPageCompositionTest`，执行真实下载菜单点击、Snackbar 生命周期、重复提示和宽窄窗口按钮接线。

### Desktop 书架更新反馈的会话边界

书架更新只由分类下方的状态行反馈；`DesktopSystemNotifier` 按稳定 task ID 屏蔽书架任务通知，其他任务仍走原通知链。状态行包含更新状态、仅在新章节总数大于零时出现的作品/章节统计，以及仅在失败数大于零时出现的失败统计。计数从实际任务单元投影，按作品 ID 去重；结果弹窗继续提供原有的失败原因、取消、重试和恢复操作。

`LibraryScreenModel.updateBannerVisible` 是内存中的展示状态，与持久化任务及恢复数据分离。首次观察到真实运行任务可展示，历史终态不能恢复提示。状态栏归属于触发更新时的稳定分类 ID（`updateBannerCategoryId`），与任务的 ALL/CATEGORY 处理范围分离。其他分类不展示此任务反馈；运行中切走不清理原分类的反馈，返回原分类继续显示实时状态。分类重排不改变归属，重复运行请求不得将已有任务反馈转移到其他分类；实际新任务、重试或恢复从当前发起分类捕获归属。首次恢复仅复用任务已有的明确 categoryId，全局恢复没有分类信息时不猜测归属、不跨分类展示。更新在根书架可见期间完成时保留反馈，直到完成后的下一次分类或页面切换；离开根书架或停留在其他分类期间收到完成、失败或取消终态则隐藏，返回时不重播。`enterUpdateBannerHost`/`leaveUpdateBannerHost` 由根页的 composition 生命周期接线，任务观察流仍持续跟踪真实状态。隐藏后迟到结果以及后台调度不能自行解除隐藏，用户再次显式触发更新、重试或恢复时才重新展示，已有运行任务不能重复启动。结果弹窗、主题及窗口尺寸变化不清理提示。隐藏只影响反馈，不取消后台任务、不删除检查点；启动失败仍在可见状态行反馈，任务失败的原因和恢复路径留在结果弹窗。

回归由 `LibraryPageCompositionTest` 覆盖真实分类点击、详情返回、主导航切换、栏位及结果弹窗接线，`NotificationServiceTest` 与 `LibraryUpdateRecoveryIntegrationTest` 覆盖通知归属和真实任务结果。

### Windows 下载单页首次组合

已确认下载、固定 RTL/LTR 单页、无自动布局和拆页的 opening context 在 runtime 边界捕获资格，不再以两次即时读取是否恰好拿到页表决定永久回退。`ReaderFirstComposition` 持续订阅同一 session；页表未到时保留加载反馈，Loaded 后复用 `resolveInitialPage` 与恢复校验，再挂载真实 Queued holder 并提交当前页需求。章、代次或打开身份改变、页表失败、非法恢复或准入时设置不一致均进入既有完整阅读器。在线、条漫、双页、AUTO 和拆页仍沿完整入口。

真实目标 draw 解锁完整模型创建，不直接表示完整视口可接手。模型创建后立即连接 session 的 `acceptSessionState` 桥，沿原有原子状态与派生呈现协议发布；配对恢复等待时轻量视口继续持有正确像素。视觉交接须核对同章、同代次、目标位置、页 attempt 与 encoded ref、完整内容状态及配对准备。runtime 捕获的首屏资格不会因 `entry.hasModel` 改变后的父级重组失效。活动手势保留原组合 owner，直到 release/cancel；交接复用同一 movable-content registry 中唯一挂载的 holder 和 lease。

用户提前请求完整控件、按键、滚轮或翻页会解锁模型。轻量入口已捕获的输入交给既有 handler 按事件一次消费：F11、显隐控件及缩放不依赖页表，完整视口挂载后立即执行，页表失败也不吞掉；原 handler 判断需要页表的导航才延后至 Loaded，以真实恢复位置解析。队列绑定原章与代次，退出或身份改变不重放到新章节。缩放与控件意图沿原链移交。退出在无模型时由轻 entry 关闭 runtime，有模型后沿原模型释放，均只释放一次。`ReaderFirstCompositionIntegrationTest` 使用真实 session、encoded store 原子写/读、Skia 与 Screen，并覆盖晚到页表、恢复/失败、逐帧像素、父重组、早期输入和跨首绘 pinch/pan；内部绘出与物理屏幕呈现仍分别验收。

静态整页在无 split/source bounds/裁边时，由 `rememberReaderPresentationRenderedImage` 在 Ready 组合直接保留原资产。`ReaderCompositionBitmapLease` 同时处理 forgotten 和 abandoned；捕获的 draw/currentPixels 回调须检查 composition lease 尚有效及实际 Ready asset 身份。裁边、拆页和动画仍使用异步 transform，保留原 prepare/draw/进度契约及内存预算。`ReaderPresentationTransformOwnerTest` 覆盖第一组合可绘、abandon/忘记及同身份替换，动画和单双页接线沿对应 production 呈现测试验证。

`DesktopReaderFullscreenController` 仅在真实 placement mutation 前求值 factory，并缓存 adapter、null 或初始化失败的 fallback；普通 windowed 创建、同步与关闭不初始化 JNA。所有注入均使用 factory，禁用 native 明确传 `{ null }`。初始化、prepare、enter/exit 及 retained frame 清理继续在原 controller 生命周期内完成。

### 阅读器屏幕常亮的计时边界

`ReaderKeepScreenOn` 的原生电源管理与周期保活使用 `Dispatchers.IO` 的实际时间，不能占用 Compose UI 的虚拟帧时钟。任务仍由原 `LaunchedEffect` 管理，关闭选项或离开阅读器时取消；macOS 的 caffeinate 子进程在 finally 中释放。Windows 使用非持续标志定期刷新系统空闲计时，不保留线程级持续请求。`ReaderIoProductionWiringTest` 挂载真实阅读器并执行 `advanceUntilIdle()`，覆盖后台任务不阻塞 UI 测试调度及场景释放。

### Desktop 详情刷新作品身份

`SaveSourceMangaForDetails` 在开始刷新时固定完整请求 URL。详情返回值只提供元数据，不能通过返回不同 URL 将入库目标切换到另一条作品；该语义与 Android 按本地作品 ID 更新远端元数据一致。URL 绑定使用宿主投影，不改写插件对象的 URL，复制投影也保留请求 URL。不得统一删除查询参数，不同查询参数可能代表不同作品。

持久化前仍校验本地作品 ID、source 和 URL 与原快照一致；目录校验、事务、下载归属及异常分类沿用现有链路。真实网络或插件字段异常仍失败并保留重试反馈；成功后清除原请求键上的错误状态。回归由 `SaveSourceMangaForDetailsTest` 的 HTTP→图源解析→SQL 入库用例覆盖参数省略、查询参数作品隔离及失败后重试。

### 已保存插件仓库的索引兼容

部分旧仓库停用了 `repo.json`，此前保存的记录可能只有仓库根地址。Android 与 Desktop 刷新插件清单时共用 `ExtensionStoreCatalogDecoder.load`。仅当未保存独立索引地址且首次请求默认 `repo.json` 返回 HTTP 404 时，才尝试同目录的 `index.pb` 一次。显式索引、后续清单、访问受限、网络失败和解析错误都不触发这个尝试。

候选索引必须是 v2 仓库，沿用已保存的签名指纹、URL 校验和请求跳数上限。成功后仍以原仓库地址匹配已安装的插件，不改写仓库记录。失败时保留同一仓库身份最近成功的清单，Desktop 在插件页显示错误和重试入口，刷新失败且无匹配结果时不显示空列表结论。回归入口为 `ExtensionCatalogServiceContractTest`、`ExtensionApiSharedCatalogTest` 和 `ExtensionPresentationUiTest`。
