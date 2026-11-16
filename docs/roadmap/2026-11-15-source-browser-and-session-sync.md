# 图源内置浏览器与登录态同步 roadmap

日期：2026-11-15。状态：**SB-01、SB-02、SB-06 已完成；SB-03 Desktop 入口与原请求恢复实施中，整体 roadmap 尚未完成**。

类型：独立执行计划，不自动替换其他 roadmap 的 active child。

`active-task: SB-03`（IN_PROGRESS；入口、Prepared 提交、原生网络上下文及基础返回链已实现并取得 focused 证据；两类请求策略故障封闭、网页历史与本机 Cookie 清除已有 focused 证据；初始目标 UA 身份与受支持 System/HTTPS 对照正在收口，完整清站、全 URL UA 等价与可见闭环仍未完成）。

设计权威：[详细实现设计](../architecture/source-browser-and-session-sync.md)。前期事实：[可行性研究](../research/2026-11-15-desktop-source-login-feasibility.md)。

## 1. 固定交付与执行规则

承诺：Desktop 两个入口、Windows WebView2 与 macOS adapter、完整 Cookie 桥、原请求登录恢复、插件登录回调、Android/Desktop 双向登录态同步、默认开启的总/按源开关，以及配置流程和设置 UI。默认开启是用户本轮指令，不能沿用早前默认关闭建议。

不承诺：所有插件自动兼容、任意设备绑定会话迁移、同步密码、通用浏览器、None 空间明文认证同步或自动迁移加密模式。受支持源的会话默认参加；不支持必须显示原因。依赖条件与状态见设计 §9–12，不能用“暂不支持”事后移除必做样本。

开始实现前：重读当前 AGENTS 与动作指南，核对真实主干/工作区、未提交改动和构建占用；当前文档目录有其他任务内容，采用独立 worktree 或无争用主干路径，不覆盖数据层/共享 UI。按用户级工作流把首个实质任务簇 SB-01 交给实施子代理，主代理冻结接口、整合与验收；后续按依赖安排，不在同一 native/SQL 文件上并行写入。

每项流程：固定生产行为与失败断言 → 有效红测（区分环境失败）→ 最小实现 → 同 focused 范围绿测 → 必要集成/格式 → 风险审查 → 内聚提交。每条 checkbox 表示上述工作与维护文档完成，不表示用户验收或发布通过。提交前按 Git 细则核对，仅提交本任务；不自动推送、打包或发布。

本文仅一个 active-task；完成后更新到下一个依赖已满足的未完成项，证据集中追加在本文 §6，不创建逐任务状态系统。既有 parity manifest 只按真实能力/证据更新，不凭文档将 GAP 改为完成。

## 2. 阶段与依赖

| 阶段 | 任务 | 可交付边界 |
|---|---|---|
| 原生与本机会话 | SB-01 → SB-02 → SB-03；SB-04/05 依赖 SB-02 | 可验证的 Windows/Android/macOS 本机会话链，不含跨端声明 |
| 插件认证 | SB-06 → SB-07，依赖 SB-02 | 原插件回调与代表性认证/切账号行为恢复 |
| 跨端协议与 runtime | SB-08 → SB-09 → SB-10 → SB-11 → SB-12 | 默认开启策略、加密交换、冲突/撤销、真实双向应用 |
| 可见开关与站点材料 | SB-13/14 依赖 SB-08/12；SB-15 依赖 SB-04/07/12/14 | 配置/设置/单源完整控制与 Cookie之外的明确材料 |
| 分层体验收口 | SB-16 依赖所有前项 | 当前范围的定向集成、原生与资源结果；无自动正式发布 |

独立且接口稳定后可并行：SB-04 Android 与 SB-05 Mac；SB-06 回调与 SB-08 策略；SB-13 共享总开关与 SB-14 源开关。共享 DTO/schema 改动由唯一责任者协调，不能用并行掩盖先后依赖。

粗估：原生及 Cookie 约 9–15 人日，插件约 3–5 人日，跨端协议/runtime 约 8–13 人日，UI/专项适配/体验约 6–10 人日，合计约 26–43 人日，含合理逐任务测试，不是工期承诺。平台可用性与未知插件行为是主要变量。每次实施另报当次代理/验证/成本预算；不把此估算当无限扩展许可。

## 3. 任务定义

### SB-01 — Windows 原生浏览器可行性与宿主形态冻结

- [x] **SB-01**（约 1–2 人日；无前置）。责任：Desktop Web/Auth platform adapter、小型原生 bridge、定向 native 测试；不改同步、扩展登录、全局网络实现。
  - 先固定隔离 profile、本地 HTTP/HTTPS 登录夹具及受管 OkHttp 请求。红测执行真实“引擎不可用/未回传会话 → 请求仍 401”，不能用找不到类或构建失败冒充产品红测。
  - 验证 WebView2 runtime 检测、STA 回调、真实表单/302、HttpOnly、domain/path/expiry、创建关闭。首选小型 C ABI+既有 JNA，不引入自带 .NET runtime。
  - 对比可行的嵌入 pane/应用拥有窗口，按焦点、Esc/返回、中文输入、DPI/缩放/弹窗定位冻结一种形态。登录 Cookie 通过原生接口回传到真实生产 jar，使同一请求变 200。
  - 原生测试使用未来 production bridge；临时实验材料保留在忽略目录，不把未接线服务提交。退出为已被测试宿主消费的 adapter 与失败反馈契约，不假装已接作品页。
  - 拟测试：`WindowsSourceBrowserNativeTest`；现有 `DesktopBrowserLoginAdapterTest` 相关用例作保护。记录 runtime/native版本、架构、产物来源和窗口资源释放证据。
  - **失败出口**：运行库、窗口或代理关键能力不可实现时保持未完成，提出 JCEF/宿主调整及新增成本，不自动改选引擎或降低验收。

### SB-02 — 共享 Cookie delta、完整性与本地事务

- [x] **SB-02**（约 2–3 人日；前置 SB-01）。责任：domain/core 共享契约、DesktopCookieJar 与 committer 接线、现有 CookieManager ABI 的受管桥；不做跨端传输。
  - 先写 full/partial snapshot、same-name不同path、parent/hostOnly、Secure/HttpOnly/expiry、partition unsupported、空快照、明确删除的 production 红测。
  - 实现设计 §5 的 B/W/C reconcile 和 CAS revision。真实 HTTP 在浏览器开放期间 Set-Cookie；仅浏览器改动部分合并，双方同改进入冲突。不得改旧 complete-session 接口为部分替换。
  - 统一受支持的 ABI CookieManager 与生产 port，测试真实扩展自建 jar 通过此ABI读写并在宿主HTTP中体现。任意私有自建 jar 保留能力边界。
  - 锁内无网络/COM；写盘失败、回写 native失败、取消与重启 journal 均验证旧完整组或可恢复状态，不能半组成功。现有 JSON 本地格式限制如实保留；新增秘密记录不写明文SQL。
  - 拟测试：`SourceSessionMergeTest`（Android/JVM共享契约）、`SourceSessionCommitIntegrationTest`、`AndroidCookieManagerSessionBridgeTest`；复验 `DesktopCookieJarTest`、`DesktopCookieJarPersistenceTest`、`SourceLoginSessionTest` 受影响用例。
  - **退出**：真实jar/HTTP消费者接受一致会话，回归与格式通过；公共Cookie机制由未实施者独审后才能供下游使用。

### SB-03 — Desktop 两个浏览器入口与原失败请求恢复

- [ ] **SB-03**（约 2–3 人日；前置 SB-02）。责任：MangaDetailScreen、SourceBrowseScreen/GlobalSearch既有恢复入口、browser Screen/controller、Desktop DI；不改批量更新/下载调度。
  - 红测真实点击作品详情及图源页 → 正确 source/URL/context → 同一个 BrowserHost；保留外部浏览器和第三方进度记录入口。
  - 完成源headers/UA/origin边界及全局/插件代理快照，单窗口上下文、profile身份、返回与焦点；首个导航等待 Cookie 播种。显式不支持的网络策略必须反馈，禁止直连降级。
  - 网页返回采集并提交；接入现有 attempt/ticket 和 `retryAfterLogin`。真实401→登录→单次200；改查询/切源/离页/换扩展后旧结果零重试；普通Browse返回零自动查询。
  - 清除此站确认、返回失败重试、取消与提交竞争、窗口关闭/应用退出清理。验证主文档/XHR/子资源/HTTP同路由及跨origin敏感头不泄漏。
  - 拟测试：`SourceBrowserEntryWiringTest`、`SourceBrowserRecoveryIntegrationTest`、`SourceBrowserNetworkContextTest`；复用 `SourceSharedStateWiringTest`、`DesktopChallengeLoginWiringTest` 受影响范围。
  - **退出**：Screen/DI真实点击与一条原生作品→网页登录→返回路径通过。Windows能力可单独记录，Mac不随之完成。

### SB-04 — Android 完整 Cookie采集/应用与实例隔离

- [ ] **SB-04**（约 1–2 人日；前置 SB-02）。责任：AndroidCookieJar、现有WebViewActivity和Android会话port；不重做WebView页面、不扫描浏览器私有数据库。
  - 红测 GET_COOKIE_INFO支持/不支持、带HttpOnly/过期属性与URL覆盖范围，确保现有name/value-only结果不会被当成完整域快照。
  - 增加特性检测、HTTP Set-Cookie观察及adapter声明路径的有界采集；本地网页登录在不支持完整导出时仍可用；能力不足显示具体原因。
  - 受支持会话通过统一journal应用到实际CookieManager；异步setCookie完成、flush/重启、部分失败补偿、已在途HTTP与应用屏障均验证。
  - 测试普通/恢复实例数据目录隔离，取消旧attempt不访问另一实例；保留Android原生Cookie即时生效，取消不承诺撤回已保存网页会话，只停止未提交导入和原请求重试。不更改Android最低版本以绕过限制。
  - 拟测试：`AndroidSourceSessionCookieContractTest`、`AndroidSourceSessionWebViewIntegrationTest`；共享 `SourceSessionMergeTest` Android目标。
  - **退出**：隔离模拟器真实WebView→受管HTTP与反向导入通过；厂商/实体设备独有风险另列，不以模拟器结果代表所有WebView版本。

### SB-05 — macOS 原生 adapter 与网络能力

- [ ] **SB-05**（约 3–5 人日；前置 SB-02，消费SB-03统一UI契约）。责任：WKWebView/WKHTTPCookieStore native adapter、平台工厂、Mac packaging相关最小改动；不引入Windows DLL、不删除Mac外部能力。
  - Mac上先写同一登录夹具对应的原生失败测试，再接AppKit主线程、数据目录、会话枚举/写入与窗口生命周期。
  - 固定支持的最低OS/架构与实际代理API；本地代理夹具验证必要UA、headers、文档/子资源出口；不支持已配置策略时明确失败，不能擅自改全局代理。
  - 执行SB-03同等用户入口、返回/焦点、清除和一次恢复；native load/签名/profile重复打开与关闭资源验证。
  - 拟测试：`MacSourceBrowserNativeTest` 与共享browser契约。原生从既有 `scripts/mac-acceptance.py` 入口执行，遵循Mac指南，不另造控制/验收服务。
  - **退出**：目标Mac原生及对应候选打包验证通过；机器或工具不可用保持NOT_RUN和未勾选，不把Windows通过当作替代。

### SB-06 — 插件偏好回调、输入与命名空间

- [x] **SB-06**（约 1–2 人日；前置 SB-02）。责任：JvmPreferenceItems、PreferenceScreen转换、DesktopAndroidPreferenceAdapter、SourcePreferencesScreen及必要兼容stubs；不复制站点登录算法。
  - 真实extension fixture红测：普通Preference点击发HTTP、EditText change listener拒绝写入、开关返回false但有动作、change listener清Token、callback自行写偏好及错误。
  - 保留原对象/原listener，验证→callback→条件持久化→重读，严格至多一次；输入掩码、summary和取消行为执行真实UI事件。
  - 核对每fixture的真实getPreferences节点及source归属；缺失命名空间不可猜测/泛迁移。回调失效于扩展替换/卸载，异常隔离且不阻塞EDT。
  - 拟测试：`SourcePreferenceCallbackWiringTest`、`SourcePreferenceNamespaceIntegrationTest`；复用 `RealExtensionPreferenceCompatTest` 和 `ExtensionDetailsPreferencesWiringTest` 受影响路径。
  - **退出**：真实UI→原回调→HTTP/偏好结果通过；纯summary listener不被计作成功登录，自定义Android UI明确Unavailable。

### SB-07 — 代表性中文插件登录回归

- [ ] **SB-07**（约 2–3 人日；前置 SB-06）。责任：受支持扩展登录接线、令牌清理及必要小型adapter；不扩成全部中文源兼容工程。
  - 固定签名/版本/hash的花火、再漫画、東立、禁漫、哔咔及summary-only样本。优先本地HTTP fixture执行真实插件代码，真实站点只作独立人工证据。
  - 花火从A改B后清除旧cookie token；再漫画/東立改凭据清Token并在后续请求重登；禁漫立即签到动作执行且不保存true；哔咔请求期自动登录/401续期保留；错误凭据与取消不误报成功。
  - 覆盖账号设置节点与会话port一致性、已有已登录状态重进页面、请求失败后可重试；Android原行为与Desktop共享contract fixture比较。
  - 拟测试：`ChineseSourceLoginCompatibilityTest`、`SourceAccountChangeIntegrationTest`。每类只覆盖所列职责，不因网站限流重跑全插件集。
  - **退出**：对应行为达到源版本基线并记录未支持ABI；不能笼统勾选“全部插件登录”。

### SB-08 — 默认开启策略、scope及可迁移材料契约

- [ ] **SB-08**（约 1 人日；前置 SB-02）。责任：SyncPreferences/source开关、scope/portability策略与有效状态domain模型；测试与真实runtime暂定consumer一起落地，不能只注册未使用的服务。
  - 红测总/源缺键均true、显式false保留、空间/owner隔离、域共享别名任一源关闭时不旁路导出或远端应用、未知账号冲突、设备绑定排除。
  - requested/effective分离：None/未解锁/不支持适配器/未连接原因有类型，不能把偏好改false。关闭产生policy revision屏障，重新开启强制reconcile而非重放旧payload。
  - 明确第一方Cookie默认参与、session期限、站点白名单storage、refresh-token不安全默认排除；禁止任意Preferences导出或按token名推断账号。
  - 拟测试：`SourceSessionSyncPolicyTest`（Android/JVM）、`SourceSessionScopeContractTest`；以runtime gate fixture证明真实consumer读取策略。
  - **退出**：设计§9/10所有truth table都有生产契约；UI在SB-13/14消费，不先宣称开关可用。

### SB-09 — 独立auth协议、加密与版本限制

- [ ] **SB-09**（约 2–3 人日；前置 SB-08）。责任：domain/data auth codec、密码空间子密钥/AAD、大小/版本校验、opaque路径；不修改普通SyncCategory与space descriptor格式。
  - 红测同夹具Android/JVM编码解码、None零秘密输出、错误key/篡改/AAD错space或generation拒绝、未知adapter/version隔离、所有预算上限、路径不含域/账号/秘密；冻结撤销epoch/水位压缩后的防重放规则，以及session转交5分钟上限/进程ID/重启作废契约。
  - 固定`.mihon-sync/auth-v1/`、完整会话组与parent refs/revoke、派生密钥purpose；复用现有AEAD，不手写加密算法或旁建第二套KDF/password体系。
  - 日志/toString/错误/test路由的秘密不泄漏用真实对象序列化与失败路径断言，不用源码字符串扫描。故意畸形nonce/tag/header长度均在受控范围失败。
  - 拟测试：`SourceSessionSyncCodecContractTest`、`SourceSessionSyncCryptoContractTest`；既有空间crypto针对复用调用边界补保护。
  - **退出**：协议格式与安全边界独审通过后才能由SB-10写入远端；原None书架同步契约仍通过。

### SB-10 — 保密队列、Git交换与旧客户端共存

- [ ] **SB-10**（约 2–3 人日；前置 SB-09）。责任：auth outbox/inbox/索引/游标、SQL migration、Git transport扩展；不改变旧事件投影/偏好备份语义。
  - 真SQLite旧schema升级红测、加密payload写入/重启/回滚、secret store单值64KiB边界与分块/拒绝；普通SQL/WAL/诊断不存明文认证材料。
  - MockWebServer真实Git流程：主空间初始化成功后才写auth；旧客户端读写书架保留auth字节；新客户端保留未知子树；auth与书架并发提交冲突重读最新tree，不丢任何一侧。
  - 空/畸形/超限tree、403/429/500、保存上传后断网、幂等重试、旧游标和空间换代验证；auth坏记录隔离而共用授权失败仍正确上报。
  - 合并同scope待发最新版，明确Revoke优先保留、head/index有界，压缩payload但不删除撤销epoch/水位；测试长期离线旧head经压缩仍被拒绝，达到撤销元数据预算暂停而非淘汰。不能无界增加文件触碰20,000总树上限。
  - 拟测试：`SourceSessionSyncStorageContractTest`、`SourceSessionGitTransportIntegrationTest`、`SourceSessionLegacyClientCoexistenceTest`；现有transport涉及发布CAS的指定用例补验。
  - **退出**：真实存储/HTTP/混版本/重启通过且高风险独审，无授权的None明文或普通事件格式变化。

### SB-11 — 跨设备合并、撤销与平台应用

- [ ] **SB-11**（约 2–3 人日；前置 SB-04/09/10；Mac应用另消费SB-05）。责任：auth reducer/projector、会话应用journal、平台/插件缓存失效；不实现通用分布式refresh-token锁。
  - 两个隔离runtime红测：Android→Desktop与反向、同账号因果更新、不同账号/Unknown确认、并发登录、离线旧快照/迟到刷新不复活已撤销lineage。
  - Session/Revoke的epoch与parents，墙钟漂移不改变胜负；新用户登录与旧状态恢复区分。远端应用不触发重新上传/再次登出循环。
  - 跨store部分失败/重启恢复、dirty本地较新变更、scope已被关闭、browser开着时远端更新、插件缓存清理均执行真实port。session转交验证发送重启清未发、接收重启不重放、receiveBy过期/时钟异常拒绝与非持久原生store；不支持时整个不可拆组LocalOnly。
  - 拟测试：`SourceSessionCausalMergeTest`、`SourceSessionCrossDeviceApplyContractTest`、`SourceSessionLogoutRecoveryTest`；受管HTTP验证有效账户而非只看jar值。
  - **退出**：一致性/撤销/应用边界独审后供runtime调用；存在未解冲突就保留待处理，不把冲突当空数据。

### SB-12 — 双端runtime、调度与DI接线

- [ ] **SB-12**（约 1–2 人日；前置 SB-08/10/11）。责任：SyncRuntime及现有exchange协调点、Android/Desktop DI、调度/面板状态；不额外起后台保活服务。
  - 在已验证space/material/account token provider上下文运行独立auth阶段，复用现有串行/限流/Git写入协调。测试真实启动、周期/显式同步、网络恢复与空间切换。
  - 总/源关闭在publish/apply前检查policy revision；已在途请求收尾状态准确；None/Locked为待处理而书架继续；shared授权/网络失败不能被忽略成成功。
  - runtime停止、账号/space/generation切换取消旧attempt和秘密payload，不将旧space待发数据投往新仓库；回调零越权apply。
  - 拟测试：`SourceSessionSyncRuntimeWiringTest`（两端真实DI+production runtime）、`SourceSessionSyncLifecycleContractTest`；`SyncRuntimeWiringTest`/`SyncPanelStorageContract`只补受影响用例。
  - **退出**：真实调度到传输和真实接收应用闭环，进度区分书架成功与会话失败；未使用注册项不能作为完成。

### SB-13 — 共享配置流程与设置总开关

- [ ] **SB-13**（约 1–2 人日；前置 SB-08/12）。责任：共享SyncPanel状态/action/controller、presentation-sync配置与SettingsPage、双端挂载；不新增主空间原地加密迁移。
  - 真实UI红测新配置默认true、取消不持久化/不上传、提交草稿后策略生效、重组不清密码；开关与正常同步自动周期开关相互独立。
  - Password空间解锁路径；用户选择None时需选择返回密码保护或显式关闭继续；升级已有None保持true+RequiresProtection，普通同步继续且有现有新建/切换入口。
  - 设置页即时开关真实controller→pref→runtime gate；保存失败反馈并恢复显示，关闭收尾与重新开启reconcile；两端键盘/触摸、返回、窄屏及文本缩放。
  - 拟测试：`SourceSessionSyncSetupUiTest`、`SourceSessionSyncSettingsUiTest` 与平台wrapper接线；不会只测孤立开关Composable。
  - **退出**：配置流程和设置均实际可控，有准确保护/可用状态；i18n与格式通过。

### SB-14 — 图源级开关、状态与安全动作

- [ ] **SB-14**（约 1–2 人日；前置 SB-08/12，可与SB-13分文件并行）。责任：双端宿主源设置入口、共享会话状态、冲突/撤销反馈；不把宿主开关塞进扩展私有Preferences。
  - 红测普通源及非ConfigurableSource都可达会话区域，缺省true与显式false重启保留，源A/B和space隔离；域共享别名关闭时提示关联影响且无旁路上传。
  - 总关时每源选择保留；不支持源显示原因，不能装成已同步。关闭不清Cookie、不撤销远端；单源重新开启先收远端版本。
  - 本机清除与同步设备退出分别确认，取消零删除；冲突保留本机/使用收到完整组和返回焦点；离线远端撤销显示等待，不伪报所有设备已退出。
  - 拟测试：`SourceSessionSourceSettingsWiringTest`（两端）、`SourceSessionConflictActionsIntegrationTest`；真实UI→policy→HTTP/Git副作用断言。
  - **退出**：至少每平台一条完整路径，图源无插件设置也能控制；同时满足设计§9的可访问与反馈要求。

### SB-15 — 站点令牌适配与固定跨端样本

- [ ] **SB-15**（约 2–3 人日；前置 SB-04/07/12/14）。责任：站点会话adapter白名单与测试；不增加未证明可迁移的refresh token或设备材料。
  - 固定样本：Komiic Cookie组（含续期边界）、CCC声明的localStorage accessToken、花火/再漫画至少一个插件访问会话；另用Hikarinagi或WNACG验证受限路径会话恢复。
  - 先用脱敏固定fixture和真实生产adapter做红测，再实现导出/导入/账户验证；浏览器存储仅在声明origin/键访问，不遍历全localStorage。
  - 每样本两方向：初次登录、重启、改账号、过期/错误凭据、明确登出、离线重连；排除cf_clearance/设备密钥/不安全refresh token，不把传输成功当站点认证成功。
  - 拟测试：`SourceSessionSiteAdapterContractTest`、`SourceSessionBidirectionalIntegrationTest`。真实站点因账号权限/付费/限额失败单列观察，不计作宿主红绿结果。
  - **退出**：每个承诺样本都有版本/签名/hash和两向证据；未支持源保留明确状态，不扩大为所有中文插件承诺。

### SB-16 — 分层原生体验、资源与维护收口

- [ ] **SB-16**（约 2–3 人日；前置所有任务）。责任：受影响用户路径、性能记录、原生包装、既有能力状态与维护文档；不默认全量、finalParityAudit、正式版本或公开发布。
  - 复用有效逐任务结果，补尚缺的真实跨模块路径，不重复无新证据的整模块验证。审查协议/密钥/退出/并发/插件边界的未关闭问题，问题归还原任务修复并同范围复验。
  - 以同源码候选和隔离profile执行Windows、Mac、Android路径：作品/图源→登录→返回请求；总/源开关→真实双向交换→冲突/退出/重新登录。平台未完成不能整体勾选。
  - 设计§13场景采集体积/冷暖打开/内存进程树/关闭稳定期/10次开关；测试前固定噪声与回归阈值，报告Runtime独立占用和网页缓存，不引用聊天估算当实测。
  - 拟测试：复用前项已存在且受最终改动影响的指定类；原生场景由`WindowsSourceBrowserNativeTest`、`MacSourceBrowserNativeTest`、`AndroidSourceSessionWebViewIntegrationTest`承担。仅补跨端漏测场景，不新建聚合全量测试门禁。
  - 用户要求体验时走项目preview/Android candidate；主干包使用独立main-preview快照。签名/本机库/架构/缺运行库/退出清理按对应平台指南验证，报告实际产物和源码清单。
  - 更新维护设计与既有parity evidence的实际状态；公共README/website/changelog须待用户明确验收本次功能后另处理。
  - **退出**：承诺平台与样本都有可核验结果、限制/恢复指南和本地提交；若仍有阻塞保持未完成。正式发布需要用户另指定里程碑和审批范围。

## 4. focused 验证执行约束

上文新测试类均为拟新增，实施时先检查模块现有source set、JUnit/原生框架并创建测试，不能直接运行不存在的名字然后声称环境失败。沿用现有真实fixture/MockWebServer/Compose/native工具，不新增独立验收框架。

Gradle统一由协调器在同一worktree串行；示意命令（把占位符替换为本任务实际类）：

```powershell
python scripts/gradle-coordinator.py run --key <任务>-focused -- .\gradlew.bat :domain:jvmTest --tests <共享契约类> :domain:testDebugUnitTest --tests <同契约类> --no-parallel --max-workers=2 --console=plain
python scripts/gradle-coordinator.py run --key <任务>-desktop -- .\gradlew.bat :app-desktop:jvmTest --tests <真实接线测试类> --no-parallel --max-workers=2 --console=plain
python scripts/gradle-coordinator.py run --key <任务>-data -- .\gradlew.bat :data:jvmTest --tests <存储或transport测试类> --no-parallel --max-workers=2 --console=plain
```

Android app的具体变体按当前指南/任务实际配置选择；native测试不被JVM stub测试替代。格式只覆盖本任务文件。外层超时先查协调器status，不另起Gradle或全局杀Java。

专项审查覆盖公共Cookie机制、认证协议/保密存储、代际撤销和跨端应用，在下游使用前完成；可合并稳定任务簇，但不能把安全审查全部留到最后。实施会话按预算安排未实施者审查，document-only本轮复核不替代后续代码独审。

扩验须先给出focused无法覆盖的具体风险、最小范围和成本并获批准；本roadmap不包含自动全模块/全仓命令。提交、checkoff、会话结束和SB-16都不额外触发发布门禁。

## 5. 用户验收清单（实现后执行，目前均未运行）

- [ ] Windows作品详情/图源页 → 应用内网页登录 → 返回 → 原受限请求成功；未发起批量更新。
- [ ] Android现有WebView登录 → Desktop同步 → 支持源可访问；Desktop登录 → Android同样可用。
- [ ] Mac相同入口及双向会话路径 → 真正使用平台adapter，profile与日常浏览器隔离。
- [ ] 登录期间后台请求刷新Cookie → 返回网页不丢新Cookie；退出/过期后不被旧窗口复活。
- [ ] 同步首次配置 → 总开关默认开启；密码空间可用，无密码选择有明确解释和显式关闭路径。
- [ ] 已有None空间升级 → 开关仍开启、状态待保护；书架同步继续，零明文登录材料上传。
- [ ] 设置总开关关闭/单源关闭 → 对应设备停止上传与应用，本机仍能阅读；重新开启不重放旧payload。
- [ ] 花火/再漫画/東立改账号、禁漫立即签到、哔咔请求期登录 → 达到固定插件版本行为。
- [ ] CCC等非Cookie登录材料 → 经过声明adapter后跨端可用；设备绑定材料明确留在本机。
- [ ] 两端并发不同账号/显式退出/离线设备重连 → 出现可操作冲突或撤销，旧会话不自动恢复。
- [ ] 关闭应用内网页 → 不残留本任务拥有的窗口/事件/任务；未打开网页时普通启动和阅读无网页进程。

## 6. 实施证据登记

每个已完成任务在此追加一条：`任务ID | 基线+差异 | 有效红测原因 | focused命令与实际结果/零跳过或原因 | 平台/原生边界 | 独审问题与关闭 | 实现commit | 剩余风险`。原始日志留在已有测试输出/忽略的coordinator目录，文档记录可复核路径；不逐任务复制大型日志。

最初规划轮次仅编写两份文档；前期 56 项测试仍不计入新能力完成证据。下述为后续实施轮次的实际结果，未接触用户账号；目前仅 SB-01 已完成。

### SB-01 — 2026-11-15 原生 HTTP 闭环子集（未完成整项）

- 基线：独立 worktree `D:/Codex/worktrees/mihon-source-session-20261115`，HEAD `ee4a865aba871fe5fe6443c1452a6060fc407a75`。新增 Windows x64 C ABI/STA bridge、现有 JNA 消费的 `WindowsSourceBrowserHost`、显式 opt-in 的 native 测试构建和维护说明；未改共享 Cookie 实现、同步、页面入口或默认打包。
- 工具及来源：MSVC `14.44.35207`、Windows SDK `10.0.26100.0`、本机 Evergreen Runtime `157.0.4341.46`；SDK `Microsoft.Web.WebView2 1.0.3537.50` 从官方 NuGet 下载，nupkg SHA-256 `5ea526bbd728adda0da4d31219267e96460494a427e4894c4e09d9f320f4b9aa`。只准备 SDK，未安装/下载 Runtime。DLL 的来源、架构、ABI、源码和产物摘要位于同目录 `mihon-source-browser.build.json`；产物是忽略目录内的验证材料，不是用户体验包。
- 有效红测：`sb01-red-20261115`，真实 `DesktopCookieJar`/OkHttp 同一 Request 先得到 401，现有 unavailable opener 没有回传会话，最终期望 200 实得 401；XML 为 1 项失败、0 跳过，非构建或 missing class 失败。
- 真实绿测：本地 HTTP 表单 POST → 302 → native CookieManager 全 profile 枚举 → 受控夹具拥有的完整集合 → 既有 `DesktopAuthenticatedSessionCommitter` → 同一 Request 200。断言 HttpOnly、hostOnly、`/api` 与 `/other` 两个 path、session expiry 为 null、持久 Cookie expiry。测试中的 ticket 拼接只消费此受控完整集合，不是通用 Cookie reconcile 或真实用户入口接线。
- 生命周期补测曾失败：`sb01-lifecycle-20261115` 的 HTTP 用例通过，但重复开关后 Chromium 文件仍被占用，JUnit 无法删除隔离 profile；另取消时关闭的 dispatcher 返回阶段被误判为 cleanup 失败。修正为释放 COM 后等待实际 WebView BrowserProcessId 对应的稳定进程句柄退出，再释放 profile 锁；校验 PID/创建时间，失败保留 cleanup-pending owner。关闭用外层 NonCancellable/内层 IO，初始化取消继续传播。保留首次失败日志，不以无故障结果猜测原因。
- 独审反馈已纳入本子集：事件 weak owner 与 token 解绑、有界宿主命令队列/停止门禁、STA/回调异常收口、初始化失败及取消后的可重试 owner、JNA 不在 EDT 等待、精确 DLL/ABI 检查、SDK opt-in 和单独资源 property。主代理已独立核对关键 native/JNA/构建路径、最终 XML 与格式日志，本子集首轮审查问题已关闭；本条证据随实现提交保存（可用本节 Git blame 定位）。完整 SB-01 验收仍未通过。
- 最终 focused 命令（协调器 key `sb01-final-focused-20261115`）：

  ```powershell
  python scripts/gradle-coordinator.py run --key sb01-final-focused-20261115 -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserNativeTest -PincludeSourceBrowserNative=true :app-desktop:jvmTest --tests mihon.desktop.network.DesktopBrowserLoginAdapterTest --offline --no-parallel --max-workers=2 --console=plain
  ```

  `BUILD SUCCESSFUL in 20s`；本轮 XML：原生 4 项、既有 adapter 6 项，均 0 失败/错误/跳过。覆盖 DLL 缺失、无效 owner 初始化失败、profile 排他与实例隔离、初始化取消、重复关闭、重开，以及 HTTP 闭环。未运行完整模块/全量、正式构建或 preview。日志在 `.gradle-coordinator/`，XML 在 `app-desktop/build/test-results/{nativeWindowTest,jvmTest}/`。Kotlin/Gradle 三个改动文件使用缓存的项目 ktlint `1.8.0` 定向格式化；未扩大 lint 到无关文件。
- 剩余 SB-01：HTTPS/Secure、父域 Cookie、Cookie 写入、缺 Runtime 的真实环境、真实站点、代理/网络策略、pane 与 owned HWND 比较、返回/焦点/中文输入/DPI/弹窗，以及设计 §13 的十次开关和完整资源指标验收均 **NOT_RUN**；测试前须另固定同机噪声/阈值。当前 owned HWND 仅为候选，未冻结宿主形态。适配器仅由测试宿主消费，不声称图源/作品用户入口已完成；后续默认打包须显式准备固定 SDK 并纳入统一资源目录。详细维护边界见 [native README](../../app-desktop/native/windows-source-browser/README.md)。

- 内聚性说明：本次超过 400 行，均围绕同一 Windows native port 的 ABI/STA、JNA adapter、构建来源与真实 HTTP/生命周期测试；不拆开不可独立编译验证的接线，不扩大到页面或共享会话机制。

### SB-01 — Cookie 播种与首次导航屏障续批（未完成整项）

- 基线 `905174cf432b0f3f915ccb500e724df26b0144bb`，仍在同一隔离 worktree。只扩展 native/JNA port、对应测试及维护材料，不改 SB-02 共享合并算法、全局网络或页面。改动超过 400 行的主要原因是端到端播种/拒绝/取消夹具和 ABI 加载契约；这些共同保护同一 native 边界，不拆出未接线的服务。
- 有效红测 `sb01-seed-red-20261115`：真实 WebView 的首次 HTTP 请求在没有播种时，期望 200、实际 401；1 项失败、0 跳过。随后新增 ABI 2/x64（`20064`）及 STA `sb_cookie`，支持 session/expiry、host/domain、path、Secure/HttpOnly/SameSite。`navigate(url, initialCookies)` 在任何原生写入前验证整批输入，持同一 host monitor 完成写入，再异步枚举并确认值/关键属性或过期删除，全部确认后才发首个导航；拒绝或未确认时零导航，已写入的部分仅留隔离 profile，不承诺原子事务。
- 原生验证：同一首次 WebView 请求由 401 变 200；session expiry 为 null，两个不同 host/domain 与 path、Secure、HttpOnly、SameSite 三种值及过期删除经 native API 读回。非法输入零写入；引擎拒绝非法 `__Host-` Cookie 时零 HTTP 请求且成功导航计数为 0。受控目标 host 的完整枚举结果再进入既有 committer/jar，真实 OkHttp 请求由 401 变 200；Secure 的生产 jar URL 匹配是独立断言，不计作 HTTPS 网络验证。
- ABI 失败反馈：测试专用静态 C++ 源生成 ABI 1、缺 ABI 导出、ABI 2 但缺必需导出的三种小 DLL。精确路径真实加载后均在 runtime/profile 访问前返回 AbiMismatch；全部 ABI 2 导出预检防止懒绑定 LinkageError。`sb01-seed-green-20261115` 曾发现被拒绝 DLL 未卸载导致 JUnit 无法删除测试目录，现已在拒绝路径显式卸载并通过重验。测试 DLL 输出在 `build/windows-source-browser/test-fixtures`，不进入 appResources，清单记录其源码和摘要。
- 取消有效红测 `sb01-seed-cancel-red-20261115`：测试持实际 host monitor，ThreadMXBean 确认生产 IO worker 真实 BLOCKED 在该锁上，再取消并放锁。未加锁内取消检查的生产实现实际发出 1 次 HTTP 请求，期望 0；1 项失败、0 跳过。修正为取得锁后、每次写入前、读回前及导航前检查当前 Job；已提交的写入/导航不撤回。精确发生在原生写入/确认瞬间的取消竞态仍 **NOT_RUN**，不用此用例替代。
- 最终 focused 命令（key `sb01-seed-final-focused-20261115`）：

  ```powershell
  python scripts/gradle-coordinator.py run --key sb01-seed-final-focused-20261115 -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserNativeTest -PincludeSourceBrowserNative=true :app-desktop:jvmTest --tests mihon.desktop.network.DesktopBrowserLoginAdapterTest --offline --no-parallel --max-workers=2 --console=plain
  ```

  `BUILD SUCCESSFUL in 21s`；XML 为 native 7 项、既有 adapter 6 项，0 失败/错误/跳过。包括原 4 项 native/6 项 adapter 的相关回归；未运行完整模块/全量或正式构建。原始日志在 `.gradle-coordinator/`，XML 在原测试结果目录。项目 ktlint 1.8.0 仅覆盖本批三个 Kotlin/Gradle 文件，格式及最后只读核验结果在本批完成回执记录。
- HTTPS 只读评估：仓库目标 test 资源没有现成证书夹具；本机 CurrentUser/My 的两张有效期内 CN=localhost 开发证书，在 `DisableCertificateDownloads=true`、`RevocationMode=NoCheck` 的系统离线链验证中均返回 `UntrustedRoot`。未加载私钥、导出 PFX、启动 HTTPS、安装信任或加入生产 TLS 忽略开关。HTTPS 保持 **NOT_RUN**；`.source.test` 父域只验证元数据，真实父域网络导航也保持 **NOT_RUN**。需另选既有可信证书或安全隔离信任方案，不能降低验收。
- 主代理已独立核验本批 native/JNA/构建与取消接线、有效红测及最终 XML/格式日志，首轮问题已关闭；本条证据随实现提交保存，可用本节 Git blame 定位。SB-01 仍 active 且不勾选，HTTPS、宿主比较/中文/DPI/焦点、十次资源等缺口不推进给 SB-02。

### SB-01 — 十次资源检查与可见夹具准备

- 基线 `15f752ef27bf4b34e42832dc3b2eeff7b9e0c433`。只增加 native 测试、显式可见夹具的 runner 参数及维护说明，不改 production host。最小资源验证执行真实 production host；不把它扩大为完整 SB-16 基准。
- **执行前固定门槛**：同一隔离 profile，2 次暖机后 10 次测量；每次关闭后稳定 250ms，取 3 个间隔 50ms 的 JVM HANDLE 样本中位数，暖机后同法确定基线。每次须不超过基线+16、末次不超过基线+8；拒绝 10 样本全部非递减且至少 8 次严格增长。每次本次 browser/捕获子进程须在 5 秒内全部退出，当前 JVM 浏览器 HWND 数为 0，profile 锁可独占打开；无强制 GC、无自适应阈值。该门槛已在测试前交主代理确认，没有测后放宽。
- 实际结果：`WindowsSourceBrowserResourceNativeTest` 暖机后基线 **857**，10 次 HANDLE 中位数为 **[851, 851, 847, 847, 847, 847, 847, 847, 847, 847]**。每次捕获实际 browser 及子进程共 6 个，关闭后全部退出，HWND=0、profile lock=released。测试首次运行通过，未发现本批需修复的 production 缺陷；下降样本仅作观察，不推断因果。
- focused 命令（key `sb01-resource-20261115`）：

  ```powershell
  python scripts/gradle-coordinator.py run --key sb01-resource-20261115 -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserResourceNativeTest --tests mihon.desktop.network.WindowsSourceBrowserNativeTest -PincludeSourceBrowserNative=true --offline --no-parallel --max-workers=2 --console=plain
  ```

  `BUILD SUCCESSFUL in 32s`；资源测试 1 项及既有 native 7 项均 0 失败/错误/跳过。原始样本在 `app-desktop/build/test-results/nativeWindowTest/TEST-mihon.desktop.network.WindowsSourceBrowserResourceNativeTest.xml`。后续仅格式和可见日志参数调整；最终 `sb01-resource-precompile-20261115` 定向格式+`jvmTestClasses` 9 秒通过，没有启动 GUI。既有生产/adapter 未改变，不重复完整模块或无关测试。
- 可见准备：`WindowsSourceBrowserVisibleFixtureTest` 默认按独立 tag 排除，复用 JUnit native runner 及单个 127.0.0.1 HttpServer；中性中文输入、记录按钮、缩放元数据和返回按钮，不涉及账号。仅显式双 opt-in 才启动；固定新鲜 id/profile，启动前即时输出实际 JVM PID/java 路径、profile、动态端口、窗口标题、页面和关停 URL，操作者须结合 CUA 当前窗口对象绑定。POST 同一夹具的 `/close`、Escape、WM_CLOSE 或 180 秒交互等待结束都经本次实际 `host.close()` 收尾，随后停止服务器；不按进程名杀进程。
- 本阶段 **未启动可见夹具或 CUA**，中文/缩放/焦点/返回实际观察由主代理本轮末尾另记。夹具 JUnit PASS 只能说明宿主生命周期，超时也不代表交互验收成功。精确启动/关停说明见 [native README](../../app-desktop/native/windows-source-browser/README.md#可见中性夹具仅显式启动)。完整内存/CPU/GPU/缓存/包体基准、HTTPS、pane 比较等仍未完成，SB-01 不勾选。

- 主代理独立核验资源测试、runner、XML 与定向格式/预编译证据后，在本轮末尾执行可见尝试：key `sb01-visible-20261115-a`、fresh profile `sb01-cua-20261115-a`，实际 test JVM PID 58640、browser PID 23480，独立 127.0.0.1:59823。使用无窗口 helper 包装 foreground coordinator，并为 Python 创建的控制台子进程显式设置 CREATE_NO_WINDOW；未隐藏用户终端。CUA 返回唯一匹配 Java 路径/标题的窗口，可访问性树包含本地中性字段、按钮与 devicePixelRatio=1.5；但连续两次实际截图均为稳定空白，未确认是捕获限制还是候选呈现问题，不作因果判断。没有派发点击、键盘或文字输入，中文/焦点/缩放/Escape 均未验收。
- 已停止 CUA 后续输入/截图，以本次 `/close` 一次 POST 返回 200 正常关停，协调器 exitCode=0，test JVM/browser 精确 PID 均已退出。夹具通过仅说明生命周期收尾，不表示交互通过。未修改系统显示/安全设置，未重复重建或扩大验证。该证据随本批资源/夹具提交保存；SB-01 保持 IN_PROGRESS，后续须先解决可见观察缺口及 HTTPS 等未完成条件，再推进下游。


### SB-01 — 本地 HTTPS 与呈现诊断续批

- 基线 `1b13d4e0b3`，仍在同一隔离 worktree。此批仅扩展测试/构建夹具与维护证据，production bridge、JNA port 和默认打包未改变；不是新增产品 TLS 信任例外。测试增量围绕同一 native 边界，超过 400 行是精确证书/请求隔离与实际 TLS、内部呈现夹具的共同需要，不另建控制服务或复制生产实现。
- HTTPS 前置已补齐：测试 C++ 编译单元直接 include 同一 production `source_browser.cpp`，额外导出只存在于 `build/windows-source-browser/test-fixtures/browser/mihon-source-browser.dll`。现有 JDK keytool 生成两天有效的 PKCS12（仅 build 目录、虚构测试密钥，UTC 日期作为构建输入每天刷新）。没有安装系统信任、改 hosts、访问用户私钥或引入 TLS 忽略 flag。OkHttp 只信此临时证书，保留默认 hostname 验证，两个 `*.localhost` 名称仅解析至 loopback。
- 测试 DLL 仅对两个精确 HTTPS origin（含端口）、本次叶证书 PEM 与预期 authority-invalid 状态允准；独审指出 ALWAYS_ALLOW 可缓存后，补 WebResourceRequested origin 白名单及真实跨端口负例，不靠证书事件次数猜边界。生产 DLL 无 TLS/presentation 测试导出由实际加载验证。该测试信任配置只为本地 TLS 夹具，不代表产品支持用户自签证书。
- `WindowsSourceBrowserHttpsNativeTest`（key `sb01-https-focused-20261115`）实际四项零失败/错误/跳过，24 秒完成：HTTPS 表单 POST/302 从 `sb01.localhost` 跳转至 `api.sb01.localhost`，真实服务 Host 集合证明跨主机请求；Secure/HttpOnly/父域/path/expiry 经 native Cookie API 进入受控完整会话、既有 committer 和生产 jar，使同一个 OkHttp HTTPS Request 由 401 变 200；该 Secure Cookie 不发送到 HTTP。错误 pin 零 HTTP 请求；相同证书/主机的白名单外端口也零服务请求；生产 DLL 无测试导出。

  ```powershell
  python scripts/gradle-coordinator.py run --key sb01-https-focused-20261115 -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserHttpsNativeTest -PincludeSourceBrowserNative=true --offline --no-parallel --max-workers=2 --console=plain
  ```

- 呈现诊断不是产品失败测试：初次隐藏父窗下 controllerVisible 实测 0，早期预期 1 的诊断假设不成立，未修改 production。窗口/client/bounds、DPI 144、per-monitor awareness 2、rasterization 1.5、zoom 1、parentMatches 1、capture affinity 0（known 1）、iconic 0 均已读取。原始隐藏条件 CapturePreview 等待 30 秒返回 -3；test-only 显式 put_IsVisible(TRUE) 后父窗仍隐藏（windowVisible 0）、controllerVisible 1，后续 CapturePreview 取得 939×665 PNG，四象限 RGB 精确为 `[e02030,20b040,2050e0,e0c020]`。这只证明受控隐藏条件下的内部渲染，不推断上一轮可见窗口或外部 CUA 空白原因。
- `sb01-presentation-visibility-probe-20261115` 单类 1 项零失败/错误/跳过，43 秒完成（含前述 30 秒有界等待）。原始 metadata/preview 在忽略的 `app-desktop/build/diagnostics/source-browser/presentation-1794722264398/`。可见 fixture 增加显式 `sourceBrowserVisibleDiagnostics`，仅选测试 DLL 并一次只读打印真实可见窗口元数据；不改 controller 属性、不 CapturePreview、不激活或输入，默认 fixture 仍使用 production DLL。
- 独审：实施者与审查边界分开，主代理审查 presentation/runner，实施代理独审主代理编写的 TLS 隔离；证书缓存反例已补真实请求白名单及负例。正式源码无产品行为改动，未为诊断假设添加修复；格式及预编译/本轮原生操作结果在收尾时追加。SB-01 尚不勾选，宿主形态比较、完整可见焦点/中文/DPI/弹窗体验及其他剩余要求继续保留。

- 最终定向 ktlint 检查和 `jvmTestClasses`（key `sb01-presentation-final-precompile-20261115`）10 秒通过；补入的 controllerVisible=1 断言直接对应已观察的原始 after metadata，未重复执行 30 秒 probe。此前 HTTPS 4 项与内部呈现 1 项原始结果仍适用；production 未改，不扩验无关模块/adapter。
- 本轮末尾原生尝试（key `sb01-visible-20261115-b`，fresh profile `sb01-cua-20261115-b`）：实际 JVM PID 8300、browser PID 9000、localhost:58253，使用本机已核对的无窗口包装；选择与实际 PID/Java 路径和 HWND 元数据相符的 CUA 返回对象。真实 visible=true metadata 为 windowVisible=1/controllerVisible=1、bounds/client 938×664、DPI144/aware2/raster1.5、autoScale1、affinity0。未重复同条件截图；只读新的可访问性树后，`sky.click` 字段索引返回 `coordinate input geometry is unavailable`，再次观察焦点仍是外层 window；单次原生 Tab 后焦点仍为外层 window，未键入文字，未用 set_value 等方式替代真实键入。中文、Tab 进入网页、缩放、Escape 均未通过本轮验收；未据此归因于工具或产品，后续须验证焦点接线/工具输入边界。
- 已停止后续输入与观察，以该实例 `/close` 一次 POST 返回 200，协调器 exitCode=0，精确 JVM/browser PID 均退出。没有重新编译或长诊断占用桌面；本批维护记录与测试随实现提交保存。SB-01 保持 active/未勾选，整体 roadmap 未完成；下一步围绕已取得的可见状态和输入结果继续，不把该问题传递为下游已完成前置。


### SB-01 — 焦点接线、AWT 承载比较与 native 模块生命周期

- 基线 `341012d06b`；本批仍在同一独立 worktree，两个实施/审查代理按文件边界分工，Gradle 由唯一协调者串行。原生 production 只改宿主焦点事件与模块/窗口类生命周期，不改共享 Cookie、同步、页面入口或默认打包。跨 test-only 观察器、AWT 真实 peer、隔离子 JVM 与统一构建接线的增量虽超过 400 行，均保护这一相同 native 边界，不拆成未接线设施。
- 有效焦点红测：`sb01-focus-all-red-20261115`，真实 hidden HWND 经 production windowProc 的 WM_SETFOCUS、Tab、Shift+Tab 三种事件对实际 COM controller 的委托均为 expected 1 / actual 0；observer 先直接委托实际 COM 校准为 calls 1/reason 0/HRESULT 0，非源码/符号或环境失败。最小实现把 WM_SETFOCUS 转 PROGRAMMATIC、宿主 Tab/Shift+Tab 转 NEXT/PREVIOUS，并在停止/缺 controller 时保持零委托。`sb01-focus-reentry-red-20261115` 校准隔离后的真正事件已 PASS；之前所谓“重复委托”来自测试直接校准与生产事件两个入口，并未证明产品事件自重入，未强加去重门禁。该接线测试不替代可见 DOM/OS 焦点验收。
- `WindowsSourceBrowserHostShapeNativeTest` 比较真实 hidden AWT Frame owner 与 Canvas HWND（没有伪造 Win32 父窗），同一 production controller 在两模式各经历三种尺寸、DPI/rasterization/parent/thread 读回、内部四色像素及 production.close。owned resize 依赖实际 WM_SIZE；pane 的 bounds/move 同步明确仍是 test-only shim，未冒充 production 接线。PNG 每轴 <=1px 的取整容差在首次 shape 执行前即依据既有 150% DPI 观察冻结，native bounds/client 仍要求精确匹配，颜色门槛未改。
- 首次 shape 2 项失败只在 EDT Frame.dispose 返回后立即要求 HWND 为 0。核对本机 Adoptium 21.0.11.10 与匹配 [OpenJDK AwtObject](https://github.com/openjdk/jdk21u/blob/jdk-21.0.11%2B10/src/java.desktop/windows/native/libawt/windows/awt_Object.cpp#L61) / [AwtComponent](https://github.com/openjdk/jdk21u/blob/jdk-21.0.11%2B10/src/java.desktop/windows/native/libawt/windows/awt_Component.cpp#L274) 的 deferred-delete 链后，改为先断言 Java peer 不可 display，再按固定 5s/25ms 观测原始 HWND 必须归零。`sb01-shape-recheck-20261115` 2 项全过；owned 首样 0ms 已归零，Canvas 的 Frame 0ms 仍在、30ms 后归零；没有修改 production 或放宽最终回收门槛。两 primitive 可行不表示最终宿主形态已冻结：最终 Compose BrowserWindow+Canvas 或主窗口 pane 仍须接真实 Compose 工具栏、焦点/Tab/Escape 分层、关闭还焦、move/DPI/遮挡及 popup，不允许另造 Win32 工具栏替代设计 §9.2。
- `WindowsSourceBrowserRuntimeNativeTest`（key `sb01-runtime-missing-focused-20261115`）1 项 PASS/0 跳过：真实加载完整兼容 ABI、runtime provider 返回 -1 后，工厂返回 RuntimeMissing，原生 open 计数 0 且不创建浏览器 profile。此为受控 provider 失败契约，不代表在无 Runtime 的真实系统已验收。
- 混合回归首次出现硬故障（`sb01-focus-native-regression-20261115`）：Test Executor 35 退出 `0xC000041D`，没有新 XML。Windows Event1000/1001 证实 callback 进入 `mihon-source-browser.dll_unloaded`（先 `0xc0000005`，后 `0xc000041d`）；WER 模块 timestamp `0x9275242A` 精确匹配 test browser DLL，production DLL 为 `0xA561C30D`。未加载大 dump，未将其当 Gradle 环境失败，未继续盲目重启。具体哪一个 JNA wrapper/GC 时点触发释放未据此臆断。
- 隔离子 JVM 有效红测 `sb01-module-lifecycle-owner-red-20261115`：真实窗口类 GCLP_HMODULE expected test DLL / actual java.exe，子 JVM 正常 exit 1（非 parent 崩溃或 classpath 环境错）。修复在 profile 锁成功后、registry/thread/callback 发布前，以本编译单元地址线程安全一次 PIN 当前 bridge，并以真实 DLL HINSTANCE 注册/创建本模块局部窗口类；只有 ALREADY_EXISTS 且 HINSTANCE/WNDPROC 均匹配时可复用。拒绝 ABI、单纯 runtime probe 或锁冲突在 PIN 前；进入初始化后即使随后失败也会保留该 bridge 映像/类到进程结束，同路径覆盖/卸载/更新须新进程。COM、窗口、浏览器进程和 profile 锁仍按原有 close 回收。
- `WindowsSourceBrowserModuleLifecycleNativeTest`（key `sb01-module-lifecycle-green-20261115`）1 项 PASS/0 跳过：隔离 javaw 子 JVM 的 fixture-first / production-after-release / fixture-reopened 三次 module handle 与完整路径均匹配实际 DLL；主动 release default 与同 classloader 的 JNA wrapper 后，OS 无增 ref 探针仍确认 image mapped，随后 mixed reopen 成功，子 JVM exit 0。旧 closed wrapper 不再使用。使用执行期解析的 test classpath 文件和 Java argfile，不反射 Gradle 私有 classloader、不复制依赖表；crash dialog 模式仅限子进程，不改系统设置。
- 未实施者对 native 模块实际 diff 独审通过，覆盖 PIN 地址/时机、模块局部并发初始化、失败关锁、窗口类严格复用及原有资源链；固定映像的代价按 [Microsoft PIN 文档](https://learn.microsoft.com/en-us/windows/win32/api/libloaderapi/nf-libloaderapi-getmodulehandleexw) 与 [窗口类规则](https://learn.microsoft.com/en-us/windows/win32/winmsg/about-window-classes) 维护。
- 受影响混合 focused（key `sb01-module-mixed-regression-20261115`）最终 44 秒 PASS：Native7/Resource1/HTTPS4/Focus1/Module1/Shape2/Runtime1，共 17 项、0 失败/错误/跳过；此为指定类范围，不是完整模块或全量。production DLL 本轮实际文件 232,960 bytes、SHA256 `41f94b6d79edca5872a75d8077d0830f35f80d9adc186b5007c2ad8b765a951c`（磁盘文件值，不是常驻内存/包体测量），来源仍见构建清单。最后格式/预编译与本轮末尾原生操作另在下条记录；SB-01 仍不勾选。

- 最后 `sb01-focus-module-format-precompile-20261115` 定向 ktlint 六个 Kotlin/Gradle 文件与 JVM test classes 8 秒 PASS；之后 production CPP 与 17 项通过时相同，仅格式/注释/维护说明变化。主代理核对最终 7 类 XML 合计 17 项全零失败/错误/跳过，并结合未实施者 native 模块审查关闭本批代码问题；本条证据随本批修复提交保存。
- 本轮末尾可见尝试 key `sb01-visible-20261115-c`、fresh profile `sb01-cua-20261115-c`：JVM30456/browser58748，实际父子进程/路径已核对；session1、WinSta0、host desktop Default、input desktop Default/error0。CUA 激活后同实例 GET /metadata 证实 foregroundPid=30456，threadFocus 从0变为非零子窗；controller/window均可见，DPI144/raster1.5。新候选一次当前截图仍为空白，未继续重复捕获；可访问性焦点从外层区域进入网页文档，但两次单独 Tab 及其后稳定观察均仍报告文档，未证实 editable input 聚焦。没有键入文字、调用 set_value 或打开中性弹窗；中文/网页内Tab/缩放/弹窗/Escape 仍未验收，不以协议层 COM 转发通过替代。
- 已停止输入/观察。收尾 POST 时该服务已退出，连接被拒绝；没有据此重复启动或强杀。日志有 SB01_VISIBLE_CLOSED，协调器 exitCode=0，精确 JVM/browser PID 均不存在，确认实例已正常完成 finally 收尾；未由现有日志推断具体是哪种关闭触发。夹具的180秒上限保留，不凭 JUnit PASS 宣称交互验收完成。下一步应以实际 DOM/加速键事件观测区分“输入未到达”与“可访问性焦点呈现”，并接最终 Compose 组合宿主；SB-01/整个 roadmap 都保持未完成。


### SB-01 — 真实 Compose 窗口与 Canvas 接线续批

- 基线 `ab6014018b`。本批把此前 primitive 比较推进到真实 production Compose Window、Material 工具栏和 SwingPanel/Canvas adapter；仍属于 SB-01 宿主可行性，不提前声明 SB-03 的作品/图源入口、DI、代理/headers、Cookie reconcile 或原请求恢复完成。超过 400 行的增量围绕同一宿主 ABI、窗口生命周期及真实组合测试，未增加第二套导航或同步系统。
- 固定窗口契约：复用 DesktopTheme、Material、Moko base/zh 字符串；显示目标域、加载、错误、重试、网页焦点及返回。owner 必须以 hidden anchor 创建 native host，再 attach 实际 Canvas；正常返回先执行 owner 保存回调，失败保留网页并显式重试，成功才 native.close → Closed → Compose Window 移除/peer 释放。外部 owner 必须先 await closeAndJoin 再卸载；任意外部强制移除 peer 不保证上述顺序，只保留 CleanupPending 所有权并尽力收尾，不伪称已安全保存会话。
- ABI 升为 3，旧 ABI 2 明确拒绝。attach 同一真实 parent 仅同步 client bounds、可见性及位置，不反复 reparent；焦点请求只有同进程、可见、非最小化且前台 parent 已有实际 OS 焦点时才向真实 controller 委托，不主动激活/抢焦点。MoveFocusRequested 通过弱 owner、关闭解绑和串行状态供 Compose 把 Tab 边界交还工具栏；COM 事件契约测试不能替代真实键盘源验收。
- 已确认的有效红测：`sb01-attach-red2-20261115` 实际 Canvas HWND 与 controller parent 不同；`sb01-exit-red-20261115` attached parent 已通过但实际注册 handler 的 Handled 为 0；`sb01-composed-red-20261115` 真实 Compose/SwingPanel 的 Canvas parent expected 42276558 / actual anchor 2232036，另捕获 anchor WM_SIZE 错误覆盖 attached Canvas bounds。最小实现接入真实 attach，并只让 anchor 自己仍是 parent 时消费其 WM_SIZE。并非类缺失/构建失败造成的红测。
- 中性输入夹具复用单个 loopback 页面，DOM 实际事件回显 activeElement、document.hasFocus 与按键/输入计数，服务端只记录已收到的有限事件（每条最多 4KiB、固定类型计数及最后一条），不以观察器制造输入成功。显式 Compose 可见 fixture 复用 production Window/Session，并记录关闭原因；JUnit 生命周期通过不等于中文输入、缩放、弹窗或 Escape 已验收。

- 第一轮 `sb01-composed-green-init-red-20261115` 停在测试返回类型/格式检查，未执行行为测试，不计有效红测。机械修正后 `sb01-composed-green-init-red2-20261115` 32 秒完成：Attachment 1 项、真实 Compose 返回组合 1 项、事件夹具 HTTP 3 项均 PASS/零跳过；初始化契约 1 项按预期失败。主代理已读取原始 XML 核对。
- 初始化有效红测由 test-only 编译单元直接 include production source，在真实引擎初始化 ready 后通过相同 STA 注入 E_FAIL，再交回真实 JVM factory；旧实现实际返回 Opened，而测试期待 Unavailable/InitializationFailed。此测试仅证明受控初始化失败契约，不声称 WebView2 自然拒绝过事件注册。修复要求 ready 同时满足 CookieManager 存在与初始化 HRESULT 成功，拒绝失败 owner 并按既有关闭链释放 profile 锁；失败测试及相同范围补验随最终结果记录。

- `sb01-monitor-red-init-green-20261115` 31 秒：初始化失败契约已 PASS（ready=false、InitializationFailed、真实 profile 锁释放）；原 Compose 返回项仍 PASS，新增监控项有效红为 expected Failed / actual Ready。该用例由真实 Material 返回动作进入公开 owner callback，callback 实际关闭 native host 后抛错；StateFlow 即时记录 Return 失败，再检查真实 state() 异常不得永久保留 Ready，Canvas/Window 必须仍存在。最小修复将取消独立传播，其它异常与返回 callback 的最终状态通过同一 session lock 串行化后反馈 Failed；正常 Returning/Closed 不被误报。主代理已核对两类原始 XML，未把并行编译/格式失败算作产品红测。

- 最终 `sb01-composed-final-focused-20261115` 73 秒 BUILD SUCCESSFUL：指定 10 类 native 共 21 项（既有 Native7/Resource1/HTTPS4/Focus1/Module1/Shape2/Runtime1，加 Attachment1/Compose2/Initialization1），另事件夹具 JVM 3 项，全部 0 失败/错误/跳过；本批定向 ktlint 及 git diff --check 通过。主代理独立读取全部 XML，复审 native 执行时 parent/focus guard、弱事件解绑、初始化失败、session 取消及有序 close 的实际实现，前述问题关闭。原始日志含 Chrome_WidgetWin_0 unregister Error1411 行，但测试及现有窗口/进程/锁资源断言均通过，仅记录观察，不据此作因果推断或扩大验证。
- 可重现的同范围命令如下；本次另经忽略目录的定向 ktlint init script 只检查本批文件，不运行完整模块/全量/发布构建：

```powershell
python scripts/gradle-coordinator.py run --key sb01-composed-final-focused-20261115 -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserFocusNativeTest --tests mihon.desktop.network.WindowsSourceBrowserHostShapeNativeTest --tests mihon.desktop.network.WindowsSourceBrowserHttpsNativeTest --tests mihon.desktop.network.WindowsSourceBrowserModuleLifecycleNativeTest --tests mihon.desktop.network.WindowsSourceBrowserNativeTest --tests mihon.desktop.network.WindowsSourceBrowserResourceNativeTest --tests mihon.desktop.network.WindowsSourceBrowserRuntimeNativeTest --tests mihon.desktop.network.WindowsSourceBrowserAttachmentNativeTest --tests mihon.desktop.network.WindowsSourceBrowserComposeWindowNativeTest --tests mihon.desktop.network.WindowsSourceBrowserInitializationNativeTest :app-desktop:jvmTest --tests mihon.desktop.network.SourceBrowserInputFixtureTest -PincludeSourceBrowserNative=true --offline --no-parallel --max-workers=2 --console=plain
```

- 实际 production DLL 242,688 bytes，SHA256 `86938db2b07eb3082dede50c29a6ce4365ec73e3195998ae838d86216cec89d7`；ABI3/x64、SDK 1.0.3537.50、MSVC14.44.35207/Windows SDK10.0.26100.0，与构建来源清单一致。这是磁盘 native 文件，不是预览包或内存测量。本批尚无作品/图源入口或可交付体验包；末尾可见观察单独记录，SB-01/roadmap 仍保持未完成。

- 末尾实际 Compose 可见验收：key `sb01-compose-visible-20261115-d`，fresh profile `sb01-compose-cua-20261115-d`，实际 JVM43132、Adoptium21 java.exe、loopback50262，与 CUA 返回的唯一 `Source webpage — 127.0.0.1` 窗口匹配。无窗口 helper/CREATE_NO_WINDOW 启动；本轮截图真实显示 Compose 工具栏及网页内容，不再是空白；不能据此反推此前空白的原因。
- 实际操作：点击中文字段后 DOM 显示 INPUT#words/documentFocused=true，尽管 UIA focused_element 仍报告 document；工具键入“你好，世界”，截图及字段值确认文字，实际 beforeinput/input 各1。单次 Tab 后 DOM 转 BUTTON#record，Enter 触发记录并显示相同文字；点击本地弹窗按钮后实际 alert 在网页上方显示、可读，popup-open=1。此为工具 Unicode 输入，不冒充实体中文 IME 候选窗验收；当前 devicePixelRatio=1.5/width946，不代表跨 DPI 或缩放已通过。
- **新发现、尚未修复的真实产品失败**：alert 显示时单次 Escape 后弹窗关闭，但整个 Compose 浏览器也随后退出；稳定窗口枚举无该 Java 窗口，日志同步记录 owner return、Closed。未满足设计§9.2“弹框先消费 Escape”，不能凭隐藏测试全绿勾选 SB-01。根按桌面归还规则停止全部输入/观察，不在前台占用期修改/重编译；下一轮应先为这一真实 Escape 分层失败建立回归并最小修复，再复验受影响路径。
- 收尾已由本次 Escape 进入正常 session/host finally：terminal reason=compose-or-native-return，事件22条（popup-open/close各1、record1、input1），SB01_COMPOSE_VISIBLE_CLOSED，协调器exit0；精确 JVM43132不存在，本profile WebView2查询无返回。未额外POST、未强杀用户进程。JUnit PASS只证明本次生命周期正常收尾，**不表示Escape交互验收通过**。真实双向Tab跨工具栏、缩放、跨DPI及完整输入法仍未验收，SB-01和完整roadmap保持active/未完成。


### SB-01 — 默认网页弹窗的 Escape 分层修复

- 基线 `4b9590de34236cb97871fe39aba575e521b59b9f`，沿用同一独立 worktree 与两个代理。上一批真实 alert 显示时单次 Escape 触发整窗退出是本批固定失败场景；必须保留设计§5.3“无更高层弹框时 Escape 返回应用”，不能删除网页 Escape 返回、禁用默认弹窗或提前推进 SB-02 代替修复。Compose preview 确有 Escape 返回处理，但其实际监听仅在 Compose content 的 KeyListener；没有证据证明上一批默认网页 alert 的 Escape 进入过该 preview，不凭 owner return 日志单独归因于 Compose。
- API 边界已核对：[WebView2 ScriptDialogOpening](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2?view=webview2-1.0.3537.50#add_scriptdialogopening) 仅在 AreDefaultScriptDialogsEnabled=false 时触发，故不以该事件伪称观察默认弹窗。当前最小方案保持默认弹窗，通过原生 [CDP Page.javascriptDialogOpening/Closed](https://chromedevtools.github.io/devtools-protocol/tot/Page/) 只读观察；两个 receiver 先订阅，异步 Page.enable 成功后才 ready。生产回调只保存 STA 内开闭状态，不读取消息、prompt、输入或 URL，不开放调试端口/任意协议接口，也不替代用户确认弹窗。同步 Accelerator 回调不等待 CDP 或执行脚本。
- 原始 SB-01 的 DPI/缩放条件保持：本机 DPI144/150% 下真实 AWT 三尺寸/像素、production Canvas client/bounds 及 Compose 接线已有证据；尚需实际网页 zoom 与窗口移动/弹窗定位。原始 SB-01 未指定100/150/200矩阵，进程 Java uiScale 也不等于显示器 DPI；不把聊天增补的“跨DPI”描述当成原文矩阵，不假称不同 DPI 显示器热迁移已经验证。是否冻结宿主仍取决于本批实际输入/焦点/缩放等结果，不在测试前勾选。

- 红测过程：`sb01-dialog-red-20261115` 首次停在测试固定脚本的 C++ raw-string 分隔符冲突，不计产品红；修正分隔符后 `sb01-dialog-red2-20261115` 真实触发四类默认 dialog（alert/confirm/prompt/beforeunload），defaultDialogs=true、hasBrowserHandler=true、真实 opening/type 均确认。随后把标准 COM Escape args 送入实际注册的 production accelerator，四类均 expected Handled=0 / actual=1。此红测基线已加入 CDP 观察/ready scaffold，但 Escape 仍是原无条件处理；不把 scaffold 前置失败当 Escape 红测。
- 仅增加 dialogActive gate 后，`sb01-dialog-repeat-red-20261115` 取得第二个独立有效红：四类弹窗关闭后的同一物理长按 repeat 均 expected Handled=0 / actual=1。最小修复只在弹窗层保留该物理按键序列，依据标准 WasKeyDown 判断重复，keyup 或新的物理 down 清理旧抑制；无弹窗的新 Escape 保留返回行为。首次红未独立触达的 repeat 断言不与第二次证据混淆。原始 XML/日志保留在忽略的协调器目录。
- 测试触发真实默认 UI、订阅真实 CDP，并由 test-only 固定命令关闭实际 dialog，确认 closed；前三种另有脚本继续的 HTTP 证据，beforeunload 验证真实离页提示及取消；其 opening→标准 COM args→closed 顺序由夹具调度，不冒称自然键源跨协议顺序已证明。生产 DLL 实际加载验证五个 dialog 测试导出均不存在，不开放任意脚本/CDP 输入。未实施 native 的代理独审 receiver/ready/pending、弱 owner、解绑、按键恢复、默认 UI 与秘密边界，通过；Compose 未无证据附加修复。
- `sb01-dialog-final-focused-20261115` 54 秒成功：Dialog1、Native7、Compose2、Initialization1、Module1、Resource1，共13项、0失败/错误/跳过；主代理已读六类原始 XML 核对。覆盖实际 HTTP/Cookie、初始化失败、取消/窗口生命周期、native 模块与十次资源收尾，相关格式检查通过；未运行完整模块/全量。未受影响的 HTTPS/Shape/Focus/Runtime 等沿用基线4b9590de34的指定类证据，不宣称其在本版重新执行。
- 本批 production DLL 250,880 bytes，SHA256 `a05fcb9395d0ab8ef08fcf4471eab97c1269063658b162e88cecbe99a89c5726`，ABI3/x64，固定 SDK/MSVC/Windows SDK 未变；主代理核对文件与来源清单。此为内部 DLL，不是预览包/正式包。最后测试断言/只读夹具观测补充及实际键盘结果另记；SB-01仍保持未勾选直到实际宿主条件满足。

- 最后补验 `sb01-dialog-recovery-focused-20261115` 14 秒成功：kind0在没有keyup的情况下直接发新物理down恢复返回，其余三类保留keyup后恢复；真实production handler断言通过。仅新增这条测试断言与可见夹具metadata里的phase/focusExitSerial/direction只读快照，production没有再改。只对这两个测试文件定向格式、JVM test classes及Dialog1补验；之前13项中其余12项结果仍适用，不重复无关测试。主代理已读最终XML（1项、0失败/错误/跳过）及确认production DLL摘要未变。日志有此前也出现过的Chrome_WidgetWin_0 unregister1411，保留为非致命观察，不推断原因。
- 最后补验命令：`python scripts/gradle-coordinator.py run --key sb01-dialog-recovery-focused-20261115 -- .\gradlew.bat :app-desktop:jvmTestClasses :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserDialogNativeTest -PincludeSourceBrowserNative=true --offline --no-parallel --max-workers=2 --console=plain`；本次另通过忽略目录init script运行本批定向ktlint。桌面接口变更后重新发现当前node_repl入口，未复用旧窗口句柄；真实可见验收结果另记。

- 本轮末尾真实可见验收：key `sb01-compose-visible-20261115-e`、fresh profile `sb01-compose-cua-20261115-e`，实际 JVM39264/Adoptium21、localhost54689，与 CUA 返回的唯一 Source webpage 窗口匹配；无窗口helper/CREATE_NO_WINDOW启动。真实默认alert显示后单次Escape只关闭alert；随后实际metadata仍phase=Ready、controllerVisible=1，popup-open/close各1，证明上一批整窗退出问题在此场景已修复。最后点击网页输入框确认DOM INPUT#words/hasFocus=true，再无弹窗Escape走owner return/Closed正常退出，原返回语义保留。四类默认dialog的分支/长按/缺keyup恢复由自动化证据覆盖，未伪称都做过实体键源测试。
- 实际网页缩放通过：Ctrl+plus后native ZoomFactor=1.1、DOM DPR约1.65/width860，截图字体/布局随之变化；Ctrl+0后native ZoomFactor=1.0、DPR1.5/width946。原parent/client/bounds在此过程中保持1419×930、DPI144/raster1.5、awareness2。标题栏拖动后网页仍在工具栏下方对齐；未据此声称不同DPI显示器热迁移已验证。
- **仍未完成的焦点验收**：点击网页首项input后Shift+Tab，DOM转BODY/hasFocus=false，真实session focusExitSerial=1/direction=2，确认反向边界事件已进入production接线；后续逐次Tab并刷新，第二次截图确认Return to app按钮获得焦点高亮，再Tab后网页仍BODY/hasFocus=false，实际事件计数未增长、serial仍1。未键入文字或用直接赋值掩盖失焦，也未把UIA仍报document当成网页真实焦点。已停止追加输入/深入分析；下一轮应为“Compose工具栏→Canvas→WebView真实前向焦点进入”建立回归并定位，不凭此次结果臆断AWT/guard/Compose哪层原因。正向网页出口及完整双向闭环仍未验收，故不冻结最终宿主、不勾选SB-01、不推进SB-02。
- 收尾：无弹窗Escape后日志明确SB01_COMPOSE_RETURN、terminal reason=compose-or-native-return、SB01_COMPOSE_VISIBLE_CLOSED，协调器exit0；JVM39264不存在，该fresh profile WebView2查询无返回。没有额外POST或强杀。JUnit PASS只证明本次正常生命周期，不能替代尚未通过的焦点验收。8个文件约400行围绕同一默认dialog原生边界、测试及维护说明，不扩大为通用调试服务；本批提交仍为局部修复，完整roadmap持续active。


### SB-01 — AWT 逻辑焦点与 Win32 准入的归因诊断

- 基线 `1407860b2c91f45155c070f11e95a8274a6538ea`。本批先定位上一轮工具栏Tab进入网页未成功的真实路径，不改production、native或ABI。最初hidden窗口的LayoutFocusTraversalPolicy返回null，不能拿来证明visible JPanel焦点停靠问题；探针的失败被既有故障注入清理遮盖，已停止追加负载并撤除该无效断言，未当产品红测/未据此修改JPanel。
- 同版JDK证据区分逻辑/OS焦点：[AwtComponent::SetNativeFocusOwner](https://github.com/openjdk/jdk21u/blob/jdk-21.0.11%2B10/src/java.desktop/windows/native/libawt/windows/awt_Component.cpp#L4911)保存AWT焦点HWND，而[AwtWindow](https://github.com/openjdk/jdk21u/blob/jdk-21.0.11%2B10/src/java.desktop/windows/native/libawt/windows/awt_Window.cpp#L1688)可把实际Win32焦点设在Frame代理；Canvas.focusGained/isFocusOwner不能单独证明Win32 hwndFocus就是Canvas。GetGUIThreadInfo跨线程读取本身合法，尚不能无运行证据取消native保护。
- 仅现有显式可见fixture的只读metadata追加公开AWT owner/Canvas焦点、窗口和Canvas HWND、实际focusTraversalPolicy首末目标、精确parentThread的GetGUIThreadInfo及foreground HWND。不反射、不写焦点、不新增控制接口；native等待发生在HTTP线程，AWT数据在EDT读取。三个读取阶段不是原子快照，必须在稳定态确认parent/Canvas HWND、root/foreground身份后解释，不把过渡帧当原因。
- `sb01-focus-diagnostics-focused-20261115` 21秒成功，现有真实Compose返回/关闭2项全部0失败/错误/跳过。根审后将GetGUIThreadInfo从thread0改为与guard相同的parentThread，并补foreground字段；纯观测增量通过`sb01-focus-diagnostics-compile-20261115`定向格式及jvmTestClasses（14秒），未重复不受影响的2项。主代理已读XML、终态与diff check；独立审查此单文件无阻塞。生产代码未改，未宣称焦点已修复。末尾实际观测另记，SB-01仍active。

- 本轮真实诊断：key `sb01-compose-visible-20261115-f`，fresh profile `sb01-compose-cua-20261115-f`，JVM35012/Adoptium21、localhost59789，与当前CUA唯一返回窗口匹配。点击网页input后DOM INPUT#words/hasFocus=true；其AWT owner仍为SkiaLayer，Win32焦点为WebView内部子窗6101256，说明网页输入状态与Java focusOwner不能直接等同。
- Shift+Tab退出后serial1/direction2，Win32焦点转root22287606；随后Tab1实际Webpage content高亮，Tab2实际Return to app高亮，Tab3高亮消失。两次无输入间隔的稳定metadata均确认：awtFocusOwnerClass=WindowsSourceBrowserSession$BrowserCanvasPeer、awtCanvasFocusOwner=true、awtCanvasHwnd=parent=38999780；awtWindowHwnd=osForegroundHwnd=osFocusHwnd=22287606；osGuiThreadId=parentThread=38712、GetGUIThreadInfo成功、awtWindowActive=true、phaseReady。DOM仍BODY/hasFocus=false，网页事件计数停在10。真实可见policy first/last均为BrowserCanvasPeer，排除本次JPanel空停靠点解释。
- **已确认的准入不匹配，尚未修复**：合法Tab已取得Java Canvas逻辑焦点，但OS焦点在同一前台AWT root代理，既不是Canvas HWND也不是其子窗；当前sb_focus最后一个Win32焦点谓词因此拒绝这条交接，与同版JDK代理机制一致。不应简单放开root前台就允许MoveFocus：下一轮须先为合法AWT交接及同根工具栏/已迟到请求不夺焦点的反例补回归，再设计保留可见、前台和逻辑peer身份的最小交接机制。当前仅诊断，不宣称焦点bug已修复，不勾选SB-01或推进SB-02。
- 按桌面归还规则未在前台阶段改代码/重编译；最后一次观察后只对本次close URL发一次POST返回200，日志SB01_COMPOSE_VISIBLE_CLOSED、phaseClosed，协调器exit0，精确JVM35012及本profile WebView2均已退出。Chrome_WidgetWin_0 unregister1411仍仅记录为非致命行。新增单fixture诊断与本节证据随同一提交保存，未新增产品入口、运行时服务或系统设置。


### SB-01 — 可撤销的 AWT 焦点交接

- 基线 `ba3b5356e83af0b087701b4d01d1aac5c4d742aa`，依据上一批真实Canvas逻辑焦点/Frame代理证据修复，不去掉前台保护、不修改SwingPanel的JPanel可聚焦性。保持原严格sb_focus，ABI4增加native-owned parent/generation意向；EDT真实peer、逻辑持焦、可见、active/Ready时短同步授票，失焦/失活/隐藏/卸载/返回同步撤票。捕获的异步请求不能重新授票；native实际parent变化及close入口清票。STA先验票，再保留原OS守卫，仅当前票额外接受root代理，紧贴COM再验票。最后准入检查之后已提交的交接不承诺可撤回，短锁不跨COM，没有虚构跨线程原子焦点事务。
- 有效原生红 `sb01-focus-intent-native-red-20261115`：真实hidden Canvas/production JNA/STA queue gate确认请求已排队后，EDT撤票；旧scaffold只委托strict，expected ExpiredIntent=2 / actual hidden拒绝=0。此红依赖新ABI/API已可用，不是缺导出或伪造activeWindow。实现票据检查后，`sb01-focus-intent-native-green-compose-red-20261115`的NativeIntent1绿；真实Compose Canvas已注册listener输入标准FocusEvent后，Session仍漏撤票，取得独立有效红expected2/actual0。随后只最小接入实际事件，受控listener交付不冒充OS键源。
- 最终 `sb01-focus-intent-final-focused-20261115` 43秒通过：NativeIntent1、ComposeIntent1、ComposeWindow2、Attachment1、Native7、Runtime1，共13项、0失败/错误/跳过，主代理已读六份原始XML。覆盖原ABI1/2/3和缺导出拒绝、兼容runtime-missing provider仍正确分流、实际Cookie/取消/生命周期、原strict/几何及新交接wiring；未运行完整模块/全量。未受影响的HTTPS/Shape/Module/Resource等复用此前有效证据，不宣称本版重跑。
- 独审原生数据短锁/绑定/close/两次验票/ABI与构建通过；未实施Kotlin者独审JNA/Session/实际listener接线通过。独审发现的唯一覆盖缺口已补：同一真实STA屏障内同时排队raw请求及持Host operation monitor的requestFocusIntent，pending>=2后EDT撤票须2秒内完成，释放后raw=2/Host=false/真实COM observer=0。`sb01-focus-intent-monitor-focused-20261115`仅该NativeIntent1和定向格式补验，12秒成功、全零；其余12项继续复用，production未再改变。原红/绿XML保留在忽略的协调器目录，主代理已核对。
- 实际production DLL 252,928 bytes、ABI4/x64，SHA256 `de97560fab9b9bac62e7c8ce8d8deaef3054cca4dc76f661d3c0519afc9e0926`，与来源清单一致，SDK/MSVC/Windows SDK未变。ABI升级涉及实际消费者/fixtures，增量围绕同一焦点交接边界，不新增全局服务、hook、JVM native回调或借用buffer；维护说明同步，状态集中引用本文。此DLL不是用户体验包，页面入口/通用Cookie reconcile仍属后续任务；末尾真实键盘结果决定本项是否可收口。

- 最后真实验收 key `sb01-compose-visible-20261115-g`，fresh profile `sb01-compose-cua-20261115-g`、JVM25096/Adoptium21、localhost63250，当前CUA唯一匹配窗口。网页首input经Shift+Tab退出后serial1/direction2，逐项Tab经过Webpage content、Return to app，再Tab确实进入INPUT#words/hasFocus=true；metadata中Canvas逻辑持焦、parent=15209714，前台root18549174，OS焦点已进入WebView子窗33883400，phaseReady。本次不是靠点击输入框恢复，而是完整键盘重新进入，确认此前代理准入问题已修复。
- 从该键盘入口工具键入“焦点验证”，截图与字段值一致、beforeinput/input各1；Tab到record、Enter后实际结果回显相同文字。继续Tab经过popup/close，最后Tab正向退出，serial2/direction1、Java owner回SkiaLayer、OS焦点回root；随后单次Shift+Tab再次进入网页末项BUTTON#close/hasFocus=true，OS焦点重回同一WebView子窗。真实前向/反向网页↔工具栏路径均通过；工具Unicode输入不冒充实体IME候选窗证据。
- 无弹窗Escape正常返回，日志owner return、terminal reason=compose-or-native-return、SB01_COMPOSE_VISIBLE_CLOSED，协调器exit0，精确JVM25096与本profile WebView2已退出。未额外POST/强杀；Chrome_WidgetWin_0 unregister1411保留为既有非致命观察。最后一次观察后仅收尾、登记证据及本批提交，没有继续编译或长期占用桌面。
- **SB-01 退出审计/形态冻结**：隔离profile与Runtime/ABI失败分流、原生STA创建关闭、HTTP/HTTPS真实表单302及HttpOnly/domain/path/expiry/Secure、native→生产jar使原受管Request401→200，分别已有本节指定类证据；primitive Frame/Canvas三尺寸及像素比较、production Compose生命周期/返回失败/cleanup、十次句柄/窗口/进程/锁收尾已有记录；本机DPI144/150%几何与真实zoom/默认弹窗Escape由前批实际验收，本批完成焦点与中文键盘闭环。对应红绿/独审/格式和本次提交满足本项范围，勾选SB-01，唯一active转SB-02。
- 采用**应用拥有的独立ComposeWindow+SwingPanel Canvas**，复用主题/i18n/Material工具栏，隐藏native HWND只承担STA/lifecycle；理由是保持应用管理profile、返回与关闭顺序，同时与主阅读/导航内容隔离，已有真实输入/几何证据，而不是复制Win32工具栏。该冻结只针对Windows平台宿主，不表示作品/图源入口、完整Cookie reconcile、代理/headers、Mac或跨端同步已完成，不改变用户capability manifest为已交付；后续SB-03/SB-05继续各自接线。完整资源指标、实体IME与不同DPI热迁移未据当前结果冒称已验收，遵循SB-16和平台边界。

### SB-02 — 共享合并、Desktop Jar 与受管 CookieManager 首批基础（整项未完成）

- 基线 `5cf0451c8b416cff43e1df64b1947c4f44b101b3`，同一独立 worktree；两个复用代理分别实现共享契约与 Jar，主代理实现真实 ABI/DI 接线并整合。低层契约因现有依赖方向放在 core/common，不等同完整 SourceSessionScope。此批超过 8 文件/400 行，内容围绕同一 Cookie 数据契约、生产 Jar、实际扩展 ABI 消费及双平台测试包装，不拆成无法独立验证的 DTO/接线提交。
- 有效红测：`sb02-shared-jar-red-20261115` 共享 full/partial、B/W/C、属性与拒绝断言及 HTTP stale CAS 失败；`sb02-cookie-abi-red-20261115` 三条真实 HTTP 期望 200 实得 401；`sb02-import-and-owner-red-20261115` UNKNOWN 新值导入与旧 owner 关闭失败；`sb02-psl-exact-domain-red-20261115` 公共后缀 exact-host 错误接受。后续独审红覆盖 v2 第二条 Cookie 损坏暴露部分组、同响应重复 key 未 last-wins、分号导入可拼出额外 Cookie 对、SameSite 已知值丢失、超范围 expiry 被钳制及 CAS 后旧/新父域 Cookie 无法从 child 清除。原始 XML 保留在同名忽略协调器目录；不把编译、未匹配测试或 Android 初始化失败计为产品红。
- 生产行为：完整/URL coverage 明确区分；同 key 冲突、UNKNOWN 导入拒绝、公开 PSL/IDNA 校验、预算及属性保真；Jar 短锁 CAS、revision/origin 与相关清除 epoch，兼容旧 JSON 的 v2 原子 envelope，CAS 写盘失败恢复旧内存/元数据/文件；旧 complete-session 完整替换语义保留。清除按实际父域属性匹配并推进共享域 epoch，计数仍为受影响桶数。真实 ExtensionClassLoader 载入自建 Jar，经 CookieManager ABI 与生产 HTTP 双向认证；profile 关闭后旧 owner 不能访问替换 profile。
- 独审：未实施 Jar 的主代理审查存储/回滚/CAS/清除路径；Jar 实施者独审共享算法及主代理 ABI/Helper/DI。PSL、UNKNOWN 校验、分号、expiry、损坏文件、重复 header、SameSite 与父域清理问题均先取得有效红后最小修复，必要修正复核已关闭。没有新增原生/网络 observer 或后台服务。
- 首次联合 key `sb02-final-focused-20261115`：core JVM 57、app ABI 4 与既有 CookieManager/OkHttp 兼容 2 共 63 项全绿；Android 17 中 16 项因 OkHttp Android applicationContext 未初始化而未到行为断言，格式亦有失败，整体 exit 1，未冒称全绿。`sb02-shared-platform-format-focused-20261115` 将共享 17 条场景保持单实现，以 JVM/Jupiter 与 Android/Robolectric 薄包装执行；开启 test-only Android resources，初始化真实 Application，并从 AGP 合并的依赖 AAR assets 读 PSL，本机离线复用 SDK35 缓存，没有伪造 PSL。两端各 17 全绿，零失败/错误/跳过；该命令 exit 1 仅余测试夹具长行，机械换行后 `sb02-final-format-check-20261115` 4 秒成功，11 个限定文件格式通过。未再改行为或重跑无关测试。两旧大文件 DI/Helper 的无关既有 lint 错误未扩修，新增行与 diff check 通过。
- 可复核命令：各 key 的 `.gradle-coordinator/<key>.json` 固定原命令。行为范围是 `:core:common:jvmTest --tests eu.kanade.tachiyomi.network.SourceSessionMergeTest --tests eu.kanade.tachiyomi.network.DesktopCookieJarSessionTest --tests eu.kanade.tachiyomi.network.DesktopCookieJarTest --tests eu.kanade.tachiyomi.network.DesktopCookieJarPersistenceTest`、`:core:common:testDebugUnitTest --tests eu.kanade.tachiyomi.network.AndroidSourceSessionMergeTest`、`:app-desktop:jvmTest --tests mihon.desktop.network.DesktopCookieManagerSessionBridgeTest` 及兼容类内 CookieManager/OkHttp 两项；均经唯一 Gradle 协调器、offline/no-parallel/max-workers=2。原 40 项 Jar + 6 项应用与包装后 34 项共享证据组合为 80 项、7 个 suite，均零失败/错误/跳过；主代理已读 XML。没有完整模块/全量、GUI、打包或推送。
- **SB-02 保持未完成**：journal、NativeApplyPending/RepairRequired、原生投影失败、取消与重启恢复、请求/导出屏障、清除代际长期有界策略仍待实现。标准 Cookie 对象不携带 Partitioned 知识，已知 SameSite 不等于属性完整；raw ABI 明确拒 Partitioned，但尚不能宣称任意 HTTP 会话可完整播种/导出。当前 envelope 不是 journal；旧普通写入的尽力持久化与现有 JSON 明文边界保留。没有页面浏览器入口或跨端同步交付声明。本批随代码提交，commit 可由本节 Git blame 定位。

### SB-02 — Desktop 本地 journal、投影恢复与请求屏障基础（整项未完成）

- 基线 `c74bcc97bfc2e99d410936df0c56cdc18124b1bd`，沿用独立 worktree 与两个代理；共享协调、JVM store/journal、app/native 各有唯一实施者，三方交叉独审。此批跨越共享契约、同一 Jar 的所有生产写入口、实际 HTTP 与原生 consumer，超过 8 文件/400 行属同一恢复协议的必要集成，不拆出未消费服务。没有跨端传输、页面入口、默认打包或公共 capability 完成声明。
- 生产协议：独立有界 Prepared marker 不含 Cookie 值；现有主 Jar v2 envelope 同次原子写 operation receipt/pending。严格读取唯一主存，missing/corrupt/补偿不明时 RepairRequired，不按空组成功；session-only 材料只驻 RAM。旧 complete-session 仍完整替换、成功只替换一次主文件，master-only receipt 不伪装 native 成功。真实 Jar 的 HTTP 准入消费门禁，父域扩展即时覆盖 sibling；已在途响应可更新，但 Pending 写盘失败必须完整回滚。无关域跨实例刷新在短文件锁中重读 authority 并保留 receipt，不能覆盖别组。
- 有效红链：`sb02-native-projection-red-20261115` 精确替换仍残留旧 sid/path；`sb02-journal-red-native-green-20261115` marker reopen 得 null；`sb02-apply-store-lifecycle-red-20261115` 真实 HTTP 越过 pending 与 common 编排缺失；`sb02-session-commit-wiring-red-20261115` 同一受管 Request 期望 200 实得 401。后续 `sb02-owner-retirement-red-20261115`、`sb02-queued-lease-and-authority-red-20261115`、`sb02-io-admission-and-isolation-red-20261115` 取得排队 owner/取消仍 claim、迟到 native lease 仍写入、RAM/disk 漂移复活原 proposal session、无关域回写被拒的行为红。纯参数错误误升全局 Repair、在途新父域遗漏 sibling gate 也有真实 Store 红；未把编译、未匹配用例或等待超时算产品红。
- 最小修复与独审：实际 IO 准入前检查原 caller/owner，开始有限 prepare 后不可取消等待真实结果；每 profile 唯一工作流，不持 Jar/文件锁等 native。实际 Host monitor 准入后再检查可撤销 lease，已准入批次有限完成，旧结果不能 finish 新 owner。Store 保持当前完整 RAM/session 事实，只在 receipt 与确切初次 committedRevision 都证明时恢复原 proposal；普通全局 revision 变化不证明该 scope 已变化。设施异常与业务拒绝分离。主代理独审 Jar/journal，Jar 实施者独审 common，common 实施者独审 app/native；已确定问题和必要修正均关闭。
- 最终行为证据合计 **94 个不同平台/用例组合，零失败/错误/跳过**：`sb02-apply-final-core-20261115-xml` 中共享 JVM/Android 各 15、Journal 3、既有 Jar 21/Persistence 8/Session 11；Store 9 以 `sb02-apply-store-format-final-20261115-xml` 的最终绿为准。首次 core 的损坏 JSON literal 抛 IAE 而非固定 IOException（仍零网络）已最小归一化后仅补 Store 9，不抹去原失败。`sb02-apply-final-app-20261115-xml` 中 app Wiring 2/ABI 4、native scope+lease 2/ABI 版本 1/真实提交与重启 2 全绿。最后 `sb02-scope-rejection-regression-final-20261115-xml` 单条含两个分支，验证 A 的正常拒绝后 B 仍可 HTTP 刷新，直接绿且未改 production；旧大 catch 的早期审查疑虑经读取当前已分离的实现关闭，不回退造红。未受影响的旧 native 6/Runtime 1 保护复用本批先前绿，未重复运行。
- 原命令保留各 `.gradle-coordinator/<key>.json`。范围严格限定 `CookieApplyTransactionTest` 双目标、`DesktopCookieApplyJournalTest`/`DesktopCookieApplyStoreTest`、既有三类 Jar、`DesktopSourceSessionApplierWiringTest`/`DesktopCookieManagerSessionBridgeTest` 和 native 指定类/方法；唯一协调器 offline/no-parallel/max-workers=2。`sb02-scope-final-check-20261115` 4 秒成功，14 个限定 Kotlin 文件格式通过，diff check 通过；DI/Helper 无关旧 lint 基线未扩修。格式后仅补必要 Check，无行为变化，不重复完整测试。没有完整模块/全量、GUI 输入、体验/正式打包或推送。
- 真实链路：DI 返回 Helper 的同一 applier → native 浏览器 Cookie 与并发 HTTP C 合并 → 主 Jar 与 native 均保留最新值，原 Request 401→200。关闭真实 native host 强制投影失败 → HTTP 零请求 → 关闭并重建同 profile DI → 新 native port 从 durable 完整组恢复 → HTTP 200；session canary 不落主文件、不在重启后复活。另实际 Host monitor 排队后撤销 lease，旧批次零写入，当前 owner 仍可投影；本批均隐藏窗口，不冒充键盘/页面体验验收。
- native ABI 升至 5/x64（50064），operation 4 仅有界精确 Cookie identity 删除；ABI4 fixture 具有完整导出但旧版本，真实触达版本谓词，ABI5 缺导出仍拒绝。实际 DLL 265,728 bytes，SHA256 `a744c8b8b744a1f5760323a242880238d5e896d274c768617d4a8d1068878bda`，SDK/MSVC/Windows SDK 未变；来源清单与代码/构建摘要保持同目录可复核。DLL 是忽略目录内测试产物，不是用户体验包。
- **SB-02 继续未完成**：普通 native 枚举的完整分区知识、UNKNOWN/UNSPECIFIED 的无损采集/投影以及清除代际元数据长期有界策略尚待收口；当前 port 对不能表示的属性明确 Unrepresentable 并保门禁。纯内存 Jar 不承诺耐久 native apply。Android 实际系统 authority/屏障由依赖本基础的 SB-04 对接，不能建立第二套普通 Cookie Jar；浏览器入口/原请求 UI 恢复仍属 SB-03，跨端仍属 SB-08 以后。本批代码和证据同提交，hash 可由本节 Git blame 定位。


### SB-02 — 完整属性知识、真实采集与有界清除收口

- 基线 `0a044419bb3abcabb04293cde20f632dfb095eb5`，沿用同一隔离 worktree/分支、两个既有代理。本批围绕同一 Cookie 完整性边界覆盖共享 DTO、Jar 持久化/回滚、HTTP/ABI 消费及 Windows 原生 port，超过 8 文件/400 行但不引入未接线服务。主代理实施 HTTP 接线并独审 Jar；未实施者独审原生属性、共享规则与最终 HTTP/ABI 接线，已关闭 Max-Age 重解析漂移、拒绝响应关闭和溢出后分区禁入分支问题。
- 新增独立 `partitionKnowledge`，不把空 partitionKey 猜成未分区。旧存储默认 UNKNOWN；裸 Cookie 回调保留可证明的 SameSite，分区仍未知。浏览器新增/改变的未知材料拒绝导入，保留旧未知项不代表可以无损投影。JVM/Android 共享知识 3 项先真实红后绿，既有合并 17 项分别保护两个目标。
- Windows ABI 6 仅开放固定 Cookie CDP 操作。随机保留域 nonce 探测省略 SameSite、Strict、分区 schema 与精确清理；成功才声明完整知识，不钉死 Evergreen 版本。完整 `captureCookies(base)` 保留基线身份与明确全域/全 path coverage；遇到分区/opaque/未知 schema 整组 NeedsAdapter。UNSPECIFIED 无损往返，UNKNOWN 不猜测；native replace 在探测/枚举后、首次用户写入前再次复核 lease。实际测试 Runtime 仍为 `157.0.4341.46`，不声称所有 Runtime 均支持。
- 真实 Desktop HTTP 保持 Bridge 一次值写，首位 network observer/缓存回调只提供有界原始头证据。最终应用响应按对应 exchange 回核后，opaque mutation token 仅 CAS 升级元数据；后来的同值写入、跨实例 authority 重载与不确定回滚都使旧确认失效。未变的同进程 B/W/C 项保留凭据；确认写盘失败恢复属性及 token，不重写旧值。原始 Partitioned 响应整批拒绝且关闭响应；缺链、非受管 Jar、跨线程、尾部或预算不足保持未知。兼容 ABI 在 HTTP 内不能把 Cookie.toString 当完整原头，实际扩展自建 Jar 的认证仍可经相同主 Jar 生效。
- OkHttp 5.3.2 缺公开 Call.client，窄适配只对精确 RealCall 调用其公开 getClient 核验实际客户端布局；没有私有字段/setAccessible。失败或升级不匹配只降知识，维护边界见设计 §5。真实缓存夹具分别证明：304 合并时消费 fresh/Strict；随后强制缓存实际返回旧缓存头时消费 old/UNSPECIFIED，知识不能借用上一网络响应。每阶段 revision 恰为一次值写和一次属性确认，不额外写值；不将观察到的旧缓存头归因为本次实现，也不修改缓存策略。
- 域清除代际上限 4096；超限提升全局单调屏障并清空域表，允许保守失效无关旧快照，但不删除无关 Cookie，也不淘汰后复活旧代际。旧超限/非规范键读取时提升至已知最大屏障；序号耗尽在任何删除前失败。清除 3 项验证大批输入、长期边界、重启及旧 epoch 拒绝。
- 有效红证据：`sb02-http-cookie-knowledge-red-20261115-xml` 的 redirect 知识断言；`sb02-cookie-observation-http-red-20261115-xml` 的 Jar 4 项及真实 304/缓存前置；`sb02-observation-external-red-http-green-20261115-xml` 的跨实例同值重载旧票误确认（expected 0 / actual 1）。最初分区响应测试因缓存临时文件未关闭而清理失败，未冒充属性红，已修关闭后实测绿。最初 cache-only fresh 期望与实际缓存头不符，保留原 XML，按真实逐阶段响应修正夹具断言。
- 最终组合证据共 **143 个不同平台/用例组合，零失败/错误/跳过**：共享 JVM 20（`sb02-native-attributes-knowledge-green-seed-red-20261115-xml` 中仅共享类）/Android 20（`sb02-cookie-knowledge-android-final-20261115-xml`）；native 属性5+投影2+既有native7+Runtime1（`sb02-native-attributes-final-20261115-xml`，15）；`sb02-http-jar-final-20261115-xml` 中 Jar21/Persistence8/Observation6/Clear3 和 app HTTP4/ABI4/Helper17/Wiring2 全绿；Store10/Session11 的旧作者控制快照缺新增知识，已仅明确其未分区声明，真实 HTTP SameSite 用例改消费 production observation，不给裸回调伪造知识，最终与实际原生提交/重启2项一起在 `sb02-session-capture-final-20261115-xml` 补验全绿。未受修改影响的已通过范围复用，未执行完整模块或仓库全量。
- 格式证据：`sb02-batch3-changed-check-final-20261115` 的 21 个 Kotlin 文件检查成功；22 文件总检查 `sb02-batch3-format-check-20261115` 仅剩 Helper 在 HEAD 已存在的 10 项基线（import 排序、旧声明间距/长条件/空行及 3 个 const 命名），新增接线无新违规，不为此重排旧实现。`git diff --check` 通过。末轮只做排版，复用上述行为绿，不重复扩大验证；未打包、推送、分配版本或更新公共功能承诺。
- **SB-02 退出审计**：共享 delta/CAS、真实 B/W/C 并发 HTTP、扩展 ABI 同主存、Prepared/receipt/native pending/修复门禁、取消与重启恢复、完整未分区属性及未知/分区失败边界、有界清除和风险独审均有上述及前两批证据。实际提交集成改为 production `captureCookies(base)`，移除受控手工映射和强制 Lax。Android 的实际 WebView authority/异步应用及 Mac port 仍分别属 SB-04/05；本项没有新页面入口、用户验收、跨端同步或发布声明。格式与提交结果随本条同批保存，hash 可用 Git blame 定位；唯一 active 转 SB-03。


### SB-03 — 页面入口、Prepared 提交与 Windows 请求身份首批（整项未完成）

- 基线 `0756dcff3a541560645bd4c2d1e6c3c7c961a613`，沿用隔离 worktree/分支与两个代理；页面/恢复/UI、原生/协议分别由复用代理主要实施，主代理实现请求上下文、实例 controller、Session 生命周期、全局窗口与 DI，并独审原生/协议。UI 固定契约先记入 `docs/design/mihon-desktop-ui/page-contracts.md` 的 SB-UI-01–05；无额外 HTML 原型或状态服务。 本批跨越共享 claim 协议、Windows 请求策略、同一实例 owner、DI 和实际页面反馈，超过8文件/400行属于该返回链的必要生产接线；风险集中在取消/持久化归属及凭据请求边界，已分别覆盖真实事务、HTTP、窗口集成及独立审查。
- 普通入口使用稳定登记 ID、原 Source 引用和准确 URL，保留详情原外部/Tracking。图源页普通 Browse 不持查询 ticket；全局搜索只透传既有逐源 LoginRecovery。两个页面执行真实 pointer/Screen 接线，回到应用不自动刷新普通 Browse。恢复仍复用原 SourceLoginSession、attempt/ticket 与 coordinator.request/action；换查询、同 ID 替换 Source、离页取消均不重放旧请求。
- 原生返回不能再调用旧 `complete(AuthSession)`，否则已合并组会被第二次完整替换。新增可信 PreparedCommit，默认 consumer 必须显式 opt-in，Cloudflare 等原 guardedCommitter 路径不因新结果绕过原 claim。Desktop capability 仅在共享 transaction 真正 IO 准入处 Pending→Claimed；交付 Prepared 不等于 claim。未 claim 的 timeout/cancel 撤销，已 claim 等真实结果，cancel(false) 不伪报退出；旧完整会话提交及显式 legacy opener 保持原义。
- 同一 profile 一个 controller，真实 Host Ready 才返回打开成功。WindowsSession 在首航前 recover、捕获 B、精确播种；返回读取真实 W，复用 B/W/C/apply。全局 owner 保留 composition 到 native close；取消按当前 C 清理，不回放 B；未知主存属性不猜测，必要时仅丢弃本次 native scope，未来任何首航仍须从主存播种。已有 durable Pending 的 retry 不构成新导入；终态 Recovery ticket 不得回落普通 Browse 再导入。
- ABI7 固定 open_context 复制有界 UA、origin、headers 与 Direct/System/HTTP proxy token，不接受任意 Chromium flags。Settings2 在 Ready 前设置 UA，源头只给声明的 base origin；前端 URL 不自动获得 API Authorization，跨 origin 重定向不继承源配置值。HTTP proxy 显式关闭 Chromium 的隐式 loopback bypass，真实 document/asset/XHR 与脚本 UA 均有证据。未知源客户端链、SOCKS、DoH 与不匹配系统 selector 失败，不静默直连。此处证明的是声明 headers 的 UA；已有 FlareSolverr credential 绑定的请求期 UA 覆写仍需补齐，不能宣称所有请求链已无损一致。
- 新窗口复用主题、已有 session/Canvas。主窗与网页各持独立截图保护 controller，首次可见等待实际绑定与保护结果；锁定时不可见。同 app-lock owner 的窗口交接不当离开应用，关闭仅保有限弱的一次精确 handoff，外部/null/不同 owner 不能借此免锁。隐藏真实 HWND 验证保护偏好同时变化，不把它当可见 OS 输入验收。
- 有效红集中在 `sb03-prepared-network-entry-red-20261115-xml`、`sb03-controller-privacy-focus-red-20261115-xml`、`sb03-terminal-navigation-actions-red-20261115-xml`。详情最初未到新入口断言：fixture headers 依赖未安装 NetworkHelper，已先校准旧 URL/外部入口再取真实缺按钮红。一次新增 claimed 测试无界等 admission，但 factory 当时仍为故意 unavailable，导致挂起；只停止本协调器树并保线程/日志，修为有界 select 前置后才取得真实 cancel 断言红，不把挂起或编译缺分支冒充产品红。新 sealed 结果两次触发穷尽分支编译缺漏，已只补传播点后执行未跑范围。
- 独审发现并实测修复两处时序：准备期间策略失效仍首航；失败 Recovery 已终态后把 C 恢复 B，再次返回竟绕过 ticket 普通导入 W。两项均为真实原生红，修后在 Session prepare 后及 Host 实际 IO 准入复核，Recovery 不再落 Browse 分支。coroutine/真实 HTTP 的 claimed-cancel、caller 取消后只保存而不推进旧查询 Loading，也均有原失败和最终绿。
- 当前已独立核对 **84 个平台/用例组合，零失败/错误/跳过**：Core JVM17（`sb03-prepared-green-factory-runtime-red-20261115-xml` 仅 core 类）；Domain JVM5/DesktopTicket7（`sb03-terminal-navigation-actions-red-20261115-xml` 仅这两已绿类）；Android Core17/DomainPrepared5（`sb03-focused-green-format-check-20261115-xml` 顶层两个 XML，排除明确标记未执行的旧 app 子目录）；最终 App14/Native19（`sb03-app-native-green-format-20261115-xml`，本轮时间戳已核）。早期未受后续分支修改影响的旧 SourceLoginSession27/Adapter6 保护另可复用，不把混合证据称最终全量。未执行完整模块/仓库全量、体验打包或发布。
- 原范围格式：37 个受改 Kotlin 文件检查通过；Main11、DI Module7、Helper10、MangaDetailComponents17 合计45条旧 HEAD baseline 以规则/消息/对应行文本逐项比对，新增0，不为此整文件重排。后续故障补充的4个 Kotlin 文件在 `sb03-network-failure-commit-before-close-green-20261115` 限定检查通过；`git diff --check` 通过。
- **新增安全收口已通过**：用户批准额外15–25分钟后，真实 COM 薄代理注入 SetHeader 与拒绝响应创建/安装失败，初次 `sb03-network-failclosed-red-20261115-xml` 两支各发出2个 HTTP 请求且 Host/Session 仍 Ready。首版 deferral→Close→Complete 仍各1请求；路径诊断确认 `/policy-1`、`/policy-2` 是原请求。仅 Close 后释放和 URI 读回后先 Close 再 Complete 也分别未满足零 HTTP，全部失败证据保留，不把读回或关闭成功当取消证明。最终只在固定 `about:blank` 修改并读回成功后，于仍有效的 request/controller 上完成 deferral，再排队受控 Close；未中和条目永不 Complete/释放，保 CleanupPending/STA/profile，不保证任意 COM 整体失联可恢复。`sb03-network-failure-commit-before-close-green-20261115` 的新故障类1项含两支，**两支真实 HTTP 均0、实际 GetDeferral/put_Uri 调用、Host 终态、真实 Window/Session 反馈、同 profile 重开全部通过**，0失败/错误/跳过。原有8项相关原生回归在 `sb03-network-failclosed-green-20261115-xml` 已通过，后续只改失败分支，复用其证据；与前述84项合计85个唯一平台/用例组合。GetDeferral 本身失败不属于此次两支实证。未实施目标部分者复核最终次序、owner/claim及主 Jar 门禁，必要修正轮已关闭；没有增加全量测试或体验验收。
- **SB-03 保持未完成**：清除此站的确认/原子 epoch 与 native 清理、网页历史/无历史返回、完整请求期 UA 绑定、HTTPS/系统路由对照及可见作品→登录→返回闭环仍需逐项实施/验证。当前没有清站或历史空按钮，不能借暂不暴露而移除这些必做项。Mac/跨端仍属后续任务；本节不更新公共能力承诺，不等同用户验收。


### SB-03 — 网页历史与本机 Cookie 清除（第二批，整项未完成）

- 基线 `2abf7abbb59a222d58bcff458a2f0e22124672e5`，沿用同一隔离 worktree 与两个代理。历史/native、清除/Jar 分别由既有代理实施；主代理负责确认 UI、受管 HTTP 接线和高风险独审，历史实施者独审 UI/HTTP。本批跨 shared workflow、唯一 Jar、native owner、DI 和实际页面，超过8文件/400行属于同一清除生命周期的必要接线，不创建另一套会话权威。UI 固定验收先补 page-contracts 第二批，预算45–70分钟，无外部桌面输入。
- 首红 `sb03-history-controls-red-20261115-xml` 真实 Window 缺 Back/清除入口，实际引擎 first/second 前置后 goBack=false、已注册 Alt-Left 未消费。后续 scene 的 IllegalStateException 是实际缺生产控件/绑定，不是编译或环境红；确认/取消/重复确认、工具栏纯 Alt-Left 与忙碌禁用均执行共用 production Body，独立 Canvas 留在真实 Window/native 测试。根与内容绑定同一 shortcut/latch，避免未聚焦工具栏时丢失 Escape 或双推进。
- 历史最初自动 JS 跳页/无激活 pushState 的夹具没有取得 Session 回访/popstate，超时不当作完成事件缺失。改为实际 Host.navigate 和测试专用固定 userGesture=true 后，`sb03-clear-observation-history-focused2-20261115-xml` 确认真实 popstate 已到、navCount未增且后退仍占用；最小增加 HistoryChanged，以及同STA动作前基线。`sb03-clear-final-red-history-green-20261115-xml` 的 History3 已绿；后续只修独立 focus 更新与 busy 的CAS竞争、严格组合键边界。ABI8 固定 operation8，无任意协议/URL入口；原 Escape/默认网页弹窗保留。
- 明确清 Cookie、不宣称整个站点登录态已撤销。确认固定原实例/Session/Source/action代次与 revision/epoch；取消无删除。先实际关闭旧 browser/process/profile，再开同 profile 隐藏无导航 Host；显式 clear 分支与 epoch/receipt同次耐久提交，复用原 journal/projection/finish，禁止空导入代替。父域/子域范围不扩大为删除 sibling hostOnly；相关源按真实登记提供有界标签。仅 Applied(committed=true) 和 native 收尾完成算成功；原 pending 按 operationId重试，已补偿且未提交的失败提供安全关闭，不清后来新登录，不执行旧请求恢复。
- `sb03-clear-red-history-green-20261115-xml` 的 Clear3 取得真实 prepare/commit/native pending/写盘失败补偿缺失红；新 PreparedApply 构造传播曾在 `sb03-clear-observation-history-focused-20261115` 编译失败，所有测试未执行，不计行为证据。随后 Core 只剩无效公共后缀元数据未拒绝，以及新用例选择了CAS的Stale契约而非reconcile的EpochMismatch；前者最小修合法性，后者改调用真实reconcile验证旧快照拒收，不改旧CAS。
- 真实受管 HTTP 暂停响应跨清除后恢复 Cookie 的红位于 `sb03-clear-red-history-green-20261115-xml`。复用 Call首票据和既有域清除代际；独审进一步要求无关站在途响应仍可保存，`sb03-clear-final-red-history-green-20261115-xml` 的新Core第6项明确取得全profile失效过宽红后才收窄。纯缓存重放在 `sb03-clear-observation-history-focused2-20261115-xml` 另取得真实旧 Set-Cookie复活红；新cacheReplay只拒相关旧缓存凭据，保响应体、无关站及真实网络304新头，不清全局缓存。
- receipt仅新增可选非秘密clearHosts/clearedSequence。跨实例只在明确相邻一次清除证据下失效相关RAM session；不明多代/旧格式与仍存RAM进入Repair，保无关数据而不猜另一进程的session。每次受保护Cookie准入核对durable fence，不能只信进程内序列。Helper新增末尾默认null的真实Jar注入，仅用于有限写盘故障测试，默认DI仍同一生产Jar，不使用fake service结果代替补偿。
- 最终独立按实际分组XML聚合 **106个不同用例，0失败/错误/跳过**：`sb03-history-clear-final-focused-20261115-xml` 的Core79（Clear6/Observation6/旧Jar四组件50/CommonTransaction17）、App11、Native16；其中History3/PolicyFailure1/UI4以 `sb03-modifiers-green-cache-observer-red-20261115-xml` 最终绿替换同类早期记录，HTTP3/Knowledge4以 `sb03-cookie-observer-final-green-20261116-xml` 最终7绿替换。不是106项在最后代码重新整批执行；未受后续局部分支修改影响的绿按规则复用。新CtrlAlt负例先取得实际Handled1红再最小排除；缺cacheHit监听器的真实cache-only分支另取得旧凭据复活红后，fallback无可信Frame按unproven来源处理，最终同HTTP3/Knowledge4通过。
- 本轮19个受改Kotlin文件格式检查通过；另外DI7/Helper10合计17条旧HEAD基线，以rule/message/对应源行Counter核对新增0/消失0，不为此重排旧代码。首次Format不可自动修长行，原日志保留；只做机械排版后重复限定Check及受影响小范围，不重复106。末次纯文案将失败关闭标示改为“未完成”，避免在整体结果无法证明时声称从未改过Cookie；XML已只读解析核验，不改变资源ID/动作。`git diff --check`通过。架构/UI/HTTP/native由未实施目标部分者独审，必要修正已关闭；无额外审查代理。
- 原命令保留各 `.gradle-coordinator/<key>.json`，唯一协调器offline/no-parallel/max-workers=2，所有本批应退出worker/launcher已按确切PID核销。未执行完整模块/仓库全量、Android新clear consumer、体验包或可见OS输入；Cookie清除的部分能力不作为SB-03退出或用户验收。
- **SB-03 仍有必做项**：站点本地存储/IndexedDB/service worker及插件令牌的完整清站边界、完整请求期UA绑定、HTTPS/系统出口对照、可见作品→网页登录→返回闭环。Cookie清除或隐藏测试不替代这些要求；Mac/双端同步继续按后续任务执行，不更新公共能力承诺。

### SB-03 — 初始目标 UA 身份与 System/HTTPS 对照（第三批，整项未完成）

- 基线 `5830f590127c01ead9afd98351ef8d4025c93d7c`，沿用隔离 worktree 与两个实施代理，主代理整合及独审；系统快照/真实 CONNECT 与 credential 身份分别独立实施。超过8文件/400行的增量围绕同一浏览器网络上下文和返回门禁，未新增第二套 UA 表、会话主存、导航或控制服务。无新增 UI、公开功能承诺、体验包或推送。
- 初始目标 UA 复用原 HTTP outbound matcher、调用方显式 Cookie 来源及唯一 solver 绑定表。只读 Jar port 与实际请求共用 Cookie 匹配/排序，不通过 HTTP 门禁或每50ms读取 JSON；上下文冻结 epoch 与 opaque binding 身份，失效后不可复活。相同 UA 的新绑定、到期、外部替换及清除均撤销旧上下文；未绑定的普通 Cookie 更新保留常规 SSO。非法 UA 返回不含原始值的 typed failure，源自定义 TLS/pinning 等不能假称原生等价。
- 浏览器返回只对 W 相对 B 新增/改值且仍与当前 target 完全相等的非空 clearance 登记浏览器 UA；在 native 投影成功、原 HTTP gate 仍关闭时执行，复核 lease/revision/epoch 并使用既有 host 提交锁，再由原 transaction.finish 准入。opening recover/seed 缺 W 证据不重标旧材料；其它存活 credential 要求不同 UA 时保留 Pending。旧 outbound Cookie 不再能误删后来有效绑定，同 UA/材料的幂等重试保持绑定身份。
- System 只接收 HKCU 手动与当前连接 IE 配置一致的静态显式 HTTP，或标准 JDK fallback 下可证明的 Direct；捕获 JVM 代理属性和系统变化，浏览器消费冻结 Direct/HttpProxy。禁用手动配置的残留值不阻止直连。PAC/自动检测/活动 bypass/分协议列表/SOCKS/IPv6及歧义形状仍明确拒绝；不更改系统配置。当前机器的歧义 loopback/bypass 不作为支持样本，实际 OS 等价保持 NOT_RUN。两项真实 HTTPS CONNECT 对照覆盖 Manual 和注入受支持 System 形状的 production selector/context/native/受管 HTTP，以及 document/asset/XHR/脚本 UA；信任只限固定本地证书的测试适配器，不改变生产 TLS 或系统信任。
- 有效红：`sb03-user-agent-binding-red2-20261116-xml` 初始4项中2项失败，实际 outbound solver UA 与 context source UA 不同，绑定生命周期变化未撤销；`sb03-system-connect-red-20261116-xml` System仍给低层System而非固定HTTP。最终边界红 `sb03-identity-system-boundaries-red-20261116-xml` 精确17项、9失败、0错误/跳过，覆盖只读Pending被HTTP gate拒绝、非法UA/custom pinning、旧请求删除新绑定、装饰器丢失回调、浏览器返回后首个真实HTTP仍401，以及System配置身份/无效形状/禁用残留。最初 timeoutMillis 缺参的编译失败未执行测试，不作行为红。
- 最终 `sb03-identity-system-final-green-20261116` 61秒 PASS，独立解析XML共43项、0失败/错误/跳过：Core2、UA7、Context5、CF精确10、Snapshot4、旧Selector10、NativeUA1、CONNECT2、原生提交2。NativeUA在实际引擎中确认文档/XHR/脚本UA、真实新Cookie回主存及返回后首个受管HTTP200。Gate测试新增assertThrows后尾表达式误推断非void，Jupiter未发现，未冒计通过；只修测试返回类型后单独补验，结果随下条记录。不将组合证据描述为最终全模块/全量重跑。
- `sb03-identity-gate-and-format-20261116-xml` 已独立核对真实发现并执行 Gate1、0失败/错误/跳过；成功回调在 native 投影之后且真实 Store仍Blocked，拒绝回调返回Pending且HTTP读取仍拒绝。本批合计 **44个不同用例，零失败/错误/跳过**；原43项production代码未变，复用其结果，不为格式排版重复运行。两名实施者与主代理分工独审系统/JNA/Helper、返回装饰/credential锁和Jar只读证据，必要修正已关闭；格式结果另记下条。
- 最终定向格式 key `sb03-identity-final-format-check-20261116`：11个无旧基线的受改Kotlin文件 ChangedCheck通过；13文件总Check仅剩Helper10/Selector9共19条旧HEAD基线，所以该组合命令exit1，不宣称总Check全绿。主代理从两份原始JSON独立按文件名/rule/message/对应源行Counter复算 actual19/head19/new0/removed0。CFManager原HEAD为零基线；机械格式只落本批新增段，两个fixture JSON仅做等字节字符串拼接。`git diff --check`通过。没有重复完整模块/全量、打包、系统配置修改或外部桌面操作。
- 首批提交 `6bfb48055806dc84192ce4ee0caa31288ac5d374` 后的同轮收尾审查发现：本地只读身份不会刷新另一实例的已完成清除，而 `inspect()` 无活动 marker 时返回Empty不发布刚读authority，Controller随即从RAM取B。新增真实peer Jar clear→native投影→finish→释放profile的用例，故意不以get/load提前刷新旧实例；`sb03-foreign-clear-native-red-20261116-xml` 新项实测open成功、HTTP2、旧Cookie2，旧UA返回正控制仍绿，证实可重播已清Cookie。最小修正只在prepare recover后调用一次原Jar.get刷新，立即复核context，再取B/seed，不改变轮询、Jar规则或共享事务。
- `sb03-foreign-clear-native-green-20261116` 21秒 PASS，主代理独立核对NativeUA2（新跨实例项及原返回项）零失败/错误/跳过；新项open失败、真实HTTP0/旧Cookie0。Controller/Test两文件Format/ChangedCheck和diff检查通过，其他43个未受改路径复用，第三批累计 **45个不同用例全绿**。该一审必要修正独审通过并同批补架构说明；本批owned worker/launcher全部退出、无活动协调器。完整清站及跨进程实时撤回已发请求不因这一打开检查成为已实现。
- **SB-03 继续未完成**：原生全局 UA 与受管 HTTP 按 host/path/Secure 选择的全 URL 等价、跨重启/跨域 credential 身份、站点本地存储/IndexedDB/service worker/插件令牌清除、可见作品→网页登录→返回闭环仍须完成。当前目标身份和注入路由对照不是整项退出或用户验收；SB-04–16保持原依赖和未勾选状态。


### SB-03 清站能力核验与 SB-06 原插件偏好回调

- 基线 `56b062848f6106e6ce3ffaae56688fa063c6b174`，沿用隔离 worktree 与两名实施代理。固定 SDK 实际 IDL 只按 profile/type/time 清理；CDP 缺已证明的完整持久 origin/storage-key 枚举，当前 Chromium origin 清理也不能替代分区 key。没有把当前/观察到的 origin 列表或全 profile 删除冒充完整按站清理；所有权、旧共享 profile、SSO 与迁移前提已补设计§5.4，SB-03 此项仍未完成。为继续完整目标，推进仅依赖 SB-02 的独立 SB-06，不删减原清站要求。
- 本批超过8文件/400行，围绕同一插件设置链：source-api 的可选原对象 binding、Android 兼容 store/setter、实际 adapter/Screen、窄 IO runtime/Material 行及真实 UI/loader 夹具；没有复制登录算法或新增偏好主存。旧 JVM 构造器/默认路径保留；标准 namespace 按实际 preferenceKey 首次需要时捕获一次，legacy root 与 JVM collector 直接添加 Android 对象都先绑定原 store。未知 namespace 不猜、不泛迁移；运行时缺能力安全不可用，setup 失败给通用安全反馈。
- 普通动作执行原 click listener，false 消费结果不当登录失败；值类验证后执行原 change listener 一次，false 零宿主写。回调自写/清 Token 后读真实 backend，原 typed setter 同值写另以 per-original opaque identity 防覆盖。持久 missing 保持 null，显示只用显式 default；动作结束推进纯 RAM UI 代次，使其他行也重读。密码输入/摘要掩码、取消零回调、IO 收集/事件、源替换前后准入、全页 busy 与泛化错误均已接真实 production 链。原插件已进入的网络/自写副作用不承诺撤回。
- 有效红：`sb06-preference-callback-ui-red2-20261116-xml` UI6全失败（漏普通动作、listener未执行、密码明文、源替换后旧写）；`sb06-preference-namespace-branches-red-20261116-xml` 新UI2/真实loader2全失败，loader/class/codeSource前置通过。初次 RecordedRequest.path 编译错误未执行测试，不计产品红。`sb06-callback-boundaries-and-regression-20261116` 33项中30绿/3红，确认同值 setter/同 key 删除、跨行重读与多选持久化缺口。多选旧 U+0000 被本机 JDK Preferences 拒写，已与唯一既有 Core U+001F 格式统一；同 node 双向互读已实测，不增加序列化系统。`sb06-preference-default-propagation-red-20261116` 另取得显式默认 true 实际显示 Off 的红，修后 Runtime raw null 与 UI 显式默认分离。
- 最终组合证据为 **33个不同用例，零失败/错误/跳过**：`sb06-preference-final-green-format-20261116-xml` 的 UI9/真实loader2/Comix2共13绿，复用前述33项快照中未受后改影响的 descriptor17/旧Wiring3。主代理逐 XML 独立合计；不是最后代码全模块/全量重跑。受控 JAR 确认真实扩展 classloader/codeSource、原 listener、实际 namespace、canonical 自写/删除和 HTTP；Comix 是既有真实 APK 转换属性保护，不冒充 SB-07 中文站点登录验收。
- 末尾既定退出补验 `sb06-unsupported-dialog-red-20261116`：普通 click 返回 false 的真实 HTTP/summary 前置通过，未知 DialogPreference 无不可用反馈。窄 guard 只拒未知 Dialog，保 performClick()V 和已支持值类。首版同 guard 一次失败、只加 phase label 后一次通过，原失败的具体时序未实测定位，不归因为夹具。独审另确认 metadata load 与 action 共写反馈存在覆盖路径，最终分离两者状态所有权，load 不再清 action 错误；`sb06-dialog-feedback-repeat1-20261116`、`sb06-dialog-feedback-repeat2-20261116` 同一方法实际重复通过，覆盖普通 false 副作用及未知对话框不可用。该方法替换原33中的同名用例，不另加计数。
- 格式：`sb06-preference-final-format-check-20261116` 的 clean/new14检查通过；Full18仅旧SharedPrefs6/Adapter1/Screen74/Wiring198共279条，组合exit1，不冒称完整文件全绿。主代理从原始JSON按文件/rule/message/源行复算 HEAD283、actual279、新增0、删除4（删除原 setup raw-error 格式化调用），不整文件重排。末尾 Row/Test 两文件格式另通过；资源XML、manifest JSON、diff检查通过。manifest source-preferences.edit补真实证据，较广 EX-01 parity 仍 PARTIAL，不因本批勾选改成全插件兼容。
- 未实施目标部分者交叉独审 bridge/存储与 IO/UI，主代理核对整链，必要修正已关闭。SB-06 勾选只表示本任务实现、focused验证、独审和同批提交，不代表用户验收、真实网站认证成功或整个 roadmap 完成。无全量/完整模块、正式构建、发布、推送或桌面输入；SB-03 仍需完整清站、全 URL UA 等价和可见登录返回，SB-04/05/07–16按原前置继续。

### SB-07 — 真实中文插件账户回调（首批，整项未完成）

- 基线 `a306c940b772e0357eb845d119792bbf0735dbbc`，继续同一隔离 worktree 与两名既有实施代理。主代理负责契约、独审及证据核验，代理分别负责固定产物/账户回调和真实 UI/请求流程；唯一 Gradle 协调器串行执行。超过8文件/400行围绕同一真实插件设置链的必要 ABI、固定产物、隔离进程与本地物理传输，不新增另一套认证或偏好主存，不改原插件登录算法。首批预算60–90分钟；请求流程尚未闭合时另行申请新增成本，不把预算耗尽当作通过。
- [固定产物 provenance](../../app-desktop/src/test/resources/extensions/real/sb07-account-artifacts.provenance.json) 记录官方 `b035310-3` / source `b0353107338f4d7eb110a70f0c5ff83f83f75fba` 的花火1.6.7、再漫画1.6.2、東立1.6.1、禁漫1.6.64、哔咔1.6.14、Noy1.6.8。12个原始 APK/JAR 的 size/SHA 与生产 authenticator 签名验证通过；原始二进制不入库。再漫画1.6.1、禁漫1.6.59、哔咔1.6.11 的本机只读副本另按固定 hash 测试，已去签名且没有确证的原始签名 APK 配对，不能把源码声明版本或 metadata 指纹当作其密码学来源证明。无用户账号、密码或 Cookie 读取，仅使用进程隔离的虚构资料。
- `realSourceAccountTest` 复用现有 Test task 模式，启动固定隔离 PreferencesFactory，原插件加载前核验实际文件 backend；普通 `jvmTest` 排除该 tag，避免真实固定 ID 与普通 backend 混用。原始 JAR 经过实际安装 adapter 的 Page 构造 ABI 适配再由 strict production loader 执行；不反射替换 source.client。最初只替换 DI singleton 没有证明原客户端消费该值，后续 source.socketFactory/SSL 身份前置证实出口不符，因此那轮 IOException/空请求不计本地 HTTP 产品红，也不声称未尝试外部连接。改用既有 real-extension 夹具的 fresh registrar、保留生产客户端拦截器及实际 Jar，实际调用前继续核验 socket/TLS/NO_PROXY。
- 有效红：`sb07-checkin-red-20261116-xml` 中禁漫当前/本机旧版两行均被宿主错误禁用；`sb07-hanabi-linkage-diagnostic-20261116-xml` 直接原 binding 确认缺 `android.util.Patterns`，补固定 AOSP EMAIL_ADDRESS 后下一原回调在 `sb07-original-protocol-red-20261116-xml` 确认缺文本 Toast。`sb07-wire-phase-diagnostic-20261116-xml` 的 assertAll 另独立证实无 key 布尔动作 false 被误报为设置拒绝。最小修正只让无 key 控件使用内存值、不制造持久 key，并只对空 key Switch/CheckBox 抑制这条误导反馈；keyed veto、文本验证及不保存 true 保留。文本 Toast 投递既有生产通知总线，不把回调完成当作认证成功。
- 已核验的分层证据：`sb07-account-change-green-20261116-xml` 的6项验证真实 Hanabi Cookie 清除、再漫画当前/旧版与東立清 Token、Noy 纯 summary 设置及失效 owner 零回调；两项 Android focused 方法分别在 `sb07-android-keyless-baseline-20261116-xml`、`sb07-android-pattern-contract-20261116-xml` 通过，覆盖真实 Fragment/AndroidX 和共用8输入的原生 EMAIL_ADDRESS。后者是受控平台对照，不冒称执行真实插件 APK 的 Android 登录流程。六源签名/strict loader 与纯物理传输/邮箱测试的原始 XML 另按对应 key 保留；最终组合与格式结果在收口后追加，不提前记绿。
- 物理夹具的第二处有效红为 `sb07-production-tls-difference-20261116-xml`：不执行 source auth 的同生产客户端 HTTPS 也在握手阶段失败，同名证书主机对照亦失败，不能归因为插件认证。核对 JDK Socket 构造机制后只将夹具 `Socket()` 收紧为 `Socket(Proxy.NO_PROXY)`；不改生产 TLS、系统代理或 `java.net.useSystemProxies`。`sb07-direct-socket-regressions-20261116-xml` 同生产双 host 对照1、HTTP/HTTPS及拒绝路由3、共用邮箱1、既有 keyed 值/取消 UI2 全部通过，证明默认底层 Socket 系统代理路径是本机夹具的关键差异。该组合命令因随后格式失败而 exit1，行为7项本身零失败/错误/跳过；格式另在下一条关闭。
- 收尾 `sb07-auth-after-direct-candidate-20261116-xml` 的哔咔当前/旧版2项通过，执行原插件空 Token 登录、401后单次续期及错误凭据异常，保原 URL/拦截器、实际本地 HTTPS 请求及 Socket/TLS/NO_PROXY 前置。禁漫当前版的真实请求、签到日期和 false 不保存/不误报拒绝分支通过，但原 Handler 文本通知尚未被完整验收；旧版已到 `/login` 与首页 GET，网页协议夹具仍不充分。两项 JUnit 均仍失败，不按中间分支计绿，不把通知失败未经定位归因为文案或 Handler。组合为 **23个唯一用例通过、禁漫2项失败、零错误/跳过**，包含前述未受后改影响的分层证据复用，不声称最后代码重新整批执行或全模块通过。
- 首轮限定12个 Kotlin 文件 Format 与包含 Gradle脚本的13文件 Check 均通过；最早7文件 Format 的长行问题由实际后续 Check 关闭，先前 Chinese4条超长行只作等价拆行/引用缩短。`git diff --check` 通过，原产物12项 SHA/size 及2666字节公开测试 PKCS12 SHA 已独立核对；测试证书只由固定 leaf pin/host allowlist/loopback 夹具信任，不影响生产或系统信任。首轮 focused 尚有两项失败，因此未提交并于19:54UTC预算终点前冻结；用户随后明确批准追加30–45分钟，恢复同批修复与验证。
- 追加收口：当前版先同步断言通知、后等待异步通知的测试顺序不成立；改为外层有界等待实际 bus，再同步聚合失败，不改生产 Handler/Looper，也不把等待缺口称为 Handler 故障。旧1.6.59按固定原 JAR 字节码还原 `jmc_id`、首页 `#Comic_Top_Nav`/`#bouns-popup`、`/ajax/user_daily_event` 与 `/ajax/user_daily_sign`，首页及签到 HTTP 均要求并断言真实 Cookie。`error=finished` 在原插件另抛特殊异常；本夹具执行正常 sign POST 的 `msg=已经完成每日签到` return，随后由原代码写日期及发出“签到成功”提示，不用特殊异常绕过该链，不冒称真实站点状态已改变。
- `sb07-jinman-paired-candidate-20261116` 因 suspend await 被放进普通 assertAll lambda 而编译失败，未执行新用例，早先残留 XML 不计证据。修正为外层挂起等待后，`sb07-jinman-paired-behavior-20261116-xml` 的当前/旧版两项均 **2/0失败/0错误/0跳过**，fresh timestamp `2026-11-16T07:00:51.368Z` 已独立解析；请求、Cookie、日期、精确原通知、Off 状态及零空 key 持久化同时成立。与未受这些测试夹具修改影响的23项组合为 **25个唯一用例通过**，不是全模块/全量或最后代码重新整批执行。最后 `sb07-jinman-final-format-20261116` 单 Chinese 文件 Format/Check 通过，其余原13文件检查复用；本任务所有协调器均终态，launcher/test worker 已按归属核销。
- **SB-07 保持未完成**：再漫画/東立凭据更替后的真实重登、完整 Android 同插件契约、已登录重进页面和失败重试仍需补齐。当前六源账户回调、哔咔请求与禁漫签到证据不替代这些要求，不勾选任务、不更新公共功能承诺；没有完整模块/全量、正式构建、体验包、推送或真实站点人工验收。

### SB-07 — 再漫画当前版改账号后的原请求重登

- 首批已提交 `83b30519180d14b00f118aeeb8f2240685aaaaf3`，使用追加预算的余量，只在既有 SourceAccountChangeIntegrationTest 补当前1.6.2的请求期集成契约；未修改 production/helper、旧版或東立，不增加依赖或测试框架。
- 夹具按固定 b035 源码的 ResponseDto/UserDto/UserInfoDto 完整必填形状应答。先验证 caller 明确携带 A 的 Authorization 可成功且零登录请求，收集原设置不清 TOKEN；通过真实 Runtime/原 username listener 改 B，确认 TOKEN 清空；下一条无 Authorization 的原 API-prefix 请求触发原 `account-api.zaimanhua.com/v1/login/passwd` POST。只有 B 的固定测试凭据及原密码编码正确才返回 TokenB，受保护 API 也只有 BearerB 才200，随后核验标准偏好节点已持久化 TokenB与三请求次序。
- 原 getToken 在凭据非空时实际总会 POST，不存在“自动返回旧 TOKEN”的快捷分支；已有认证头由原 API 调用方携带，不能把首请求测试说成拦截器自动读取缓存。测试执行原 public source.client/拦截器/解析，不反射私有方法、不复制登录算法，保留实际 Socket/TLS/NO_PROXY 和拒绝路由断言。
- `sb07-zaimanhua-relogin-current-20261116-xml` fresh timestamp `2026-11-16T07:16:47.739Z`：1项、0失败/错误/跳过，已独立解析；`sb07-zaimanhua-relogin-format-20261116` 单文件 Format/Check 通过，纯排版不重跑行为。累计 **26个唯一用例组合通过**，其余25项无受影响改动，复用前述证据。所有23个协调器终态，本任务 launcher/test worker 无残留。SB-07仍未完成：旧再漫画/東立重登、完整 Android 同插件契约与真实 UI 重进/失败重试保留后续任务；无全量、打包或推送。

### SB-07 — 旧再漫画、東立重登与原 APK Android API 契约

- 基线 `d7a5b1d4cb`，继续两名既有代理、唯一 Gradle 协调器和60–90分钟预算。只增加真实行为验证及必要测试输入桥，没有修改生产认证、CookieJar 或插件算法。超过8文件/400行是固定 APK→JVM 输入取证、双端共享契约及测试入口的同一接线，不建立新的运行时认证设施。
- 旧再漫画1.6.1经原 JAR 核对仍使用同 v4/account-api、标准节点和 DTO，现与当前版共用原请求重登契约。東立使用原 public getPageList，先验证有效 TokenA/expiry 零登录，再由原 EMAIL 回调清 Token，随后同 public API 触发原 GoogleAuth POST、BearerB 页面请求并保存 refresh/expiry；请求大写 EMAIL/PASSWORD 字段按固定源码验证，不声称外站服务接受这些字段。`sb07-old-zaimanhua-and-apk-prepare-20261116-xml` 的业务2、`sb07-tongli-relogin-header-confirmed-20261116-xml` 的业务1均零失败/错误/跳过；同执行中的原 APK 准备项不计用户行为用例。
- Android 首机械 `Files.readString` 编译失败未执行回调。随后只选逻辑 class 的 Release task 仍因 forkEvery=1 扫描4052候选而大量短 fork；受控停止该过宽运行，保日志及先完成的東立 XML，状态 CANCELLED130且所有归属进程已退出，不因观察超时另起。永久入口改为 `-PsourceAccountFixtureOnly=true` 物理只选目标 class，默认排除此依赖外部固定 APK 的套件；缺 metadata/hash 错仍硬失败，SDK offline init只负责本机缓存，不再承担 class 筛选。
- 原 APK hash 始终固定 `0e6e9e58e40add19002d1927f986f14b5f014076eb4c265966be98e0dabaf32f`，生产 authenticator 已验仓库签名。先出现 Generated.e 缺帧，再出现 j0、v、k0 的类型/Function0 前置；都在实际账户回调之前，不计产品行为红。d2j reader与独立SDK36 dexdump确证原DEX子类NEW与父ctor直接调用；仅恢复这三个已实际阻塞位置的精确 JVM 构造桥，保原 invoke/回调/常量，其余代码 canonical 一致，由未实施者独审源码与实际生成件。没有关闭 verifier、使用 Desktop 字节码修补器、泛修其它17候选或换成更容易的 JVM JAR。首次 raw ZIP 曾被后次导出覆盖，首次派生 hash 仅留记录；后续 raw、frames、各桥 sibling 分别保留并验证，不能宣称首次 ZIP 仍可取或所有 hash 差异都已证明只是时间戳。
- 三桥后实际进入原 APK→真实 Android Source/AndroidX→生产 Fragment/DataStore→原 EMAIL/PASSWORD listener及setter。最初严格删名断言实际读到两个空值名；本机 OkHttp 与 RoboCookieManager bytecode加运行诊断确认原 Cookie.toString 发 `max-age=0`，Shadow不解析该属性而替换成空值，并非原回调未发过期请求。最终契约明确为透明 record+callOriginal 的真实 CookieManager API 过期命令、旧材料不可见及无关值保持，不修改 Shadow/生产 Jar或假造系统删除，不把它当实际 ART/WebView 物理删名证明。
- 共享 JSON 令双端输入相同。`sb07-shared-hanabi-native-and-desktop-final-20261116-xml` fresh Desktop `08:51:23.432Z`、Android `08:51:13.608Z` 各1项且0失败/错误/跳过，原Callback执行、两字段持久化、实际API调用/保留值均被覆盖；六文件 Check 全过，无旧基线豁免，四Kotlin限定Format过。现为 **29个唯一用户行为用例组合通过**（原26中 Hanabi以最终共享数据项替换，新增旧再漫画、東立、Android各1）；准备/DEX/桥验证单列过程证据，不冒充用户行为。原未受改变影响的绿按规则复用，没有完整模块/全量或最后整批重跑。45个协调器均终态，creationIdentity归属进程与TestWorker无残留，未杀共享daemon。
- **SB-07 继续未完成**：其余原 Android APK账户/HTTP契约、旧三版原签名 APK配对、真实 ART/WebView物理清名，以及真实UI重进/失败重试仍需后续。未更新公共能力承诺、打包、发布或推送。
