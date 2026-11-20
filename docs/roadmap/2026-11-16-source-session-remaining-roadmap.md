# 图源浏览器与登录态同步：历史实施与验证记录

2026-11-20 接续。当前执行入口为[图源登录与会话同步交付路线图](2026-11-20-source-session-delivery.md)。下文保留本期任务、当时的顺序及验证证据。

2026-11-19 归档。下文的任务顺序、勾选与预算保留为当时记录。后续实施记录见[审查后剩余执行 roadmap](2026-11-19-source-session-followup.md)。

日期：2026-11-18，RS-03E 平台可行性研究随本次提交收口；RS-03C 实现已提交 `164b5f7d60`。冷接收有条件窗口及进程内profile隔离已有实证，热应用的命名身份耐久恢复/删除仍未建立；正式交换尚未完成。

本计划接替[原 SB roadmap](2026-11-15-source-browser-and-session-sync.md)的执行安排；原文保留任务来源与历史证据。[实现设计](../architecture/source-browser-and-session-sync.md)继续定义产品行为、会话模型和安全边界。

## 1. 新会话从这里开始

实施目录：`D:/Codex/worktrees/mihon-source-session-20261115`，分支 `codex/source-browser-session-sync-20261115`。核对本次计划已整合及实际 HEAD/差异后，承接第一个未勾选任务；RS-03C 已在原有草稿上完成，历史实施与归因记录保留。

本产品计划从 §4 顺序中的第一个未勾选功能任务推导接续点，当前为 **RS-03C-R 本机清除并发与导航容量修正**；RS-03C/E 研究及完成证据见 §6。先读 §3、§4.1 预算和 RS-03D，同时读新增的 RS-03C-R 以及实现设计 §5.1、§9.4；§6 按需追溯。预研可以交付否定结论，但不据此勾选尚未实现的功能。

本计划的阶段拆分不将有限平台能力认定为整个功能完成。Windows 本机浏览器、受限跨端链路、日常自动同步是三个不同的可体验结果。

## 2. 已有成果与剩余工作

| 部分 | 当前可复用成果 | 剩余产品结果 |
|---|---|---|
| Windows 引擎（原 SB-01） | 已完成 WebView2、应用拥有的 ComposeWindow + SwingPanel Canvas、原生 Cookie、键盘交接和生命周期；形态已冻结 | 完整应用登录/返回/清除闭环已通过；实体IME与最终资源比较集中到RS-09 |
| Cookie 基础（原 SB-02） | 已完成共享属性模型、B/W/C 合并、Desktop Jar/兼容 CookieManager、耐久提交及清除代际 | 接正式会话交换；保持 Android 系统 CookieManager 为本机值权威 |
| Android 读取及 HTTP（RS-03A） | `70a9a2b21e` 的有界属性读取、`9d84015e4e` 的受管 HTTP 原始属性检查 | 可信本机变更、账号代次与撤销事实；reader revision=0 不是原子版本 |
| Android 本机观察（RS-03C） | 已完成声明 key 的 dirty、操作代次、明确删除事实及原生释放失败承接，23项JVM与23项ART有效组合证据 | 账号失效、耐久因果/撤销消费与正式传输仍属后续；观察不授予热导入资格 |
| Android 应用可行性（RS-03E） | 实际解锁/安全材料/同步HTTP后可冷apply；当前provider进程内新旧profile隔离成立 | 跨进程named注册/非创建读取/删除仍受阻；03F先过恢复闸门，不能据研究adapter200认定热端口完成 |
| Android 冷导入（RS-03B） | `cf90ed91e8` 的单规范 host、host-only、非分区持久 patch、加密补偿日志和 Prepared 重启恢复 | 正式交换、热生命周期应用、domain/多 host 及 session 材料仍有缺口 |
| Desktop 网页链（原 SB-03） | 已有作品/图源入口、原请求恢复、历史导航、Cookie 清除、headers/UA/代理上下文与故障封闭证据；后续修正见 `6bfb480558`、`56b062848f` | RS-02已记录支持范围并通过隔离完整应用可见闭环；真实站点扩展与最终体验分别留给RS-07/09 |
| 插件登录（原 SB-06/07） | 原设置回调、真实存储节点及权威值已修复；多个固定产物已有 Desktop 回归，RS-01 已收好设置页生命周期草稿 | 一个真实 Android 插件改账号失效契约；特殊材料逐源适配 |
| 登录态策略（原 SB-08） | RS-01 已收好默认开启偏好、scope/材料策略、revision与lease、真实runtime阶段及定向验证 | 当前生产默认端口仍为 Unsupported；真正的加密会话传输属于 RS-04/05 |
| 跨端交换及界面（原 SB-09–15） | 实现设计与普通书架同步基础可复用 | 会话加密存储、Git交换、因果/撤销、双端应用、总/每源开关、站点adapter |
| macOS（原 SB-05） | 共用业务设计可用，尚无本功能原生实现证据 | WKWebView平台adapter及相同用户路径 |

插件回归采用固定的当前正式版本作为继续开发的样本。已有旧版回归保留；后续以用户会用到的行为和实际平台缺口选择验证入口。Android 的系统 Cookie 行为在 ART/WebView 上验证，Desktop 原插件登录在现有 JVM 产物链验证。

## 3. 当前边界与下一项输入

- `AndroidCookieJar`、`AndroidCookieHttpGuard`、`AndroidCookieSessions`、`AndroidCookieImportEngine` 位于 `core/common/src/androidMain/kotlin/eu/kanade/tachiyomi/network/`。真实 App 初始化及 `AndroidCookieSessionJournal` 已接恢复 owner。
- 冷导入只触碰明确 key，使用实际 native preimage；曾创建宿主 WebView 返回 NeedsRestart，普通保存或无法证明来源的 Jar 访问后可能返回 NeedsAdapter。关闭页面、重建 Helper、清零 reader revision 都不能恢复导入资格。
- 导出只覆盖实际查询的 URL；缺席、过期、401 和显式退出不是同一事实。RS-03C 已提供可信 dirty/本机操作代次及已核验删除事实；它们不等于账号认证或耐久整组撤销，不扩展现有导入屏障的客户端覆盖面。
- `SourceSessionExchangeStage`、`SyncRuntime`、`SourceSessionPreferences` 的策略入口已完成；生产默认 `SourceSessionExchangePort.Unsupported`，正式消费者属于 RS-05。加密 native pending 日志不是跨设备 outbox/inbox。
- 可沿用 `cf90ed91e8` 的 18 项 JVM、23 项 ART 及独立 Prepared 检查点恢复证据；这不是全部崩溃点或完整平台同步的证明。
- RS-03C 已完成本机事件、Activity/隐藏 CF/共享网页接线与声明 key 清除；最终有效组合为23项JVM、23项ART通过，定向格式通过。成对归因确认修正测试帧同步/实际peer引用后，基线与草稿都满足原父页/DOM保活及零重载要求；先前超时不作为产品回归，详见§6。
- 真实页面退出后的释放失败已由存活的进程 owner 承接：保留实际未释放 peer、有界自动重试与实际前台恢复，成功前保持 Busy。destroy 成功不证明系统 Cookie store 已静止；RS-03E 已独立验证冷时序与一个热候选；后者耐久恢复/删除仍受阻，见设计§5.1。

## 4. 实施顺序与依赖

当前主线（03C/E已收口）：**RS-03C-R 观察边界修正 → RS-03D 账号失效 → RS-04A 记录/保密存储 → RS-04B Git通道 → RS-05A 受限双向链 → RS-05B 冲突/撤销 → RS-06 开关与状态**。

日常使用主线随后继续：**RS-03F 已验证的平台方案实现 → RS-05C 日常自动应用 → RS-07A/B/C 代表源 → RS-09 体验收口**。RS-08 macOS 在具备真实设备和独立原生写入边界时可单独安排，真实交换依赖 RS-05/06，最终也在 RS-09 汇合。

RS-03E 已证实有条件冷窗口与进程内profile隔离，热候选的跨进程命名身份恢复/删除尚未建立。因此保持03D→04A/B→05A的有限冷链顺序；03F须先过恢复闸门再实施，不把未验证的热接收当成后续成功承诺。热应用仍是必做目标。

RS-03 原来的“平台端口完成”拆成下列子项；RS-04/05/07 同样按可独立验证的结果拆开。受限链路是中间里程碑，热应用与既定代表源仍是剩余交付，不因首条链路通过而勾选整个功能。

### 4.1 剩余活动预算与阶段交付

以下保留从 RS-03C 草稿时点制定的规划基线，并按 RS-03E 的实证更新03F。已完成项仅作成本参照，不再次计入剩余预算；下文另列当前剩余包络。估算包含实现者与主模型的必要审查、平台构建/ART、定向格式、文档和提交，按一个实施者连续推进、主模型审查、重型验证串行估算，单位为分钟，最后一列为小时。

| 任务 | 预研/诊断 | 实现/接线 | 验证与审查 | 机动 | 合计小时 |
|---|---:|---:|---:|---:|---:|
| RS-03C（已完成，原估算） | 60–90 | 45–75 | 30–45 | 15–30 | 2.5–4 |
| RS-03E（已完成研究，原估算） | 90–150 | — | 30–45 | 30 | 2.5–3.75 |
| RS-03C-R 观察边界修正 | 15–30 | 30–60 | 30–45 | 已含 | 1.25–2.25 |
| RS-03D 单插件契约 | 15–30 | 45–75 | 30–45 | 15 | 1.75–2.75 |
| RS-04A 记录/保密存储 | 30–60 | 90–150 | 45–75 | 30 | 3.25–5.25 |
| RS-04B Git通道 | 15–30 | 75–120 | 45–60 | 30 | 2.75–4 |
| RS-05A 有限双向链 | 30–45 | 90–150 | 60–90 | 30 | 3.5–5.25 |
| RS-05B 冲突/撤销 | 15–30 | 75–120 | 45–75 | 30 | 2.75–4.25 |
| RS-06 设置/反馈 | 15–30 | 75–120 | 45–75 | 30 | 2.75–4.25 |
| RS-03F 日常平台实现 | 60–90 | 300–450 | 120–180 | 60–90 | 9–13.5，含恢复闸门；实施条件8–12 |
| RS-05C 日常调度 | 15–30 | 60–90 | 45–75 | 30 | 2.5–3.75 |
| RS-07A Komiic组 | 45–75 | 90–150 | 45–75 | 30 | 3.5–5.5，待材料核定 |
| RS-07B 再漫画 | 30–45 | 75–120 | 45–75 | 30 | 3–4.5，待材料核定 |
| RS-07C CCC存储 | 45–75 | 120–180 | 60–90 | 30 | 4.25–6.25，待材料核定 |
| RS-08 macOS | 90–120 | 180–300 | 90–150 | 45–60 | 6.75–10.5，待原生预研核定 |
| RS-09 体验/资源 | — | 30–60 | 90–150 | 30 | 2.5–4 |

预算依据是本项目已经出现的实际成本：一次定向 ART 通常需要构建、安装、运行和收尾，多次有效红绿及原生归因不能再按纯编码时间估计。这里的区间是安排依据，后半段有平台/材料前提，并非已经验证的工期保证。

RS-03C 已完成；RS-03E 原批准上限3小时45分钟，按本批结论提前收口。本轮审查将本机观察修正排在下一项，随后 RS-03D 复用既有 APK 回调链。机动覆盖范围内普通夹具修正、一次必要修复复审和收尾，不用于自动展开下一任务。

从 RS-03C-R 至 RS-05A 首条真实双向冷链，按上表顺序合计12.5–19.5小时。再完成冲突/撤销和两端开关，首个用户可控里程碑合计18–28小时。全部剩余条件估算合计49.5–76小时，其中预研/诊断7–11.5小时；这不是日历交付日期或自动支出授权。机器不可用、下载/授权等待单列，实际预研、失败构建和夹具排查计入活动时间。后续恢复闸门及材料预研结束后再校准对应实施预算，避免把未知方案反复作为短时收尾追加。

### RS-01 — 收好当前策略与设置页草稿

- [x] **结果**：已有代码形成一个可继续使用的提交，默认开启策略进入真实 runtime；插件设置页重进、取消与失败重试可正确工作。
- **输入**：原 SB-08、SB-07 的策略与 UI 草稿，已收口结果见 §6。
- **工作**：先定位 `SourceSessionExchangeRuntimeTest` 当前断言与 `SyncRuntime` 调用点，完成 Password/None、材料设备绑定、共享别名关闭及 lease 失效行为；核对偏好持久化能力和已有 UI 草稿。沿用现有对象与测试入口。
- **验证**：该 runtime 类5个方法，以及本次修改影响到的策略、偏好或 UI 用例。Password空间按顺序 reconcile→exchange，None空间只同步书籍；关开或catalog变更使旧lease失效；UI重进不丢权威值，取消不发认证请求，失败可再次操作。
- **完成边界**：对当前差异做必要格式检查和审查，保留仍适用的已有结果；提交草稿。此项不实现新协议、远端会话文件或全部站点adapter。

### RS-02 — 完成 Windows 应用内网页登录的用户闭环

- [x] **结果**：用户从作品详情或图源页打开内置网页，登录后返回，原受限请求可用；普通浏览返回不自动刷新其他业务。
- **输入**：现有 `DesktopSourceBrowserEntryRuntime`、`DesktopSourceBrowserController`、`WindowsSourceBrowserSession`、页面入口和 Cookie 事务；原 SB-03。
- **工作**：将当前 supported/unsupported 网络上下文与 UA 行为核对到实际调用方，补齐确有差异的源请求和网页行为；用隔离完整应用验证登录、返回、清除、错误反馈、焦点。已有历史/清除/请求封闭实现直接复用。
- **验证**：现有 `SourceBrowserEntryWiringTest`、`SourceBrowserUserAgentBindingTest`、`SourceBrowserNetworkContextTest` 中受影响用例，加一条真实窗口→登录→应用受管HTTP恢复路径。改查询或离页后旧恢复不执行；清除此站后旧窗口/响应不恢复旧Cookie。
- **完成边界**：记录当前支持的 Direct/System/HTTP代理及其他上下文限制，得到可体验的 Windows 入口。实体IME、资源最终比较集中到 RS-09。

### RS-03A/B — 已提交的平台基础

- [x] **RS-03A 属性读取与受管 HTTP**：复用 `70a9a2b21e`、`9d84015e4e`，含真实表单、受管 HTTP、完整属性及不支持材料拒收的定向证据。
- [x] **RS-03B 冷生命周期持久 patch**：复用 `cf90ed91e8`，含实际 401→200、补偿、取消、profile/客户端边界和 Prepared 检查点恢复。支持范围以 §3 和设计 §5.1 为准。

### RS-03C — Android 本机会话变更与撤销输入

- [x] **结果**：真实本机登录、明确删除/退出及过期能向同步层提供不同的有界事件，已有本地 Cookie 保存行为不变。
- **先预研/归因（60–90分钟）**：读取固定 `io.github.kevinnzou:compose-webview:0.33.6` 实现及实际 factory/dispose/父子页切换调用，沿生产入口追踪 native peer 所有权。用隔离的基线与当前草稿执行同一最小父页→子页→关闭场景，保留真实回调顺序、原peer/DOM、请求次数与观察屏障证据，区分产品缺陷、既有行为与夹具问题；同时确定销毁失败由哪个仍存活的owner承接恢复。
- **研究产出与停止点**：在本计划 §6 记录复现输入、基线/草稿结果、已证实原因或尚不能区分的假设、最小修改位置及原验收。90分钟仍无法归因时交付这些证据和下一项具体实验，不开始重写网页宿主，也不以调整等待时间继续消耗实现预算。若基线同样失败，明确其对本任务的影响及修复归属，保留父页面/DOM保活要求，不能单靠排除用例收口。
- **工作**：沿现有 Jar/受管 HTTP、WebView 返回和宿主清除入口记录 scope dirty、本机操作代次及可信删除事实；采集仍从系统 CookieManager 读取。首条样本限定一个声明 host 的单个持久认证 Cookie；账号未知保留 Unknown。HTTP 不完整来源保持能力限制，不在本项放宽冷导入资格。
- **针对当前草稿的实现（45–75分钟）**：按归因结果修父页面恢复或无效夹具，并补真实页面退出后的失败承接/重试。保留已通过的事件环、已核验删除事实、未知writer本地兼容和系统Cookie权威；不在此批加入新客户端证明协议或热导入。
- **验证/审查（30–45分钟，另含机动）**：对当前未通过的父页面保活和真实退出后恢复取得有效红绿，再复验改变的网页、CF或Jar接线；表单/HTTP→dirty、删除与过期/401区分、旧采集失效的既有证据在未受影响时沿用。涉及生命周期/异步与数据保全的部分由未实施者审查，不重跑完整模块。
- **完成边界**：交付供 RS-05 使用的事件/采集契约并提交，不含远端传输、插件账号适配、热导入或通用跨 URL 原子快照。

### RS-03E — Android 平台应用可行性预研（提前执行）

- [x] **研究结果**：在投入正式交换之前，分别给出冷启动接收可行性和一个日常热应用候选的实证结论；本项完成不等于热应用已实现。
- **预研（90–150分钟）**：先沿真实 App 初始化、空间解锁、普通请求、WebView 创建和 inbox 应用的顺序验证冷端口是否有真实准入窗口。再选择一个候选，验证收到新会话时旧网页/未读响应仍可能写入的场景；候选须保持系统 CookieManager 权威、本地登录及恢复语义，并注明 UA/代理/profile 限制。原型使用现有本地服务器和隔离 ART，prototype coding计入预研。
- **验证/审查（30–45分钟，机动30分钟）**：真实请求使用确定的新组，迟到写入不能复活旧组，至少一条失败/恢复反例；不能用destroy、空窗口计数或重建Helper证明存储静止。冷时序和热候选的证据分别成立，不用一个替另一个。
- **产出/决策**：将调用时序、原型/日志入口、支持条件、反例和剩余限制写入设计 §5.1，核定 RS-03F 的具体范围与预算。冷可行则先有限链；仅热可行则提前03F；都未证实则给出下一项最小技术问题和成本，不进入05A的成功承诺。预研到上界交付结论，不自动遍历多个候选或实现通用框架。

### RS-03C-R — Android 本机清除并发与导航容量

- [x] **结果**：A 站清除不因无关 B 站的 host-only 写入而失败；在一次网页访问内重访已记录的第 16 个 host，仍能继续观察。
- **审查基线**：`bdbd07999f`。原 RS-03C 的 23 项 JVM、23 项 ART 及 RS-03E 的 4 个研究入口保留原范围。两个新增反例来自生产调用和条件分支的静态审查，尚无设备现场复现。原 19 项已完成 6 项，含 1 项研究；本修正单列后共 20 项，余 14 项。
- **实现与验收**：按[实现设计 §5.1](../architecture/source-browser-and-session-sync.md#51-数据契约)分两步取得行为红测，再分别修正失效范围与容量判断。第一步走真实 Jar/宿主清除入口，覆盖无关 host 成功与相交操作抑制；第二步走生产导航观察，覆盖 16 个 host 的重复回调及真正超界。复验所改的清除、观察契约和定向格式。无需重新验证父子 WebView 生命周期或热 profile。
- **预算**：15–30 分钟确定可控交错与触发点，30–60 分钟修正，30–45 分钟定向验证和审查。

### RS-03D — 一个 Android 插件的改账号失效契约

- [x] **结果**：再漫画当前固定产物在真实 Android 运行时修改账号后，旧认证材料和旧采集尝试不再被当作新登录发布。
- **工作**：复用现有正式 APK、插件偏好存储与宿主回调；绑定实际 Source/存储 owner，接 RS-03C 的操作代次及既有材料策略。按该插件实际认证结果识别新登录，不泛读全部 Preferences。
- **验证**：真实设置回调→实际存储→认证请求；改账号后旧材料失效，取消/失败不生成成功新 epoch，本地重新登录仍可使用。Desktop 未受影响的固定产物证据沿用。
- **完成边界**：一个插件的一条 ART 契约，不重新建立 APK→JVM 转换链；其他插件和跨端 token 应用属于 RS-07B。

### RS-04A — auth-v1 记录与保密存储

- [x] **结果**：Session/Revoke、因果 heads、水位和加密 outbox/inbox 可重启恢复，为真实消费者提供持久接口。
- **工作**：按设计 §10–12 固定版本、scope 标识、AAD/子密钥及容量；复用空间密码和现有 AEAD，按实际需要在唯一 SQLDelight schema 增加密文/安全引用。跨端 inbox 与 native 补偿 journal 职责分开。
- **验证**：真实存储迁移/重启/事务失败，Password 往返、None 零秘密输出、错误 key/篡改/超限拒绝；Session/Revoke 乱序及压缩保留撤销水位的共享契约。
- **完成边界**：codec、存储接口及必要安全审查，不接 Git、不写平台 Cookie；session-only 的生命周期规则仍按设计保留，首条持久链路不消费这类记录。

### RS-04B — 独立 auth Git 通道

- [x] **结果**：复用真实 transport 发布/接收 RS-04A 密文，书架及旧客户端读写保留 auth 文件。
- **工作**：实现 `.mihon-sync/auth-v1/` 的有界 index/current heads 和恢复上传；统一在实际最新 tree 上协调普通/auth 发布，复用现有 ref 竞争处理。
- **验证**：MockWebServer Git 协议测试覆盖上传重试、竞争、旧协议真实解码/回写、未知文件保留、坏 auth 隔离且书架继续；共享网络/授权故障仍正确报告。
- **完成边界**：可被 RS-05 调用的 transport，不表示接收设备已登录；不扩展普通阅读事件类别或建立永久逐 Cookie 日志。

### RS-05A — 首条受限的真实双向链路

- [x] **结果**：Windows 与 Android 各自登录后能将同一有限会话送到另一端，目标端实际请求从 401 变为 200。
- **前置/工作**：接 RS-03C/D、RS-03E 已证实的应用条件、RS-04A/B 与已有策略、Desktop 平台事务；用正式 `SourceSessionExchangePort` 替换相应受支持范围的 Unsupported，接真实 DI/调度。样本为声明单 host、一个 host-only 非分区持久 Cookie，目标已有身份时不静默覆盖。采集版本、lease、本机代次在副作用前复核；远端应用不回流。
- **用户开放顺序**：本阶段由隔离实例和受控图源验收正式接线；面向用户的首个默认交换候选在 RS-05B 和 RS-06 一起具备后交付。账号输入、密文与平台收据的交接按[实现设计 §9.4](../architecture/source-browser-and-session-sync.md#94-从本机账号变更到首条跨端请求待实现)。
- **Android 接收**：先建立真实启动时序：解锁/接收→重新校验 inbox 与本机条件→调用冷端口。当前进程不再可导入时，保留加密待处理项并明确区分 NeedsRestart 与 NeedsAdapter；重启也须重新检查，不能把待处理显示为已应用，不能自动结束用户进程。
- **验证**：两个隔离 profile、两个真实平台 port、本地认证服务和真实加密/Git fixture，分别验证两个方向 401→200；Android 至少一条保留 app data 的进程重启接收路径。书架继续同步；关闭/空间切换后迟到尝试不发布、不应用，重复接收不重复写或反向上传。
- **完成边界**：有受限链路和准确反馈；实际时序若推翻 RS-03E 的结论，保留未完成并重查该假设，不把调用 RecordingPort 计作贯通。此里程碑不承诺已打开网页后的自动应用。

### RS-05B — 冲突、退出与离线重放

- [x] **结果**：受限链路中不同账号不被自动拼接，明确退出后离线旧材料不能复活。
- **工作**：将已定义的因果/epoch/Revoke、去重和压缩水位接到真实消费者；用户选择整组会话，应用失败沿平台 journal 恢复并保留待处理结果。关闭开关与撤销账号分别处理。
- **验证**：两端并发账号→待确认→选择后实际 HTTP 身份；明确退出→离线旧 head/旧数据库恢复→仍拒绝；新登录与撤销并发、纯过期、失败重启及远端应用不回流。共享状态机加受影响平台集成，不复跑未改的平台基础矩阵。
- **完成边界**：真实平台结果与待处理控制接口；完整确认 UI 在 RS-06，不能在 UI 完成前默认替用户选择。

### RS-06 — 配置、设置与图源开关

- [x] **结果**：两端用户都能控制登录态同步，并知道该源当前是否真的可以同步。
- **输入**：RS-01持久化偏好、RS-05A/B真实消费者、共享SyncPanel UI；原 SB-13/14。
- **工作**：同步首次配置和设置都提供默认开启总开关；图源宿主设置提供默认开启每源开关，无插件设置页的源也可进入。展示保护、锁定、能力、冲突和传输结果，明确区分已接收/待重启/需适配/已应用；保留本机清除/跨端退出的区别。
- **验证**：真实Compose/Android UI操作→controller→偏好→实际exchange门禁：默认true、取消配置、保存失败、关闭与重开、None空间提示且书架继续；共享别名关闭对上传和应用均生效。冲突选择及退出确认验证实际会话结果。
- **完成边界**：用户可体验受限 Password 链路，Android 冷导入限制可见；已有 None 空间保留开启偏好并提供现有新建/切换保护空间路径。这里不宣称热应用已完成。

### RS-03F — 实现已验证的 Android 日常应用端口

- [ ] **结果**：在 RS-03E 证实的条件下，已使用过本地登录/普通请求的应用也能接收会话，而非永久失去导入资格。
- **工作**：仅实现已选平台策略、生命周期和失败反馈；复用现有 journal/协调者或按实证调整 adapter，保持未知客户端和不支持材料的明确能力边界。domain/多 host 与特殊材料的扩展分别归 RS-07A/C。
- **验证**：真实 App/WebView/HTTP 接线的热接收→请求使用新会话；旧响应/网页迟到写入不复活旧组；失败/取消/恢复，以及被改变的本地 ABI/profile 路径。未受影响的冷导入证据沿用。
- **03E 后的恢复闸门（60–90分钟，未授权支出）**：当前133的profile枚举/非创建读取/直接删除跨进程未通过，不能靠getOrCreate读到旧值认定命名身份耐久。先以同一候选的真实跨进程ART验证注册元数据、native材料及scope身份关联和确切删除；原生Cookie只读、无导航WebView及主队列idle的已有否证直接复用。没有通过则交付最小技术问题与平台方案调整，不进入未经验证的production激活；这不是自动再试多个候选。
- **通过闸门后的实施分解与预算（合计8–12小时，连同闸门9–13.5小时，未授权支出）**：这是同一能力的三个实现面，不把未完整接线的组件分别勾为用户能力。①持久路由/激活3–4小时：声明单host/scope到native profile代次，复用Prepared/补偿概念，明确激活前后崩溃/取消、旧权威保留与启动恢复；真实存储与ART证明选定profile和值一致。②HTTP/观察2.5–4小时：production Call从请求到body/trailer完成固定profile，guard/dirty/采集及精确clear按同一身份接线；真实迟到响应及未知扩展/裸default入口证明新组不被污染，保留本地ABI行为与明确能力拒收。③网页/保全2.5–4小时：Activity/sharedContent/CF在其他WebView操作前选profile，旧页面明确退役/重开反馈，未迁移host继续default；真实UI/native请求及失败恢复覆盖localStorage不自动迁移、跨host/Domain限制、退役代次数量上限与跨进程清理，退出/清除不得遗漏旧代次或虚称已擦除。每面含对应focused验证，最终端到端与独立审查共同收口；不把研究NativeJar接入后直接作为完整端口。

- **完成边界**：单 host 持久样本的日常平台能力，未证明的来源继续保留限制；不顺带重写同步协议或全部插件客户端。

### RS-05C — 日常自动同步接线

- [ ] **结果**：RS-06 的默认开启设置在受支持源上覆盖启动与日常同步，登录后返回、收到远端会话后的反馈与实际使用一致。
- **工作/验证**：将 RS-03F 接入现有正式消费者与调度，复用 RS-05A/B 的加密、策略、撤销和去重。通过真实 UI/调度→两端平台请求验证：两端分别已使用过 WebView/HTTP 后仍可双向应用；本机较新操作优先，关闭开关后迟到任务无副作用。
- **完成边界**：首条日常持久 Cookie 链，不包含新站点材料类型；受限与日常模式在能力状态中准确区分。

### RS-07A/B/C — 分材料类型完成代表性中文图源

- **每源先预研**：使用表中独立时间读取固定插件的真实认证/存储路径，确定可迁移材料组、账号识别、有效期及平台缺口；产出该源的输入/输出、一个可推翻方案的测试和实际实施范围。需要新增 session-only 能力、存储所有权或 profile 迁移时，先核定对应 adapter 方案及预算，不能把这些机制隐含在一条站点回归里。
- [ ] **RS-07A Cookie 组（Komiic）**：按当前固定产物的实际认证材料定义完整组与账号策略，补 domain/多 host 等实际需要的能力；若材料包含 session-only，按设计 §10 的短时交付及非持久限制单独实现，不能改造成持久 Cookie。验证组不跨账号拼接、两向使用、过期与退出。
- [ ] **RS-07B 插件会话（再漫画）**：接 RS-03D 的真实回调/存储及 RS-05C/06，按声明只迁移允许的凭据；真实两端插件登录、失败、改账号、设置重进和退出验证各自平台权威值与请求身份。其他已通过的固定产物结果保留。
- [ ] **RS-07C 站点存储（CCC）**：仅按声明 origin 处理 localStorage accessToken，接平台存储、账号组、清除与恢复 adapter；两向请求和退出验证包含 Cookie/令牌组合的一致性，不能泛导出浏览器全部站点存储。
- **共同完成边界**：三项分别提交、按其新增材料/平台能力定向验证；产物版本/签名/hash 沿用已有记录，公开站点人工体验独立记录。设备绑定材料（含 cf_clearance）仍为本机；旋转 refresh token 只有明确协议支持才纳入。遇到代表源缺能力须保留具体缺口，不能替换成简单样本后宣称整项完成。

### RS-08 — macOS 浏览器与平台会话适配

- [ ] **结果**：Mac有与Windows相同的应用内入口和返回体验，可参加同一套登录态同步。
- **前置**：RS-02统一入口接口稳定；可以与RS-04起的共享交换工作独立推进，真实跨端验收依赖RS-05A/B与RS-06，日常行为对齐RS-05C。
- **先预研（90–120分钟）**：确认真实Mac与工具可用，最小窗口→WKHTTPCookieStore→受管HTTP往返，以及关闭/持久profile/当前代理能力；依据真实结果固定原生adapter边界与实施预算。机器不可用单列环境等待，不在Windows上累计“Mac已验证”结果。
- **工作**：WKWebView/WKHTTPCookieStore、AppKit线程、独立数据目录、网络能力与profile生命周期；沿用共享DTO、Cookie合并、恢复与同步业务。使用当前平台支持的代理API并展示真实能力。
- **验证**：Mac真实窗口、本地HTTP/HTTPS/代理登录→返回→请求、取消/清除/重开；与另一端至少一条完整会话交换。走项目现有macOS原生验收入口和候选打包链。
- **完成边界**：目标Mac架构和系统版本有实证；不能由Windows结果替代。实际机器或平台能力不足时保留具体未完成项，可继续其他独立任务。

### RS-09 — 体验、资源与交付收口

- [ ] **结果**：提供当前功能的可体验候选及清楚的双端/平台支持范围。
- **前置**：RS-01/02、RS-03A–F、RS-04A/B、RS-05A–C、RS-06、RS-07A–C、RS-08；受限链路候选可提前单独体验，不能据此关闭本项。
- **工作**：集中走作品/图源登录、返回、开关、双向同步、冲突和退出路径；比较同构建条件下的包体、首次打开、内存/句柄、关闭稳定期及正常阅读体验。更新本功能维护说明与实际能力证据。
- **验证**：复用逐任务定向结果，补一条每平台的完整用户链与已有设计资源场景；候选使用preview/Android项目产物入口，原生库版本、架构与源码清单可追溯。
- **完成边界**：逐平台说明已通过、限制和缺口。日常候选与正式发布仍分开；没有新增理由不补跑全部模块。公共说明在用户验收后更新。

## 5. 验证安排

每项测试都围绕上述结果，先证明缺失行为，再实现并复验该范围；共享Cookie/协议/保密存储在被下游使用前完成必要独立审查。既有通过结果在输入和行为不受影响时沿用。共同遵循项目验证与构建指南，本计划不再重复一套执行规章。

RS-03C 从现有 Android Cookie instrumentation、真实 WebView/HTTP 与清除调用方选取用例；RS-03D 使用原插件 APK 的 ART 入口。策略/租约变更才补 `mihon.data.sync.SourceSessionExchangeRuntimeTest` 的受影响方法。RS-04A/B 分别覆盖存储与 Git，RS-05 才验证两端真实链路；平台方案原型、格式失败与产品行为失败分别记录。

每项的完成单位是上文结果及其真实接线，边界外的新机制进入对应后续项。活动预算按 §4.1 分开记录预研、实现、验证/审查及机动；用已交付行为和未决技术问题报告进度，不将研究耗时隐藏为等待，也不将条件估算当成下轮必定完成。共同执行规则沿用项目指南，Gradle 使用既有 coordinator；§6 只追加结果、提交、定向证据和剩余边界。

## 6. 后续记录

最初计划重排轮只核对代码、Git状态和历史日志，没有修改产品或重新验证其行为。原SB-01/02/06完成状态及SB-03/07分段通过状态保留，SB-08后续收口见下文RS-01。新任务完成后记录：任务、用户可见结果、实现commit、实际定向验证和剩余平台边界；详细历史仍在原roadmap。

### RS-01 — 策略入口与设置页草稿收口（2026-11-16）

- 接手基线 `7afd915aee` 与当时的策略、偏好、runtime 及插件设置 UI 草稿。首次 `rs01-runtime-red-20261116` 仍为5方法1通过4失败；其中三项受密码配置完成时自动同步的夹具 trace 污染，隔离配置后保留原5项语义。设备绑定材料未被真实 stage 拒绝是生产缺陷。后续有效红测另确认 None 仍枚举端口、拆分组未过滤、材料/声明变更未撤销 lease、短时材料过期、owner取消、空串偏好，以及连接检查挂起期间策略/catalog变更的缺口；对应 `rs01-runtime-safety-red`、`rs01-ephemeral-red`、`rs01-review-red`、`rs01-suspension-red`、`rs01-catalog-suspension-red` 的 `-20261116` 日志均保留在 `.gradle-coordinator/`。
- 当前真实 runtime 在 Password 空间执行策略→reconcile→exchange，None 在候选枚举前停止会话阶段且书籍继续同步。可迁移成员经实际过滤；旧 lease 绑定完整准入元数据与获准成员，关开、catalog替换、时限、取消和阶段返回均不能恢复旧准入。最后一次可挂起连接检查位于 catalog、偏好及材料快照读取之前。偏好使用现有平台存储的耐久提交，只有缺失键才默认开启；旧 false 保留，损坏/提交失败要求修复。维护边界见设计 §9.3。
- 最终组合证据由主代理核对7份XML，共 **52个平台/用例组合，0失败/错误/跳过**：runtime11（`rs01-final-runtime-format-20261116` 最后补验，40秒）、JVM策略13+偏好9、Android共享策略13、真实插件UI3（`rs01-focused-final-20261116`，1分58秒）。Core Desktop耐久提交1、Android耐久提交2在该组合命令中复用未变输入的 Gradle 缓存结果，XML时间为09:49Z；其余41项之外的runtime最终11项按最后补验替换，未声称最终代码重新执行全部52项。UI覆盖再漫画设置重进/取消保持权威值，以及当前/历史哔咔错误凭据后再次请求恢复。
- 19个本批Kotlin文件定向ktlint格式与检查通过，`git diff --check`通过。主代理未实施目标部分，独立审查策略、耐久写入和挂起失效边界，相关红绿修正已关闭。改动超过初始文件/行数估算，仍内聚于已有草稿的共享准入、两端耐久偏好和设置页回归，没有新增协议、远端会话文件或站点adapter。
- 本节与实现、测试同批提交，提交可由本节 Git blame 定位。未执行完整模块/全量、正式构建、体验打包或桌面输入；无推送。生产端口仍为 Unsupported，**不表示已实现跨端会话传输或用户验收**。下一项 RS-02。

### RS-02 — 完整应用本地登录夹具与 Windows 体验（2026-11-16）

- 基线 `f63b50d7c1`；沿用原入口、Controller、WindowsSession、Jar和恢复链，没有修改已正确的浏览器/UA/代理核心。新增的TestMode夹具在独立profile内显式prepare后注册本地HttpSource，固定401→网页表单→HttpOnly持久Cookie→受管HTTP200；仅暴露计数及UA匹配状态，普通profile拒绝使用，停止时撤销注册。维护入口见 `docs/automation/TEST_GUIDE.md` 的“Windows 图源本地登录夹具”。
- `rs02-fixture-red-20261116` 两项真实HTTP路由缺失404失败后最小接入；`rs02-fixture-green-20261116` 两项通过。`rs02-focused-20261116` 六类 **24项0失败/错误/跳过**（39秒）：Fixture2、EntryWiring2、UserAgentBinding7、NetworkContext5、RecoveryIntegration5、CookieClearHttp3。`rs02-native-ua-20261116` 隐藏的真实ComposeWindow/WebView2/受管HTTP两项通过（28秒）。6个Kotlin文件定向ktlint format/lint与diff检查通过，主代理独立审查了profile/路由/DI/关闭边界。
- 日常开发预览 `20261116T114813Z-9a469956` 构建及production扩展运行时检查PASS，未分配正式版本；EXE位于 `app-desktop/artifacts/preview/windows/20261116T114813Z-9a469956/Mihon-Desktop-0.11.24.10.f63b50d-unpacked/Mihon Desktop.exe`。manifest标明基线加dirty输入，production源码摘要 `528c575e1e5abf866222b10e5dadde6c71fb4716b8fb74a843c766ac8b433924`，包括新增fixture与routes；不是主干包。CDS工具不可用时脚本沿用既有fallback，不影响预览构建通过，只缺启动优化。只读预检候选、显示路径容量和普通输入桌面通过；native-tool/实际交互在该预检仍为NOT_RUN，不能据此宣称已验收。
- 可见完整应用体验 **PRODUCT_FAIL，RS-02保持未完成**：本轮独立profile经真实guard prepare200后，通过正常图源列表点击 `RS02 Local Session`，真实请求得到401；点击页面“登录”后出现错误对话框 `DesktopUiDependencies is not provided`，没有进入网页。最终计数 unauthorized=1、authorized=0、logins=0、pages=0、httpUaMatches=true。因此网页登录、返回后200、普通Browse零刷新及焦点返回均未验收，不能用前述26项定向通过替代。原始记录 `.gradle-coordinator/rs02-visible-result-20261116.json`，应用crash report在同目录 `rs02-visible.stderr.log`；错误是已观察现象，具体缺失接线位置尚待失败测试定位。
- 已停止后续原生输入，以实际候选的 `/test/shutdown` 返回202正常关停，精确PID27416已退出；没有遗留本批应用/辅助进程。按Windows桌面归还规则结束本轮，下一轮从这个完整应用CompositionLocal/窗口接线故障继续TDD，复用本批夹具和仍有效的证据；不重复完整模块/全量。本批夹具、定向测试及失败记录同提交，提交可由Git blame定位，未推送。
- 正式传输、Android、Mac、完整站点storage清理及全URL/跨重启UA身份继续保留各自边界。当前Direct与明确支持的System/HTTP代理形状沿用已有实现；SOCKS/DoH/不等价源客户端失败封闭，不静默直连。此预览是可复现故障的开发候选，不是已完成RS-02的体验交付。

### RS-02 — 完整应用 owner 依赖接线修复（2026-11-16）

- 基线 `b2451094ea`。已定位上一轮异常：Main将 `DesktopSourceBrowserRuntimeHost` 放在 `OwnerUiDependencies` 外，浏览器窗口内的 `DesktopTheme` 无法取得该owner；旧原生UA测试手工包provider，遗漏这个生产根边界。先将原错误挂载原样抽为 Main实际调用的 `DesktopOwnerUiContent`，取得 `rs02-owner-context-red2-20261116` 同一missing依赖堆栈的真实双窗口失败，再仅将浏览器宿主和主内容纳入同一owner provider。Window/RuntimeHost、浏览器引擎、Cookie事务和恢复策略未改。
- 首轮 `rs02-owner-context-red-20261116` 因主窗口visible=false而没有驱动子窗口状态重组，只得到等待超时，不计作有效产品红。正式回归使用屏幕外、不自动激活的真实主ComposeWindow挂载生产根函数，浏览器窗口保持隐藏；不在测试额外补provider。验证浏览器主题实际读取相同owner偏好、主窗口主题更新、真实返回控件和窗口清理；不把它描述为浏览器Surface动态像素验证。
- `rs02-owner-context-green-20261116` 单项通过；`rs02-owner-focused-20261116` 最终 **8项0失败/错误/跳过**（33秒）：真实owner双窗口1、入口2、原请求恢复5。主代理独立检查Main生产调用点和测试，无阻塞修正。新增测试ktlint通过；Main与HEAD的11项既有格式诊断逐项相同，修改段无新增，未重排无关代码；`git diff --check`通过。未受影响的先前RS-01和RS-02定向证据保留，无完整模块/全量。
- 新开发预览 `20261116T120427Z-615407b3` build/sourceIntegrity/productionRuntime PASS，未分配正式版本。EXE为 `app-desktop/artifacts/preview/windows/20261116T120427Z-615407b3/Mihon-Desktop-0.11.24.10.b245109-unpacked/Mihon Desktop.exe`，manifest记录基线加dirty修复，production源码摘要 `b6218fadb609dcb2f6d2ed5d74da40ca1622cb5c0faec2abd8bf24b3bc1709bd`；不是主干包。CDS工具仍按既有fallback跳过。headless真实guard/prepare200、计数全0、无Cookie，shutdown退出0；只读预检候选/显示容量/普通输入桌面PASS，实际原生交互仍待单独验证。
- 本轮可见原生 **PRODUCT_FAIL，RS-02仍未完成**：正常图源页401→点击“登录”，没有再出现missing依赖异常，但随后弹层提示“无法打开登录页面”，工具未枚举到网页窗口。最终计数 unauthorized=1、authorized=0、logins=0、pages=0、httpUaMatches=true。网页登录、返回200、普通Browse零刷新、Cookie清除取消/确认、焦点返回均未通过本轮验收；缺失依赖的修复和8项定向通过不替代这些要求。当前只证实打开失败，具体原因未确定，下一轮以这条真实调用链补失败测试定位，保留本次owner修复。
- 原始结果 `.gradle-coordinator/rs02-owner-visible-result-20261116.json`，本轮日志为同目录 `rs02-owner-visible.stdout.log` / `rs02-owner-visible.stderr.log`。已停止后续输入，候选 `/test/shutdown` 返回202，精确PID32680正常退出，无本轮残留进程。按Windows桌面归还规则结束本轮；实现、测试和本节同批提交，提交可由Git blame定位，未推送。下一项仍为RS-02。

### RS-02 — 生产浏览器原生资源打包修复（2026-11-16）

- 基线 `148e68f574`。已证实上一轮预览的 `app/resources` 缺少浏览器DLL，生产loader在创建profile前返回NativeMissing并映射为Unavailable；旧native测试指定专用构建目录而未覆盖分发输入。原失败profile只有空journal锁，无Cookie/未完成record/receipt，未发现持久屏障残留；未用换profile规避问题。
- 新增真实fixture源注册→401→DI factory/ticket→EntryRuntime→生产owner窗口→原生Cookie→返回→原query200回归。专用资源下基线通过（日志key `rs02-full-login-chain-red-20261116` 名为red但实际为绿，不计作失败证据）；清除专用override、改用与生产appResourcesRootDir同源的汇总目录后，`rs02-packaged-login-chain-red-20261116` 返回BrowserRejected(Unavailable)、controllerFailure=Unavailable、jar=Ready，零网页请求，取得有效红。
- 最小修复沿用现有 `prepareReaderMinizAppResources`，增加浏览器桥构建依赖并汇入其DLL、来源JSON与许可证；保留历史命名及reader资源路径。修复绿 `rs02-packaged-login-chain-green-20261116`；最终 `rs02-package-focused-final-20261116` **3项0失败/错误/跳过**（23秒，OwnerContext2+RuntimeWiring1），Kotlin及Gradle定向格式、diff检查通过。主代理独立复核构建依赖、生产目录和完整登录回归，无阻塞修正；未运行完整模块/全量。
- 新预览 `20261116T122007Z-04094c72` build/sourceIntegrity/productionRuntime PASS，基线加dirty打包修复，production源码摘要 `352f96c6ba9b3535a5ca051dad0f2437f56db4ebe8498b55d18d91322db97261`。实际EXE为 `app-desktop/artifacts/preview/windows/20261116T122007Z-04094c72/Mihon-Desktop-0.11.24.10.148e68f-unpacked/Mihon Desktop.exe`。主代理独立确认实际包有浏览器DLL/build.json/license，DLL SHA256 `9904a01df816b44d4b4d9c8cf0b9a2ba97b512631acc0f3585231c3a13e2f33e` 与来源JSON一致，reader-miniz原资源保留；CDS仍走既有fallback，无正式版本分配。旧profile headless启动/guard/prepare及shutdown退出0，无Cookie；只读候选/显示/输入桌面预检通过，原生交互仍待实际执行。
- 本轮可见原生已通过：沿原失败profile在正常图源列表进入401页面，真实打开内置网页、提交固定本地表单后返回，原受管HTTP恢复200并显示 `RS02 Local Session restored`；浏览器与HTTP的UA均匹配。随后普通Browse打开→以Escape返回，authorized计数保持1、页面保留作品卡片，没有自动刷新。返回后主窗口重新处于活动状态；逻辑触发器焦点尚未单独断言。
- 首个较长登录尝试出现既有“登录超时”；随后新短尝试一次表单提交后立即返回成功，未改超时参数。最终logins=3包含超时尝试中的两次显式提交，不将其解释为自动重复认证。分阶段真实计数见 `.gradle-coordinator/rs02-package-visible-states-20261116.jsonl`。
- **仍有PRODUCT_FAIL，RS-02保持未完成**：在已登录的普通Browse窗口点击“清除此站Cookie”，工具栏变暗进入模态状态，但网页内容区域没有可见确认文字/按钮；补充两次观察仍相同，工具也未枚举到单独确认窗口。未点击不可见的确认位置，取消/确认清除均未验收；具体显示/合成原因待失败测试定位，不能把场景级确认测试通过当成重型Canvas窗口可见证明。真实站点、跨端传输及此前列出的UA/storage边界仍保留。
- 已停止后续输入，`/test/shutdown` 返回202，精确PID37680正常退出。原始结果 `.gradle-coordinator/rs02-package-visible-result-20261116.json`；最终 unauthorized=1、authorized=1、logins=3、pages=7、两个UA布尔值true。按Windows桌面归还规则收口；本批打包修复、测试及证据同提交，未推送。下一轮从可见清除确认层及逻辑还焦继续RS-02。

### RS-02 — 原生画布上的确认可见性与还焦（2026-11-16）

- 基线 `fe9212b019`。真实WGC红测 `rs02-clear-compositor-red-20261116`（以及等待合成稳定后的red）证实：确认语义节点存在，实际中心仍是原生测试页红像素。仅隐藏Canvas的试验只让该区域变黑，文字像素断言仍失败，不计作修复完成。最终在保留外层页面布局和同一SwingPanel/Canvas节点的前提下，确认模态期间临时把Interop节点尺寸降为0、隐藏peer并撤销旧focus intent，取消恢复；没有移除组件、重建引擎、增加窗口、改隐私所有权或全局renderer开关。
- `rs02-clear-compositor-green2-20261116` 与 `rs02-clear-real-entry-focus-20261116` 通过，主代理独立检查代码并实际读取确认PNG，文字/按钮完整可见。最终 `rs02-clear-focused-final-20261116` **10项0失败/错误/跳过**（32秒）：真实WGC/图源入口还焦1、owner/完整登录2、ClearControls4、CookieClearHttp3；3文件定向ktlint及diff检查通过。真实SourceBrowse/globe前置Focus成功，普通Return无额外catalog请求且原入口Focused；取消恢复同session、Canvas对象、HWND与viewport，no-store页不重载，HTTP保持200；确认后HTTP401且入口仍Focused。没有新增生产focus逻辑。
- 像素证据在 `app-desktop/build/reports/source-browser-clear-compositor/1794833484376/`（before/confirmation/after-cancel PNG），使用项目既有WGC helper，仅本次owned窗口、屏幕外不抢焦点。维护边界及准备入口见设计§5.4和Test Guide；未运行完整模块/全量。
- 新预览 `20261116T125337Z-aef1c931` build/sourceIntegrity/productionRuntime PASS，基线加dirty互操作修复，源码摘要 `dc3a23337123360d2645c3e7e5581d4126924c042ae8a57d9d12d57308a044f8`。实际EXE为 `app-desktop/artifacts/preview/windows/20261116T125337Z-aef1c931/Mihon-Desktop-0.11.24.10.fe9212b-unpacked/Mihon Desktop.exe`。无正式版本分配，CDS既有fallback；原已登录profile的Cookie文件在headless health/prepare/state/shutdown前后hash相同，未认证或改Cookie，退出0。只读候选/显示/输入桌面预检通过，原生交互仍待最后单独验证。
- 本轮可见原生验收 **PASS，RS-02收口**：从正常图源入口打开普通网页，清除确认文字和按钮实际可见；取消后页面恢复，返回没有自动查询，显式查询仍为200（authorized从1增至2，pages保持1）。再次打开网页并确认清除，正常返回主窗且没有自动查询；显式查询显示“需要登录（HTTP 401）”。最终 unauthorized=1、authorized=2、logins=0、pages=2，两项UA布尔值true。逻辑入口Focused由上述真实原生测试断言，可见操作另证主窗活动返回。证据为 `.gradle-coordinator/rs02-modal-visible-states-20261116.jsonl` 与 `rs02-modal-visible-result-20261116.json`；正常shutdown后精确PID31964已退出。实现、测试和维护文档同批提交，未推送；下一项RS-03。RS-02完成不扩展此前记录的URL/UA/storage支持范围，也不代表真实跨端传输或最终RS-09验收完成。

### RS-03 — Android 系统属性读取与真实平台契约（2026-11-16）

- 基线 `c259da024d`，已有草稿为空。本批9个文件共同覆盖只读端口、平台测试、依赖和维护入口，保持同一内聚提交；风险集中在native属性语义和URL覆盖，不涉及持久化迁移或会话写入。保留系统CookieManager即时权威，在生产NetworkHelper使用的同一个AndroidCookieJar增加只读 `exportSession`，不建立第二Cookie值存储、不开放导入或交换。使用AndroidX WebKit 1.12.1的GET_COOKIE_INFO，版本进入既有catalog；运行时检测能力，未知/不完整schema、重复key冲突及不可表示的Partitioned组整组NeedsAdapter。hostOnly/domain、HttpOnly、Secure、SameSite和expiry取系统属性，不从name/value重造。
- `rs03-export-red` 首次ART运行的native属性方法取得有效红；表单方法因本地server固定连接数被favicon消耗而超时，不计产品红。修正有界server和清理、callback Boolean以及登录前401后，`rs03-export-red2` 两项分别在系统属性导出和受管URL覆盖断言失败，真实表单401→200前置已成功。`rs03-schema-red` 与独审发现的 `rs03-schema-value-red` 分别证实错误flag/无值属性不能获得完整知识；最小修复统一检查value/flag形状。
- 自动URL观察最多64项，只保留origin/root和HTTP已解析Cookie.path，去userinfo/query/fragment；显式URL也拒绝敏感部分，单path上限2048字符。结果只声明实际查询的URLs覆盖，未知或被淘汰路径不能推断删除。同key跨URL读到不同属性时拒绝；它不是跨URL原子快照，revision0/随机epoch只标识reader生命周期，禁止作为native版本或导入CAS使用。
- 真实隔离环境为 `mihon-api36-task20` / `emulator-5560`、API36 x86_64、WebView133.0.6943.137，headless且CREATE_NO_WINDOW启动（本次启动器PID62048）。属性夹具最初要求2037年过期，被Chromium截短；这是系统权威与测试预期差异，改为一天后整秒时间验证保真，没有修改生产过期行为。`rs03-export-green2` 已通过3项ART与1项parser，`rs03-http-attributes` 的3项ART另证真实HTTP HttpOnly/SameSite=Strict/path由既有链路保留；不新建raw重写拦截器。
- 当前缓存OkHttp5.3.2实际API探针只输出布尔值，确认sameSiteRetained=true、partitionedRetained=false（`.gradle-coordinator/rs03-cookie-api-probe.txt`）。本批准确读取的是系统当前属性，不承诺HTTP原材料完整。**RS-03保持未勾选**：下一批先补真实受管HTTP保存前对不支持Partitioned材料的识别/属性来源，再完成系统本机变更观察、导入scope屏障+journal/补偿/异步失败及重启恢复，以及当前插件真实ART账号变更契约。RS-04/05及其他平台任务亦未完成。
- 最终 `rs03-focused-final` **4项0失败/错误/跳过**（3 ART+1 parser，6分12秒），core/app定向Kotlin检查与diff检查通过；主代理独立读取最终XML并完成生产读取/HTTP接线、秘密边界和schema修复复审，无阻塞。无完整模块/全量测试、正式候选或版本分配。过程格式init曾误匹配buildSrc及出现一条max-line诊断，均已收窄到本批文件并修正；另外5个stat脏提示文件逐字节与HEAD相同，不纳入内容变更。
- UTP日志确认安装本轮 `app.mihon.desktop.fork.dev` 宿主和对应test APK，最终harness自动卸载两包，没有再次安装。宿主SHA256 `88f2a60501c3de47f890ba132f10d75ccf65bf72c43d6e2344261a07d335a9d3`；test SHA256 `7cb3cd9d90f46b09917b37137b4a406defb775e6d81edba4dacbfe99d969ba06`。主代理核对两APK签名均有效且同证书 `fb141e4e749dc634a3d5d79e179a1057ab81fa1fd7cb5077b6dfeccfe11f3079`，实际runner为AndroidJUnitRunner、targetPackage为上述dev身份；这些是仪器中间产物，不作用户安装包交付。证据 `.gradle-coordinator/rs03-final-evidence.json`。
- 已再次核对本次AVD并正常关闭，launcher62048/qemu25476均退出0、精确进程消失、settled adb设备列表为空。实现、测试和维护文档同批提交，未推送；下一批仍RS-03，不勾选整体结果。

### RS-03 — Android 受管 HTTP 原始属性拒收（2026-11-16）

- 基线 `70a9a2b21e`，工作树初始干净。本批12个文件围绕Bridge前整组拒收及其双端共享识别，涉及生产接线、共享策略、平台/契约测试与维护说明，保持同一内聚提交；没有创建新Cookie权威、持久格式或通用观察框架。`AndroidCookieHttpGuard` 以同一个owner/factory接入NetworkHelper的两个生产客户端，首位network interceptor及cacheHit（含304合并）在Bridge保存前拒绝任一Partitioned属性，关闭响应并以固定IOException反馈，普通组仍单次写入。
- `rs03-http-guard-red` 在真实ART/生产DI客户端上收到普通+Partitioned混合响应，期望IOException却未抛，取得有效红；原XML归档 `.gradle-coordinator/rs03-http-guard-red.xml`。最小修复 `rs03-http-guard-green` 1项通过，方法内两个生产客户端分别证明整组零系统写入。
- Android与Desktop使用同一个 `CookieHttpAttributes.hasPartitioned`，只抽取原Desktop的纯识别方法，不改其receipt/清除事务；共享契约覆盖大小写、带值的不支持标志、Cookie名称/值不误判。`rs03-http-boundaries` **14项0失败/错误/跳过**（36秒）：真实ART10（新guard7+既有系统session3）、Android共享2、JVM共享2。实HTTP覆盖混合组、普通redirect、application返回后伪造头不写入、私有缓存seed后的纯cache/304拒收、普通304→cache属性保留、并发仅拒绝本Call、nested私有Jar及重排/替换listener/bare兼容边界；不是仅验证拦截器回调。
- 来源只授予实际Jar、首位guard、同一factory及已验证RealCall公开getter布局；私有/改造客户端保持原本地行为，不获得受管或完整导出保证。主代理独立核对现有 `-dontobfuscate` 及okhttp3公共/受保护成员keep覆盖RealCall/getClient，不新增keep，也不把Debug通过说成Release/R8实测。native读视图仍不是原子CAS，不保证历史扁平化或所有插件自建客户端材料；导入journal/屏障/恢复、本机变更观察和真实插件ART账号失效仍未完成，RS-03保持未勾选。
- 9个本批Kotlin/KTS目标定向格式通过（15秒），后续仅格式调整，复用未受影响的14项结果。`rs03-http-desktop-format` 再通过Desktop真实HTTP单方法 `partitioned response rejects its complete batch before saving ordinary cookies` 及core/app定向KotlinCheck；主代理独立读取4组XML，组合证据 **15项0失败/错误/跳过**，独审生产/缓存接线、私有边界、共享策略纯替换及保密性，无阻塞，diff检查通过。未运行完整模块/全量、Release/R8或正式候选。
- UTP安装路径绑定本轮dev宿主和test APK，harness随后自动卸载，没有再次安装。主代理独立计算两APK SHA256并匹配证据：宿主 `5aec35d30ccc08f3253b55ed81aa97206c5b4bb38d9705af8bf12629c2585c89`，test `73af2829d58cdcb11b5d2e4bf19ee4378c9def3e3a386e41141c37b42381063c`；两包签名有效、同一既有debug证书，runner/target匹配 `app.mihon.desktop.fork.dev`。它们仅为仪器中间产物，不作用户交付包。
- `.gradle-coordinator/rs03-http-final-evidence.json` 汇总XML、产物身份/hash、签名、UTP及清理证据。本轮AVD仍为mihon-api36-task20/emulator-5560/API36，launcher33176/qemu44652均正常退出0，主代理核对精确进程消失，settled设备列表为空。所有工具已停止，本批实现、测试和维护文档同提交，未推送；下一批仍RS-03导入及恢复，不勾选整体结果。

### RS-03 — Android 冷生命周期持久 patch 与进程恢复（2026-11-17）

- 基线 `9d84015e4e`；承接上一轮因成本确认保留的不可编译草稿。用户已批准延长预算，继续同一任务。变更围绕唯一native authority的准入、加密操作日志、真实Jar/HTTP和WebView接线及安全回归，文件数/行数超过估算仍保持一个内聚提交，不建立第二普通Jar或通用状态框架。AndroidCookieSessions按进程/profile共享，真实App在lazy DI前关门并异步恢复，普通无App owner的ABI调用维持本地兼容。
- 原session-only happy夹具与通用持久策略不符，不作为本批有效红；改用未来1h整秒的持久Cookie后，`rs03-import-persistent-red` 取得真实生产Helper→Applied期望失败（1项，39秒），`rs03-import-green` 同路径1项绿（2分35秒），实际HTTP401→200。独审另取得 `rs03-import-alias-red`：uppercase输入漏读lowercase旧值并错误补偿删除，Native旧值保全断言真实失败；随后严格域/path及numeric alias拒绝，zero-write typed边界回归通过。不得将其描述为既有发布版曾发生的数据丢失。
- 本批仅单规范host、host-only、非分区、完整属性且expiry整秒的持久patch，最多16 key、每组8KiB/单Cookie1KiB、pending24KiB；触碰session-only或不支持输入整组拒绝，未触碰session/未知path不清。expected native preimage在实际预约内比较，不用reader revision0授权。Call预约覆盖body/trailer至callEnd/failed；未绑定读取/保存保持Ready本地兼容但失去本进程导入资格。曾创建宿主网页返回NeedsRestart，destroy不重置；隔离profile storageAccessible=false时不访问默认native store。依赖现有安全存储的AES-GCM/CAS，不改全局64KiB上限。
- 补回归覆盖前置条件、session/预算/删除、取消前零写和claim后实际结果、当前WebView133的400天expiry截短导致多key写入后补偿、未读body Busy/迟到trailer后NeedsAdapter、uppercase/numeric别名旧值保全、隔离flag与实际Activity生命周期。Activity最初失败是夹具缺NEW_TASK，CF最初失败是fixture未含shouldIntercept要求的HTML id，均不计产品红；格式lint过程失败也不计产品故障。
- 真实跨进程：加密Prepared已生成、首次native patch写前，checkpoint验证pending Jar拒绝、enqueue→onFailure恰1次/零network、Main线程设置清Cookie生产handler走安全pending反馈、非空record中无旧/新测试needle明文；发送prepared marker后主动结束PID6209。保留app data后新PID6283启动，恢复旧Cookie、清除pending并由真实NetworkHelper HTTP送出旧值。phase1是预期runner中断，不算普通测试绿；phase2 `OK (1 test)`。原始日志与结构在 `.gradle-coordinator/rs03-import-restart-results.json` 及对应final-prepare/verify日志。此证明Prepared重启点，不扩大为所有半写崩溃点或断电保证。
- 主代理独审发现并修复取消投递、恢复结果与Applied混用、profile访问、地址身份和UI失败反馈；公开recover使用Restored/NothingPending，不能冒称原导入成功。**RS-03保持未勾选**：热网页、domain/multihost、通用session adapter、本机mutation/revoke观察及当前插件真实ART账号变更契约仍待；正式交换仍未接入。其余RS-04–09未完成。
- 独审发现外层线程布尔绑定可被嵌套同Jar裸客户端借用；`rs03-nested-red` 在真实生产Helper派生客户端中保留裸响应未读body/trailer，期望NeedsAdapter却得到Applied，确认有效安全红。随后收口限定绑定帧单次Bridge读取且有对应network/cache证明；公开get和任意普通save/删除都使后续导入永久NeedsAdapter，保留本地Cookie行为。此为本批冷导入的保守前置，不宣称解决全部插件自建客户端来源，后续若放开必须建立独立可信exchange/receipt证据。`rs03-closeout-green-build` 定向格式、Debug宿主/test构建和兼容测试通过（1分13秒）；最终XML为ABI5项、profile13项，均0失败/错误/跳过，关闭此前profile冻结manager兼容回归。绑定帧最终校验与释放在同一锁内，帧预约覆盖提前callEnd。最终同一APK组合实测23项ART通过：cold happy401→200、nested未读trailer及外层消费完后的Busy/NeedsAdapter、隐藏CF、公开跨Jar读取、普通HTTP保存本地值、别名/隔离profile/取消/Activity/预算删除/多key补偿与既有guard/session10项；另Prepared预期中断PID5875→新进程5943恢复，不能把checkpoint计作普通测试。主代理独立读取结果、原日志与最终源码，相关缺口已关闭；组合证据为18 JVM+23 ART共41项，不是全模块或全量。原始证据 `.gradle-coordinator/rs03-closeout-results.json` 及同名前缀日志。宿主x86_64 SHA256 `c821597b6224dcd8dfba19c68be12432adecf49d24ca67c196c33ed31dc854ad`，test `6561d3d46d97d97af08c290bbf0cc69b83628816fe49891b5b8632908b65dd70`，仅仪器中间产物。两包同既有debug证书，runner为AndroidJUnitRunner、target为隔离dev身份 `app.mihon.desktop.fork.dev`。本轮AVD launcher53940/qemu48572正常退出0；最终身份、签名、测试和清理证据 `.gradle-coordinator/rs03-closeout-evidence.json`。本批实现、测试与维护文档同提交，未推送；RS-03仍未勾选。不运行完整模块/全量或正式候选。


### RS-03C — 本机操作观察的第一批接线（2026-11-17）

- 基线 `f9b64546d5`，工作区干净。用户批准本批最多60分钟，复用一个实施代理，主代理独立审查；接口与异步完成语义细化耗时超过估算，未展开RS-03D。本批围绕进程内有界观察、真实Jar/HTTP、Activity/隐藏CF返回和声明认证key精确清除，保持一个内聚差异；不创建第二Cookie值存储、不接正式交换、不放宽冷准入。
- `rs03c-http-red` 在实际生产HTTP写入/native读取成功后，dirty断言失败。`rs03c-wiring-red` 的4项中，HTTP已绿，深路径清除后仍Present、清除后旧capture仍Observed、真实隐藏表单HTTP200后缺WebViewReturn事件分别取得有效红。`rs03c-wiring-green` 同4项真实ART通过（48秒），但后续callback/调度修复不能只复用这组结果。
- 独立审查收紧了未settled删除/超时的pending、后台普通保存和删除的Main提交次序、HTTP来源limited标签、远端apply/recover只失效不dirty，以及明确删除只在本次操作仍有效且native读回缺席后成立。声明和事件有界，溢出要求重采；账号仍Unknown，观察代次不是认证成功epoch或原生CAS。
- **RS-03C仍未勾选**：独立WebViewScreen／多窗口宿主观察尚须补齐，注册/事件环及最终平台覆盖仍需focused契约；Activity与CF路径不能代替全部宿主证据。正式消费者仍Unsupported，RS-03D和其余任务继续保留。本批未运行完整模块/全量或正式候选。
- 最后功能复验 `rs03c-closeout` 通过（50秒）：真实观察5项ART、实际app profile13项，均无失败/错误/跳过。ABI5在此前 `rs03c-final-focused` 中通过；该组合命令的ART新增用例因无Looper线程调用全局清除而失败，修正为真实Main调用后由closeout补验。不能把前一组合误报全绿。主代理独立读取原日志、XML失败位置、生产回调/调度和本轮产物身份记录。
- **本批保留未提交草稿**：定向格式检查持续报 `AndroidCookieChanges.kt` 的max-line-length，`rs03c-format-rerun` 显式重跑仍失败（07:18:58 UTC）；不能以缓存猜测代替通过。待处理内容是格式定位、确认最后源码与已有功能证据关系，再补必要的受影响验证和提交。既有HEAD保持 `f9b64546d5`，未推送。60分钟预算到期后等待追加批准，不继续实施。
- 本次仪器宿主x86_64 SHA256 `77eea6b073c511cc6b310cfceb062f7d74b7b48a41f40b7affeca2f723e9f15a`，test `129d30de8d0928a2a0aeb332103acf2a3d7b15291bc35212dd361b6932e236d5`；两包同既有debug证书，dev身份/target36已核验，UTP已自动卸载本次dev/test。详情 `.gradle-coordinator/rs03c-identity.json`；它们不是用户候选或最终源码交付包。

- 用户随后批准追加45分钟（北京时间15:30–16:15）。共享ScreenContent/ScreenModel已补生产接线，新增有效红包括父页Ready后预期Busy却Observed、ScreenModel深路径明确删除失败、坏scope注册、历史删除proof丢失、实际native destroy失败仍释放观察，以及Main等待后台裸Jar保存时新增主线程依赖。后续保持未知客户端原native两参提交，对未知完成封闭全profile观察；受管链继续callback结算。关闭失败保留native引用和Busy，成功重试后才return；已核实历史删除proof保留在环中，当前slot仍受代次保护。
- `rs03c-candidate-focused` 中core契约5、ABI5、profile13、C观察6和owner关闭失败1均通过，但native popup callback的Close tab后父peer恢复仍失败，因此组合命令整体FAILED。DOM触摸popup路径超时未证明原因，未计产品红或通过；native callback并非DOM手势证明。后续owner-document/owner-peer尝试尚未证明原parent重新attached且可见，DOM保活断言未执行，不能用改变判据把此项收口。
- **追加批仍保留未提交草稿，不勾RS-03C**。下一步先读取固定 `io.github.kevinnzou:compose-webview:0.33.6` 实现，定位真实native peer归属/释放及保活恢复原因，再复验原父peer、原DOM、零重载和观察屏障；不继续猜等待时长或删验收条件。RS-03D及之后原范围保留。
- 追加批最终收尾：未知writer独立1项ART `rs03c-unknown-writer-green` 通过（24秒），标准定向Spotless `rs03c-closeout-spotless3` 通过（14秒），diff检查通过；组合有效通过为23项JVM、8项ART，另有1项owner恢复失败，不能描述为32项全绿。主代理复审关键实现、实际终态及精确owned PID。宿主x86_64 SHA256 `197a2b53b233d7d79eca1d1a66e49f439461b604f418cb0fe08e3a3ef489e265`，两包同既有debug证书、target36/签名核验通过，仅仪器中间产物；完整身份 `.gradle-coordinator/rs03c-resume-identity.json`。本次AVD launcher73948/qemu75688已正常关闭，退出0且精确PID消失，无活跃构建；清理证据 `.gradle-coordinator/rs03c-resume-cleanup.json`。实现与测试仍未提交，等待下一批预算。


### RS-03C — 固定依赖与成对原生归因（2026-11-17 晚间）

- 当前HEAD `15328be398`，直接保留前述草稿。按新版计划先归因，未按旧顺序展开03D。基线为该HEAD的detached独立worktree；两侧使用逐字节相同的中性ART探针，SHA256 `1944a20b04c03e17d23be324530b393286a33c39a3470e7e9db04745a6b5a2f7`，同AVD/API36/x86_64、同本地父页/子页与真实native callback/transport输入，显式serial运行。完整对照为 `.gradle-coordinator/baseline-clock-v1.*`、`draft-clock-v1.*`，各34条trace，runner均正常通过。
- 固定 `compose-webview:0.33.6` AAR SHA256 `66ecdabb9ffc403ffda73edbe28751b5f9274368a46411f0d78b57b288748505`。实际字节码显示自定义释放路径只转发onDispose，factory再调用宿主构造/复用、onCreated并绑定client/state；局部release字节码不能代表整个Compose detach协议。先前推测旧holder持续持有peer未获实证：detach回调内可见旧holder，但完成帧后parent为null；关闭子页后同一父peer挂到新holder。依赖读取过程产物在 `.gradle-coordinator/rs03c-dependency/`。
- 两侧均保持原父peer、attached/shown=true、原DOM标记true，父/子请求各1次。草稿在子页和恢复父页阶段为Busy，根退出后才Observed(Absent)。旧探针存在未推进Compose测试帧及通过root树枚举peer的边界：曾记录child已真实attached/加载完成而枚举仍超时。纠正测试帧同步并跟踪实际transport peer后，原父页/DOM/请求要求全部成立。此结论不扩展为DOM触摸创建popup已验收，也不把旧超时直接认作产品回归；无需为该场景重写popup策略或放宽原要求。
- 归因后的最小实现选择为退出后的失败承接：窄page-owner保存所有未真正关闭的actual peer，包括已pop但destroy失败的child；进程释放owner复用真实App既有ProcessLifecycleOwner.lifecycleScope，在Main做有界重试，持续失败保留引用/Busy，实际前台onStart只重试未释放项。全组成功后才结束visit，不依赖已取消的页面scope，不复制Cookie值。此实现已按下述真实页面退出故障红绿与独立审查收口。
- 本轮发生设备选择错误：首次baseline的connected任务未固定serial，UTP包含实体PCE-W30；构建已CANCELLED130，精确核对并停止本任务.dev runner。实体.dev宿主为本轮新装，原.dev.test被更新，旧APK未备份；没有卸载/清数据/操作正式包。用户明确选择保持停止，仅继续模拟器。事故本地记录 `.gradle-coordinator/rs03c-device-selection-incident.json`；被取消的首轮不算完整对照。后续仅assemble，再以每条adb显式serial并核qemu/AVD运行，测试指南同步修正。

- 最终实现：`AndroidCookieWebViewReleases` 由真实 App 安装既有进程 lifecycleScope，在 Main 按 peer identity 承接资源；每周期含首次最多3次，后续等待250/500ms。耗尽后保留引用和 Busy，真实 App.onStart 为未释放项开启下一有界周期。共享页面 owner 保留所有实际 peer，包括已经 pop 但释放失败的 child；全组成功后才结束 visit。Activity、共享页面及隐藏 CF 沿生产入口使用同一释放 owner。普通 stopLoading RuntimeException 不阻止 destroy，致命 Error 不被吞掉。未新增 Cookie 值存储，也未将 destroy 成功当作原生写入静止或重开冷准入的证据。
- 有效红绿：真实根页面退出与已 pop child 的释放失败均先取得失败证据，再由生产 owner 自动恢复；真实 ActivityScenario 前后台迁移证明耗尽预算后的 App.onStart 接线，无需测试手动重调释放函数。致命 stopLoading 错误有有效失败后复验。旧非void测试初始化失败不计入产品红；原父页超时按上述夹具归因处理，不冒充已修复产品缺陷。
- 最终定向验证：JVM为 `AndroidCookieChangesContractTest` 5、`AndroidNetworkHelperExtensionCompatibilityTest` 5、`AndroidRecoveryProfileIntegrationTest` 13；ART为 release recovery 4、native fatal/ordinary fault 2、Cookie changes/HTTP guard 13、parent owner 1、unknown writer 1、Activity cold guard 1、隐藏 CF cold guard 1。合计23项JVM＋23项ART，零失败/错误/跳过；这是分进程的有效组合，不是全模块或全量。最后一次组合中 guard 的未知 writer 负例有意永久封闭 profile 观察，随后 owner 正例收到 NeedsAdapter；失败原日志保留，owner 与观察契约分别在新进程通过，不增加测试 reset。
- 最终证据：`.gradle-coordinator/rs03c-final-validation.json` 汇总及其引用的原始runner日志；`rs03c-final-unit-xml/`、`rs03c-final-focused-build.json`、`rs03c-final-format.json`；主代理独立核对原始终态/执行数、关键实现及产物hash，未实施相关production。定向Spotless和 `git diff --check` 通过。Debug宿主SHA256 `b4e352f392e442312ab7865260cc2492d0654a9396c500f8d1045d6a2c308960`，test SHA256 `e014a01f3171a7b7df0b20ca76c8079474b8fb0cbdbeff43630f3d34652478f7`；身份/签名见 `rs03c-final-identity.json`。仅为专项仪器测试中间产物，不是用户候选、正式版本或Release/R8证据。
- 收尾：本轮 emulator-5560 / `mihon-api36-task20` 已正常退出，launcher 91192及qemu 72484退出码0，serial消失，无活跃协调器；见 `rs03c-final-cleanup.json`。实体按用户选择保持停止，之后未再操作。诊断探针已移出生产测试目录，归因日志保留为忽略的过程产物。重型构建保持串行，未执行完整模块/全量或正式发布。
- 提交内聚性：20个文件覆盖同一个本机观察及网页资源生命周期契约，production、真实接线/故障回归、内部边界说明必须一起审查与交付；超过8文件/400行不拆成无法独立验收的状态提交。本批仅复用1名实施代理，主代理独立审查；自12:41 UTC恢复至最终测试/进程收尾约75分钟，文档与提交另计，仍在本批2小时上限内。下一项03E须单独核定活动预算，不用本批机动自动展开；03D及完整RS-03均未完成。

### RS-03E — 冷时序与单一热候选研究（2026-11-17 起）

- 用户已明确批准本批最多3小时45分钟，15:04:35 UTC开始，18:49:35 UTC到上限收口。起点 `164b5f7d6073b6635e019681a9806b17fcd20204`，工作区干净；复用1名实施代理，主代理独立审查，重型Gradle串行。仅隔离AVD、逐条固定serial，不操作实体、不跑完整模块/全量、不展开03D/03F。交付研究结论、可追溯实验与后续预算，不把有限原型算作平台实现。
- 选定唯一热候选为 native multi-profile 代次隔离：旧网页/未读响应固定旧profile，新scope候选固定新profile；检查动态指针负控和失败保持旧登录。既有默认Jar与实验profile adapter明确区分，localStorage/其他登录及扩展绕行作为保全边界，不用destroy或窗口数证明Cookie存储静止。冷探针独立验证真实App/DI、空间解锁/安全存储读、同步专用HTTP及未来inbox边界apply，正式port仍Unsupported。

- 最终冷结果：真实 `App`/DI、production `StoredSyncMaterial` codec、`AndroidSyncSecureStore`、密码解锁与AEAD往返后，同步专用HTTP在已有native sentinel时不发送Cookie、不回写Set-Cookie；完整body完成后有限patch为Applied，真实production受管请求使用新组200。原生历史始终未reset，everCreated/unsafe=false；正式SourceSessionExchangePort仍Unsupported，探针不替代onboarding或正式inbox消费。
- 最终热结果：当前API36/x86_64、WebView133.0.6943.137、WebKit1.12.1下，新profile真实网页精确新组200；随后旧JS、旧网页延迟Set-Cookie和production未读trailer均只写default，新profile仍200。动态指针研究负控的真实trailer误写新profile使新组401，重新播种后200；不是现有production漏洞。非法Domain native callback=false时旧default登录仍200。其它host/default登录与localStorage保全的限制如设计§5.1所述，不做透明全局替换。
- 恢复反例仍未通过：fresh process枚举缺名、non-create wrapper访问CookieManager为provider内部NPE、直接delete返回false。保留了原先期望恢复成立的失败日志；固定installed APK不重装排除每入口安装作为必要条件，默认Cookie只读、无导航WebView和Main队列idle对照均未使非创建恢复成立。固定名getOrCreate可以观察旧值，但不足以证明native name/path身份耐久；精确Chromium133源码表明registry并非loaded-only列表，差异原因未确定。不继续猜等待长度或新候选。03F增加60–90分钟恢复闸门，未通过不得进入假定可恢复的production激活；条件实施8–12小时，合计9–13.5小时。
- 最终验证是4个各自新进程的ART研究入口正常完成，不是4项平台能力全部通过：`rs03e-cold-settled`（冷正例）、`rs03e-hot-settled`（隔离及反例）、`rs03e-recovery-settled`（明确报告nonCreatingRecoveryEstablished=false、sameDurableNamedIdentityProven=false）、`rs03e-cleanup-settled`（直接delete=false后精准过期本轮auth、flush/readback=true，logicalProfileDeleted=false、残余元信息可能存在）。每项1方法，runner零失败/错误/跳过；能力negative保留，不能用runner绿覆盖。原始instrument/probe/result位于`.gradle-coordinator/`，汇总 `rs03e-final-evidence.json`。前序失败 `rs03e-profile-inspect-final.*`、`rs03e-profile-startup-probe.*` 等保留为过程证据。
- 构建与审查：首轮build1为研究test classpath缺WebKit编译失败，不计产品红；仅新增同版本androidTest依赖1行。最终研究Kotlin定向Spotless与test assemble见 `rs03e-cleanup-flush-build.json`，build.gradle.kts定向格式见 `rs03e-format-final-build.json`，均通过。主代理独立检查源码、原始runner及能力字段、固定依赖/精确provider源码和installed APK hash，关闭了旧JS时序、新网页认证断言与空Jar出站隔离等证据缺口；没有通过删失败要求认定正式热恢复完成。production Kotlin零修改，未跑完整模块/全量/JVM扩验、正式Release/R8或版本分配。
- 身份：最终Debug host SHA256 `0dae9815daefef69954660770cd35f3607c295cd0ce77b1835aafca2200824fe`，test `b3960d2fdebd02821ba7f8d6f9077329a6c18e390156558a27ab95fb2f94b3cc`；dev/test包、target36及既有debug证书核对，最终4入口均比对实际installed APK hash，入口之间不重装host。仅研究中间产物，不是用户候选。
- 收尾：本轮唯一AVD `mihon-api36-task20` / emulator-5560 已正常退出；3980/84044退出码0、serial消失，无活跃构建，见 `rs03e-process-cleanup.json`。本轮未向实体发送任何命令。旧default的本轮Cookie与localStorage精确key已清理/flush；研究profile仅确认所选auth key过期并读回，不声称逻辑profile已删或整个profile为空。保留这一可重放限制，不删除native目录或其他profile。
- 交付内聚性：7个文件是同一可行性研究的3个原生probe/adapter、1行测试依赖和3份内部结论/复跑指南；超过400行仍作为一个研究批次提交，不引入production后门或新持久框架。复用1名实施代理与主代理独立审查；15:04:35 UTC开始，16:12:30 UTC完成原生/进程收尾，文档与提交另计，提前于3小时45分钟上限。下一项仅03D，须另批预算；03F、正式跨端链和整个RS-03继续未完成。

### RS-03C-R — Android 本机清除并发与导航容量修正（2026-11-19）

- 基线 `0e68c1cf23`。先在 `AndroidCookieChangesContractTest` 取得有效行为红测 `rs03cr-unit-red`（8 项 4 失败：无关 host 写入错误使 `current(clearA)` 返回 false、重访第 16 个 host 错误触发 `unsupported = true`、以及 `authorityBoundary()` 未使 pending 清除失效）。
- 最小实现：在 `AndroidCookieChanges` 引入按 `AndroidCookieScopeTarget`（`global` / `hostOnly` / `domainWide`）判定的 `PendingMutation.superseded`，保留全局单调 `operation` 作事件身份；`AndroidCookieSessions.save` 与 `AndroidCookieJar.remove` 按实际 Cookie 域（未知来源保守回退全局）登记影响范围，`authorityBoundary()` 与 `unsettled()` 保守标记全部 pending 为 superseded；`webViewNavigation` 仅在新增不同 host 时检查 16 上限，重访已记录 host 保持观察可用并继续推进导航代次。
- 定向验证：JVM `AndroidCookieChangesContractTest` 8 项 + `AndroidNetworkHelperExtensionCompatibilityTest` 5 项全部通过（`rs03cr-focused-build`）；隔离 AVD `mihon-api36-task20`（`emulator-5560`，API 36 x86_64，未触碰实体设备）上，`AndroidCookieChangesInstrumentationTest` 7 项（含无公共域 A 站挂起清除期间 B 站受管 HTTP host-only 写入不取消 A 清除、A 站同 host 较新写入抑制旧清除）及独立进程 `AndroidCookieNavigationOverflowInstrumentationTest` 1 项（重访第 16 个 host 仍 Observed 且 rescanRequired=false，真实第 17 个不同 host 进入 NeedsAdapter）全部通过（0 失败/错误/跳过）。6 个本批 Kotlin 文件定向 Spotless（`rs03cr-format`）与 `git diff --check` 通过。Debug host APK SHA256 `196bce0b372caa66dc84750d8dee7bb49e9cd6b75e20f04cb4bfa06a4c8b0baa`，test APK SHA256 `040361c761bd785c5adc241f5d07d372afd23b30bfccc103f93e9f6ba06bccdc`（仅仪器中间产物）。未运行完整模块/全量。下一项 RS-03D。

### RS-03D — 再漫画 Android 改账号失效契约（2026-11-19）

- 基线 `eaba42813f`。先在 `AndroidPluginAccountSessionsTest` 取得真实 `SourcePreferencesFragment` 行为红测 `rs03d-unit-red2`（修改 `USERNAME` 后跨越编辑的旧采集返回 `Unauthenticated` 而非 `Stale`）。
- 最小实现：新增 `AndroidPluginAccountSessions` 显式声明式插件账号观察器（限定 `source.id` / 实例绑定、仅包裹声明的 `USERNAME`/`PASSWORD` 回调、不读取密码且不泛读 `preferences.all`、通过 `SourceSessionPortability` 校验声明的 `ACCESS_TOKEN`），在 `SourcePreferencesFragment.populateScreen()` 接入 `attachPreferenceListeners`，并通过 `AndroidCookieChanges.recordHostAccountChange` 联动 RS-03C 本机操作代次。
- 定向验证：Robolectric `AndroidPluginAccountSessionsTest` 通过（`rs03d-format-and-apk2`）；隔离 AVD `mihon-api36-task20`（`emulator-5560`，API 36 x86_64）上，`AndroidZaimanhuaAccountInvalidationInstrumentationTest` 加载固定官方 `tachiyomi-zh.zaimanhua-v1.6.2.apk`（63311 bytes，SHA256 `dacd9547f06cc2f93669c8a3615ab918f422ed5b1329dbbecad480dde4e0a9b3`，签名 `9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2`），挂载真实 `SourcePreferencesFragment` 与本地 HTTPS 回环 `MockWebServer`，验证 A 账号 200 → 取消/重进保留 A → A 改 B 使旧插件采集和旧 Cookie 采集同步变 Stale → 错密码登录失败保持 Unauthenticated 无新 epoch → 有效凭据经原 `authIntercept` 重登并获得新 `loginEpoch` 与 B 身份 → 重进设置读回原节点，1/1 通过（9.38s，0 失败/错误/跳过）。5 个 Kotlin 文件定向 Spotless 与 `git diff --check` 通过。Debug host APK SHA256 `30b2f07125c029b6717fcf83940ff2fe69bf7b5aab64302aad2aee0ae3a9ecf2`，test APK SHA256 `9c4cb9cff3cf84166766c7898bf46d8c923c483bffedca7fdae8bea0df37e3d3`（仅仪器中间产物）。随后清理推送夹具并正常关闭 `emulator-5560`。下一项 RS-04A。

### RS-04A — auth-v1 记录与保密存储（2026-11-19）

- 基线 `08a18bbb0e`。先在 `JvmAuthSessionProtocolTest` 取得行为红测 `rs04a-domain-red`，随后实现 `domain` 共享协议与 `data` 加密持久存储。
- 实现：`AuthSessionProtocol` 与 `AuthSessionCryptoCodec` 固定 `authVersion=1`、64 KiB 明文 / 256 Cookie / 128 KiB 单记录 / 8 冲突头 / 256 撤销 epoch / 5 分钟 session-only 窗口硬上限；基于空间密码密钥经 HKDF-SHA256 派生独立 `encryptionKey` 与 `namingKey`，HMAC-SHA256 生成不透明 64-hex `opaqueScopeId`，复用 `SyncAeadEngine`（AES-256-GCM）并以字节长度前缀 AAD 绑定 `spaceId/generation/authVersion/opaqueScopeId/recordId/recordKind`；None 空间一律拒绝零秘密输出。`AuthScopeCausalState` 实现 Session/Revoke 乱序到达、未知新 epoch 与 Revoke 并发待确认、压缩保留撤销水位与 tombstone 超限暂停。SQLDelight 唯一 schema 新增 `sync_auth.sq` 与幂等迁移 `47.sqm`（schema 47→48）及 `DatabaseMigration` 结构核验，`AuthSessionStore` 原子持久化加密 outbox/inbox、因果水位与应用收据，与平台原生补偿 journal 分离。
- 定向验证：共享契约 `JvmAuthSessionProtocolTest`（5 项）+ `AndroidAuthSessionProtocolTest`（5 项）通过（`rs04a-domain-green2`）；`AuthSessionStoreTest`（4 项：47→48 文件迁移、重启恢复且原始 SQLite 零明文秘密、事务回滚/None/错密钥拒绝、ephemeral 进程重启作废与压缩后撤销防重放）+ `SyncAttemptClockMigrationTest`（2 项）+ `DatabaseMigrationCompatibilityTest`（19 项）合计 25 项全部通过（`rs04a-store-test3`）。8 个本批 Kotlin 文件定向 Spotless（`rs04a-format2`）与 `git diff --check` 通过。下一项 RS-04B。

### RS-04B — 独立 auth Git 通道（2026-11-19）

- 基线 `d276768c95`。先在 `AuthGitChannelTest` 取得行为红测 `rs04b-red3`，再完成生产实现。
- 实现：在 `GitHubSyncTransport` 增加窄内部入口（`readAuthBlob`、`verifyPrivateRepositoryForAuth`、`commitOnBaseTree`），新增 `AuthGitChannel` 在 `.mihon-sync/auth-v1/index.enc` 与 `.mihon-sync/auth-v1/scopes/<opaqueScopeId>/heads/<recordId>.enc` 发布/接收 RS-04A 密文；强制 Password 空间与私有仓库、2000 auth 文件 / 20000 总树预算与单轮 32 scope / 1 MiB 预算；基于实际最新 `base_tree` 提交并复用非强推 ref 竞争重试与精确 blob 幂等恢复；坏 auth 文件逐条隔离、共享 401/网络故障照常上抛，不修改旧书架 `SyncCategory`/`SyncObjectType`。
- 定向验证：`AuthGitChannelTest`（3 项 MockWebServer 真实 Git Data API 协议测试：auth 发布/接收与旧 `SyncBatchSyncService` 书架读写共存且保留 `README.md` 与 auth 文件、409/422 竞争重试与零重复提交幂等恢复且零强推、坏 auth blob 隔离且书架继续同步与 401 授权错误传播）及 3 个 Kotlin 文件定向 Spotless（`rs04b-green5`）与 `git diff --check` 全部通过。下一项 RS-05A。

### RS-05A & RS-05B — 首条受限双向链路、冲突与退出防重放（2026-11-19）

- 基线 `ad780c97a6`。
- 实现：在 `SourceSessionExchangeStage` 与 `SyncRuntime` 传入真实 `SourceSessionExchangeContext`（绑定共享 repository/actor/material/transport）；新增共享 `AuthSourceSessionExchangePort` 实现 `SourceSessionExchangePort`（含每轮快照复用、重启从存储恢复已同步摘要防重复回传、副作用前复核 lease 与本机操作代次、不同/未知本地身份不静默覆盖而转 `CONFLICT`、显式 `resolveConflict(UseRemote/KeepLocal)`、显式 `revokeScopeAcrossDevices` 推进撤销水位且并发新登录与撤销转 `CONFLICT`、冷重启 `retryPendingApplies` 及非密文状态流 `scopeStates`）；新增 Desktop `DesktopSourceSessionPlatformAdapter`（接 `DesktopCookieJar` CAS/Remote 写入与清除）和 Android `AndroidSourceSessionPlatformAdapter`（接 `AndroidCookieJar`、`AndroidCookieChanges.hostOperationGeneration` 及 `AndroidCookieSessions.applyPatch` 整秒过期规整并忠实映射 `NeedsRestart`/`NeedsAdapter`/`Busy`/`Conflict`/`RepairRequired`），并分别接入生产 `DesktopAppModule` 与 `DomainModule` DI。
- 定向验证：
  - JVM `AuthSessionBidirectionalIntegrationTest`（3 项：双隔离 profile 双向 401→200 且书架同步继续、重复接收不重写不反向上传、关闭总开关停发而书架继续；两端不同账号并发入 `CONFLICT` 并按 `UseRemote` 切换真实 HTTP 身份；显式 `revokeScopeAcrossDevices` 清除对端 200→401、纯 401 不发撤销、压缩后离线旧 head 密文重放被 `REJECTED_REVOKED_EPOCH` 拒绝、本地新登录与远端撤销并发入 `CONFLICT` 且 `KeepLocal` 保留新身份）+ `SourceSessionExchangeRuntimeTest`（11 项既有策略/租约回归）共 14 项全部通过（`rs05ab-jvm-and-apks3`）。
  - Desktop DI 接线 `DesktopSourceSessionWiringTest`（1 项：真实 `initDesktopDIForTest` 注册 `AuthSessionStore`/`AuthSourceSessionExchangePort`/`SyncRuntime`，`DesktopSourceSessionPlatformAdapter` 驱动真实 `DesktopNetworkHelper.client` 401→200 及清除后恢复 401）通过（`rs05ab-desktop-and-apks`）。
  - 隔离 AVD `mihon-api36-task20`（`emulator-5560`，API 36 x86_64，未触碰实体设备）上，`AndroidSourceSessionBidirectionalInstrumentationTest` 两阶段真实进程重启验证通过：Phase 1（3.103s）验证 Android 真实受管 HTTP 登录 401→200→采集→AES-GCM 加密→对端解密，以及调用 `allowWebView()` 后接收远端会话返回 `NeedsRestart` 并在 SQLite 持久化保留加密 `NEEDS_RESTART` inbox；`am force-stop app.mihon.desktop.fork.dev` 保留 app data 重启后，Phase 2（3.17s）在冷进程解锁描述符并执行 `retryPendingApplies` 返回 `Applied`，真实生产 `NetworkHelper.client` 立即从 401 恢复为 `200 user:peer-bob`。随后卸载测试包并正常关闭 `emulator-5560`。
- 剩余边界：Android 当前仍为冷端口（已打开 WebView 后需重启应用才可导入，待 RS-03F 恢复闸门实证）；完整确认/开关 UI 在 RS-06；站点多域/插件令牌/站点存储分别在 RS-07A/B/C。下一项 RS-06。

### RS-06 — 配置、设置与图源开关（2026-11-19）

- 基线 `8f53e864ab`。
- 实现：
  - 共享状态与控制器（`SyncPanel` / `SyncPanelController` / `SyncRuntime`）：在首次创建空间 `SubmitCreateSpace` 增加默认 `true` 的 `sourceSessionsEnabled` 草稿提交（取消配置绝不写入偏好）；在同步设置页新增即时保存总开关 `SetSourceSessionsEnabled`（写入失败明确标错不假称已保存）、非密文每源交付状态投影（清晰区分 `RECEIVED_PENDING` / `NEEDS_RESTART` / `NEEDS_ADAPTER` / `APPLIED` / `CONFLICT` / `REVOKED` / `REPAIR_REQUIRED` / `FAILED`）、冲突显式选择 `ResolveSourceSessionConflict(KeepLocal/UseRemote)` 与跨端退出 `RevokeSourceSessionAcrossDevices`。
  - 共享 Compose UI（`presentation-sync` `SyncPanelContent` + `i18n` base / `zh-rCN`）：首次创建空间展示默认开启总开关与 None 空间提示；同步设置页展示总开关、None 空间说明与既有新建/切换保护空间入口、Android 冷应用说明、冲突整组选择按钮与跨端退出确认弹窗。
  - 双端每源宿主设置（Desktop `ExtensionDetailsScreen` / `SourcePreferencesScreen`、Android `BrowseSourceToolbar` / `ExtensionDetailsScreen` / `SourcePreferencesFragment`）：放开全部 `HttpSource`（含无插件设置页的非 `ConfigurableSource` 图源）进入宿主设置页，顶部展示默认开启每源开关、同步状态，并将“仅清除本机登录”与带确认弹窗的“跨端退出此图源”明确区分。
- 定向验证：
  - `SyncSourceSessionSettingsIntegrationTest`（3 项真实 `ImageComposeScene` Compose UI → `SyncPanelController` → `SyncPreferences` → `AuthSourceSessionExchangePort` 端到端测试：首次配置默认 `true` / None 提示 / 取消不落盘、None 空间提示且书架继续同步与设置即时开关、偏好持久化失败报错不假称保存、真实冲突点击 `UseRemote` 切换 HTTP 身份 `bob→alice`、跨端退出确认取消保留与确认后 HTTP 降为 401、共享别名源关闭阻断远端应用）全部通过。
  - Android Robolectric `AndroidSourceSessionHostSettingsTest`（非 `ConfigurableSource` `HttpSource` 挂载真实 `SourcePreferencesFragment` 验证默认开启每源开关落盘与本机清除/跨端退出分离）+ `AndroidPluginAccountSessionsTest` + Desktop `DesktopSourceSessionWiringTest` 全部通过（`rs06-final-verify`）。
- 剩余边界：Android 仍为冷应用模式，热应用待 RS-03F 恢复闸门实证；站点特殊材料在 RS-07A/B/C。下一项 RS-03F 恢复闸门。
