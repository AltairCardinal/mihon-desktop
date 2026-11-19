# 图源登录态同步 · 剩余执行 roadmap

实施目录 `D:/Codex/worktrees/mihon-source-session-20261115`，分支 `codex/source-browser-session-sync-20261115`，实现基线 `02d6cbab7e`。[后续设计](../architecture/source-session-audit-followup.md)定义契约，[原计划](2026-11-16-source-session-remaining-roadmap.md)保存测试类、固定 APK、原生证据及旧编号。下列第一个未勾选项是默认接续点。新会话从 **A1** 开始，第一个用户验收点是 **B3**。

基线有三处已跟踪的未提交修改（两端 PreparedBrowserCommitTest、SourceSessionPortability）及未跟踪 AndroidHotProfileRecoveryGateTest。先读实际 diff，保留归属；H0 可接续探针。统计沿用旧任务口径 7/20 已验收，另 6 项需要补齐。这里的勾选只跟踪剩余批次，不与旧分母相加。

## 第一阶段 · 让首条受限双向链可信

顺序 A1 → A2 → A3 → B1 → B2 → B3。每项在其正常生产入口做对应红绿与必要定向复验，使用现有测试类扩充实际缺口。预算为活动工时估计，含接线、定向构建、复核与提交；第一阶段合计 **11–18 小时**。重型验证在同一 worktree 串行。协议、信任及数据完整性改动在下游采用前由未实施者复核。已有通过且不受影响的场景沿用。

- [ ] **A1 · 确定谁可同步、哪些键可写（3–5 h，含 0.5–1 h 核对信任与旧格式；05A/B）**。修改双端平台 adapter、DI、scope 命名及本地精确 patch，首批只接一份明确的单 host 持久 Cookie 声明。共享别名、缺签名、替换同 ID 插件以及旧宽范围记录按设计处理。验收用真实 Desktop Jar 与 Android ART：受管 SID 更新/退出、同站无关 Cookie 及同名不同路径保留；不受信源与旧记录零读出/零应用。复用 DesktopSourceSessionWiringTest 与 AndroidSourceSessionBidirectionalInstrumentationTest。
- [ ] **A2 · 乱序记录收敛（1.5–2.5 h；04A）**。修正 AuthScopeCausalState 与必要的持久摘要，兼容已有能识别的记录。共享协议契约按 B→A、A→B（B 为 A 后继）、重复及并发兄弟分别入库并重启；得到相同合法 heads，撤销仍拒收旧 epoch。超上限可见并暂停，不截断。此项只改变因果与恢复表示。
- [ ] **A3 · Git 读写有界（2–3 h；04B）**。在 AuthGitChannel 和现有 transport 实现索引驱动读取、并发合并与当前树清理，承接 A2 的支配判定。扩充 AuthGitChannelTest：连续更新只留下有效头，竞争提交保留双方并发头、撤销水位及普通文件；超过每轮字节/数量预算时不继续下载，后续可推进；旧格式、超限和坏 blob 有明确结果，书架继续同步。
- [ ] **B1 · 用户选关即生效（1–1.5 h；06）**。从 SyncPanelController.submitCreateSpace 修复选择落盘与首次调度的先后。用已有 SyncSourceSessionSettingsIntegrationTest 操作配置界面，选择关闭并注入写失败；断言出现恢复反馈，首次同步/重启均无 auth I/O，重试复用原空间并保存关闭。覆盖正常默认开启及取消草稿。
- [ ] **B2 · 真实账号、退出与恢复事件（2–3 h；03D、05A/B）**。在 Android 正式插件绑定/销毁、受保护请求和双端采集接线，消费已验证退出；从真实启动解锁/同步入口恢复冷 inbox。复用再漫画 1.6.2 及冷导入夹具。通过真实改账号、取消、错误凭据、成功重登和源内退出驱动 epoch，验证过期/401/仅本机清除零撤销；排队后关开关或本机改账号，重启不覆盖。正常恢复无需测试主动注册观察器、通知认证成功或直接调用 retryPendingApplies。
- [ ] **B3 · 首条 Windows ↔ Android 冷同步用户验收（1.5–3 h，含双进程夹具联通；05A/B、06）**。运行设计中的双向 A/B 场景，复用同一 Git fixture、两个正式 adapter 和真实受保护 HTTP。覆盖关开、冲突整组选择与跨端退出，收录一份双向 HTTP 身份与无关 Cookie 保留的脱敏证据，写明 Android 冷窗口。发现生产缺口归入对应 A/B 项；通过后可独立交付受限体验候选。

## 第二阶段 · Android 日常使用

- [ ] **H0 · 判定热 profile 恢复与退役（1–1.5 h，专用预研；03F）**。沿用草稿相同 provider、独立 profile 与隔离 AVD。创建并落盘后，用两个独立新进程/分开的 profile 样本分别验证非创建恢复与首次操作即删除，再次启动核验退役。用断言体现结果，记录 provider、API、动作顺序及异常；可输出否定结论。只有恢复、隔离、确切退役都可用才选定此实现；否则先给出候选替代与单项验证成本。
- [ ] **H1 · 热 profile 接入（条件估计 8–12 h；03F）**。依次完成持久激活与崩溃恢复（3–4 h）、固定 HTTP call/迟到 body 与观察（2.5–4 h）、WebView 绑定与旧代次退役（2.5–4 h）。每段各验其真实 ART 入口；总验收为使用过网页/HTTP 后接收新账号，旧页面或迟到响应不能复活旧组。取消、进程死亡及退役失败保留实际可恢复状态。H0 若否决当前策略，先重估本项，继续可独立的 S/M 预研。
- [ ] **H2 · 日常自动消费（2–3.5 h；05C）**。复用 SyncRuntime 的启动/前台/既有调度，dirty 按 scope 去重，Revoke 单独保留。沿 B3 的站点和同一仓库，在两端都已使用过网页和受管 HTTP 后验证双向应用、离线恢复、用户编辑优先以及停用后旧任务零写入。只补调度和热生命周期的差异。

## 第三阶段 · 固定中文图源与 macOS

S1–S3 共用 B3 已验证的交换端口；日常热应用依赖 H2。每行包含独立预研和有条件的实施/验证预算，预研先用原计划固定版本确定实际材料及一个可推翻方案的受保护请求。出现新增平台能力时按证据重估该行。单向通过、公开站点不可用、材料仅本机分别记录。

| 状态与任务 | 预研 + 实施/验证 | 可独立交付的行为与最小验收 |
|---|---|---|
| S1 · Komiic（07A） | 0.75–1.25 + 2.75–4.25 h | 按实际依赖接完整 Cookie 组、域和路径。两端分别登录后在另一端请求同一账号，过期与退出可区分；若必需 session-only，验证短时交付与重启失效。 |
| S2 · 再漫画（07B） | 0.5–0.75 + 2.5–3.75 h | 复用 B2 的真实回调，按声明导入原偏好节点中的允许材料。双向读到正确账号、失败可重登、改账号与退出使旧组失效；检查密码和旋转材料未传输。 |
| S3 · CCC（07C） | 0.75–1.25 + 3.5–5 h | 仅对声明 origin/key 接站点存储 adapter；验证令牌与配套 Cookie 同组，两向请求、清除、失败补偿；相邻 origin 和其他键保留。 |
| M · macOS（08） | 1.5–2 + 5.25–8.5 h | 有真实 Mac 即可预研 WKWebView ↔ WKHTTPCookieStore ↔ 受管 HTTP、代理及窗口生命周期；实现沿用共享会话。用项目 macOS 验收入口验证详情/图源页登录返回、取消、清除重开、失效原请求不重试，最后与另一端完成同仓交换。 |

- [ ] S1 完成 Komiic 的上述验收。
- [ ] S2 完成再漫画的上述验收。
- [ ] S3 完成 CCC 的上述验收。
- [ ] M 完成 macOS 的上述验收。

S1/S3 前置证据（2026-11-19）：旧计划以站点名称列样本。历史发布 `b035310-3` 提供 Komiic 1.6.11（APK 声明 SHA-256 `25e0ec8c24cf80fa8e906ef0ed238020cff3e3511eafc49c1c085bcd2ca8572e`）和 CCC 1.6.4（`ff642ad6632d19bf33859d46ff55a9c3169110c9f93c986af18134153e4eec40`）作为候选，实物及签名待核验。[历史发布](https://github.com/keiyoushi/extensions/releases/tag/b035310-3)

- Komiic 插件在图片请求前检查 `komiic-access-token` 的到期时间，并可能调用 `/auth/refresh`。匿名 `accountQuery` 在 `/api/query` 返回 HTTP 200、`account=null` 和一条 GraphQL 错误。验收应检查账号 ID 并走真实图片请求。Cookie 完整组、属性、轮换及跨设备行为待核验。[固定源码](https://raw.githubusercontent.com/keiyoushi/extensions-source/b0353107338f4d7eb110a70f0c5ff83f83f75fba/src/zh/komiic/src/eu/kanade/tachiyomi/extension/zh/komiic/Komiic.kt) [公开网页脚本](https://komiic.com/assets/index-Qe6s1nt9.js)
- CCC 插件从 `https://www.creative-comic.tw` 读取 localStorage 的 `accessToken`，同时缓存令牌及其派生的页面解密参数。匿名访问 API 的 `/member` 返回 HTTP 401。网页用该接口的 `data.id` 识别账号，401 时会尝试使用自身 refresh 材料。验收应核对新令牌导入后的插件缓存失效、相邻键保留以及旧刷新材料是否能覆盖新账号。[固定源码](https://raw.githubusercontent.com/keiyoushi/extensions-source/b0353107338f4d7eb110a70f0c5ff83f83f75fba/src/zh/creativecomic/src/eu/kanade/tachiyomi/extension/zh/creativecomic/Creativecomic.kt) [公开网页脚本](https://www.creative-comic.tw/js/app.3733dbea.js)

## 收口

- [ ] **F · 用户体验与资源测量（2.5–4 h；09）**。用相同架构、JRE 与构建条件比较基线和功能候选。记录压缩/解包体积、独立 runtime 与缓存、未开网页的阅读、首开/再开时间、打开及关闭稳定期内存/句柄、10 次开关趋势。Windows 实体 IME、图源请求头/UA/代理、取消/失效请求只重试有效原请求、各平台用户链按原设计补尚缺证据。交付可追溯的 preview 与逐平台支持表，列明哪些站点由固定插件/本地站点验证、哪些实际站点已体验。

H0 后走通当前候选时，全部剩余工作约 **42–66 小时**（取整，含第一阶段与各预研）；设备/站点不可用的等待另记。优先验收点为 B3、H2、各代表源、Mac 及 F。预研交付结论后更新对应条件估计，进度以实际完成的验收项记录。
