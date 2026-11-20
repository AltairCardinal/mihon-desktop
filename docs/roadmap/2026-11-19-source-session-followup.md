# 图源登录态同步 · 剩余执行 roadmap

2026-11-20 接续。当前执行入口为[图源登录与会话同步交付路线图](2026-11-20-source-session-delivery.md)。下文保留本期任务、当时的顺序及验证证据。

实施目录 `D:/Codex/worktrees/mihon-source-session-20261115`，分支 `codex/source-browser-session-sync-20261115`，实现基线 `02d6cbab7e`。[后续设计](../architecture/source-session-audit-followup.md)定义契约，[原计划](2026-11-16-source-session-remaining-roadmap.md)保存测试类、固定 APK、原生证据及旧编号。本期第一个用户验收点为 **B3**，当前接续顺序见页首。

基线有三处已跟踪的未提交修改（两端 PreparedBrowserCommitTest、SourceSessionPortability）及未跟踪 AndroidHotProfileRecoveryGateTest。先读实际 diff，保留归属；H0 可接续探针。统计沿用旧任务口径 7/20 已验收，另 6 项需要补齐。这里的勾选只跟踪剩余批次，不与旧分母相加。

## 第一阶段 · 让首条受限双向链可信

顺序 A1 → A2 → A3 → B1 → B2 → B3。每项在其正常生产入口做对应红绿与必要定向复验，使用现有测试类扩充实际缺口。预算为活动工时估计，含接线、定向构建、复核与提交；第一阶段合计 **11–18 小时**。重型验证在同一 worktree 串行。协议、信任及数据完整性改动在下游采用前由未实施者复核。已有通过且不受影响的场景沿用。

- [x] **A1 · 确定谁可同步、哪些键可写（3–5 h，含 0.5–1 h 核对信任与旧格式；05A/B）**。修改双端平台 adapter、DI、scope 命名及本地精确 patch，首批只接一份明确的单 host 持久 Cookie 声明。共享别名、缺签名、替换同 ID 插件以及旧宽范围记录按设计处理。验收用真实 Desktop Jar 与 Android ART：受管 SID 更新/退出、同站无关 Cookie 及同名不同路径保留；不受信源与旧记录零读出/零应用。复用 DesktopSourceSessionWiringTest 与 AndroidSourceSessionBidirectionalInstrumentationTest。
- [x] **A2 · 乱序记录收敛（1.5–2.5 h；04A）**。修正 AuthScopeCausalState 与必要的持久摘要，兼容已有能识别的记录。共享协议契约按 B→A、A→B（B 为 A 后继）、重复及并发兄弟分别入库并重启；得到相同合法 heads，撤销仍拒收旧 epoch。超上限可见并暂停，不截断。此项只改变因果与恢复表示。
- [x] **A3 · Git 读写有界（2–3 h；04B）**。在 AuthGitChannel 和现有 transport 实现索引驱动读取、并发合并与当前树清理，承接 A2 的支配判定。扩充 AuthGitChannelTest：连续更新只留下有效头，竞争提交保留双方并发头、撤销水位及普通文件；超过每轮字节/数量预算时不继续下载，后续可推进；旧格式、超限和坏 blob 有明确结果，书架继续同步。
- [x] **B1 · 用户选关即生效（1–1.5 h；06）**。从 SyncPanelController.submitCreateSpace 修复选择落盘与首次调度的先后。用已有 SyncSourceSessionSettingsIntegrationTest 操作配置界面，选择关闭并注入写失败；断言出现恢复反馈，首次同步/重启均无 auth I/O，重试复用原空间并保存关闭。覆盖正常默认开启及取消草稿。
- [x] **B2 · 真实账号、退出与恢复事件（2–3 h；03D、05A/B）**。在 Android 正式插件绑定/销毁、受保护请求和双端采集接线，消费已验证退出；从真实启动解锁/同步入口恢复冷 inbox。复用再漫画 1.6.2 及冷导入夹具。通过真实改账号、取消、错误凭据、成功重登和源内退出驱动 epoch，验证过期/401/仅本机清除零撤销；排队后关开关或本机改账号，重启不覆盖。正常恢复无需测试主动注册观察器、通知认证成功或直接调用 retryPendingApplies。
- [x] **B3 · 首条 Windows ↔ Android 冷同步用户验收（1.5–3 h，含双进程夹具联通；05A/B、06）**。运行设计中的双向 A/B 场景，复用同一 Git fixture、两个正式 adapter 和真实受保护 HTTP。覆盖关开、冲突整组选择与跨端退出，收录一份双向 HTTP 身份与无关 Cookie 保留的脱敏证据，写明 Android 冷窗口。发现生产缺口归入对应 A/B 项；通过后可独立交付受限体验候选。

A1 证据（2026-11-19）：`a1-desktop-host-green` 通过 7 项 Desktop 定向测试及本批 ktlint。真实已签名、由生产安装器加载的 Jar 经图源客户端验证未登录 401、SID 采集、精确清除、远端应用 200 及退出后 401。`a1-data-green-desktop-ui-red` 的数据层 11 项通过，覆盖旧 scope 远端 blob 未下载、SQLite 待应用隔离和未授权入口拒绝。Android 两项定向 JVM 测试通过，API 36 隔离 ART 中 SID 精确更新/退出、热进程保留加密待重启记录、冷进程恢复 HTTP 200 以及正式 DI 无默认声明四项通过。ART 证据保存在 `.gradle-coordinator/h0-art-final`、`.gradle-coordinator/h0-art-final-resume` 和 `.gradle-coordinator/a1-art-di`，宿主固定，DI 项使用更新的 test APK。应用默认声明表为空，首份单 host SID 声明仅用于签名测试夹具。真实双向共用 Git 验收留在 B3。

A2 证据（2026-11-19）：`a2-causal-final` 通过 Desktop JVM 与 Android JVM 共享协议契约各 11 项，覆盖乱序、重复、兄弟节点、跨 epoch 撤销和预算。最终旧待应用行补验 `a2-legacy-pending-green` 通过 SQLite 7 项和 HTTP 运行时集成 6 项及定向 ktlint。复验包含重启、旧因果 JSON、同 ID 不同摘要、真实 HTTP 恢复只消费有效头、已撤销材料重放和超限不写 outbox。代码经未参与实施的代理复核及修复复核。

A3 证据（2026-11-19）：`a3-git-final-formatfix` 通过 SQLite 8 项、HTTP 边界 2 项与双端共享协议各 13 项，验证 32 scope/1 MiB 分轮、持久确认与重启续传。后续局部收口由 `a3-last-boundary-green-formatfix` 复验 Git 14 项、实际 HTTP 运行时 8 项与定向 ktlint。主代理独立复核后补验 Git 竞争、未知替换 blob 保留、坏项隔离和活跃 blob 丢失时的重新发布。旧索引保留读取和已认证撤销水位，升级证据不足时保存原树。当前树清理与发布同一提交完成，历史提交仍可能保留旧密文。

B1 证据（2026-11-19）：真实 Compose 选择关闭并注入持久写失败，`b1-create-policy-red-compilefix` 复现旧实现继续进入创建。修复后 `b1-create-policy-green` 通过 5 项 Compose、9 项持久偏好、11 项运行时定向用例与 ktlint。创建前先提交偏好，失败保留仓库和草稿并显示可重试反馈；重建运行时后依然未连接，复用原仓库只写入一次空间引导记录。首次同步及再次重建运行时后的启动同步均未进入会话 I/O，持续读回关闭。默认开启、取消草稿及普通书架同步通过。

B2 阶段证据（2026-11-19）：固定再漫画 1.6.2 在 API 36 ART 经真实安装、原设置回调、HTTPS 登录和保护请求验证账号代次。未注册观察器、坏偏好阻断 HTTP、安装证明失效仍返回旧认证、401 保留旧认证均实际复现。最终 `b2-plugin-art-final` 通过，覆盖公开 200 不授认证、编辑和重进、错误凭据、成功重登、旧实例失效、正式卸载。共享冷恢复 `b2-disable-inflight-green` 复验 28 项，`b2-cold-regression2` 保留未受最后策略复核改动影响的 Store 8 项。Android 分进程的正常、停用、较新本机账号各通过两阶段，证据为 `b2-cold-art-normal`、`b2-cold-art-disabled`、`b2-cold-art-newer-final`。生产前台调度消费合成受信源的持久待应用项，实际 HTTP 观察到 Alice 恢复、选关保留 401 与待重启记录，以及本机 Bob 落盘并保留、Alice 显示冲突。APK 构建、定向 JVM 和格式检查见 `b2-final-art-apks`、`b2-final-fixture-recheck-apk` 与 `b2-plugin-lifecycle-green-apks`。

B2 启动补验复现了首次调度看到空目录、图源随后注册却一直留存待应用记录的情况（`b2-delayed-art-red-stable`）。修复后 `b2-readiness-no-hook-apks` 的定向格式和构建通过。同一宿主和测试 APK 在两次独立隔离运行均通过准备进程与恢复进程（`b2-delayed-art-no-hook-one`、`b2-delayed-art-no-hook-two`）。首次目录就绪自动恢复原生 SID，实际 HTTP 从 401 到 Alice，普通同步完成计数保持原值。已验证站内退出仍在 B2 内继续。

B2 桌面站内退出已通过 `b2-logout-final-green` 的 5 项共享用例、8 项签名 JAR 与原设置界面用例、7 项原 Desktop 接线用例及定向格式。实测覆盖取消、一次真实 POST、持久入队失败后同证明重试、授权或注册变更使旧证明失效，以及留下并发账号。Git 失败后只重试同一 Revoke 记录，未确认 Session 留在本机队列。共享 HTTP 核验检查完整受管组、实际网络头和精确过期。Android 站内退出继续用同一证据契约，默认声明保持空表。

B2 Android 站内退出证据（2026-11-20）：`b2-android-logout-art-ui-red5` 在真实签名源、HTTP 登录和持久发布记录均就绪后，复现设置页缺少入口。`b2-android-logout-art-ui-green3` 与 `b2-android-logout-art-ui-401` 各通过一项。立即进入源设置后接入真实连接状态，取消零请求，确认走站点真实 POST 和原生 SID 删除，只为已发布的对应 epoch 持久写入一条 Revoke。站点返回 401 时保留 Cookie、显示失败并零撤销。两轮用同一签名 APK 对，安装摘要匹配且模拟器已关闭。HTTP 精确删除的原生事件先由 `b2-android-logout-art-native-red` 复现，再由 `b2-android-logout-art-native-green` 复验，本轮正例再次覆盖。

`b2-android-logout-art-local-clear` 与 `b2-android-logout-art-unconfirmed-expiry` 各通过一项。真实设置页本机清除、真实源客户端收到精确过期响应分别清除了原生 SID，两组都未生成授权票据或持久撤销，也未发出站内退出请求。过期证明容量由 `b2-android-proof-capacity-red` 复现，`b2-android-proof-capacity-green` 验证过期后释放名额、未过期证明保留和同一证明 ACK。`b2-android-logout-art-capacity-final` 用最终候选再次通过真实设置取消、退出确认与对应 epoch 入队。上述 ART 运行均核对已安装签名 APK，结束后模拟器均已退出。

B2 双端容量收口：`b2-h1-verified-foundations2` 通过共享容量用例、Desktop 真实退出 8 项、定向格式和两 APK 构建。`b2-android-logout-art-shared-final` 在签名扩展和最终共享实现上再次通过真实 Android 源设置、取消零请求、确认后原生精确删除，以及对应 epoch 的持久 Revoke 入队。已核对 APK 安装摘要、签名和设备退出。

B3 证据（2026-11-20）：[Windows](../../app-desktop/src/test/kotlin/mihon/desktop/sync/DesktopAndroidSourceSessionAcceptanceTest.kt) 和 [Android](../../app/src/androidTest/java/eu/kanade/tachiyomi/data/sync/AndroidWindowsSourceSessionAcceptanceInstrumentationTest.kt) 用同一受密码保护的 Git API 夹具、签名测试源及回环站点。Windows 定向 JVM 一项、API 36 x86_64 与 WebView 133.0.6943.137 的 Android 五次独立进程运行均通过。APK 签名、实际安装摘要和模拟器退出均已核对，证据见 `.gradle-coordinator/b3-e2e-full-two/result.json` 和 `b3-windows-full-two`。自动化通过，人工体验仍待独立确认。

| 流程 | 受保护 HTTP 与同步结果 |
|---|---|
| Windows → Android | Windows 发布 Alice。Android 使用过 WebView，暂存为待重启，受保护请求仍为 401。重启后的首次本机恢复得到 Alice 200，未修改时再同步的授权写入数保持原值。 |
| 关闭 → 重新启用 | Android 关闭授权同步后在本机登录 Bob，Windows 仍为 Alice 200，授权写入数保持原值，普通书架在两端可达。重新启用后 Android 发布 Bob 的加密记录。 |
| Android → Windows | Windows 拉取后保留 Alice 200 并显示冲突。显式选择远端整组后得到 Bob 200。 |
| 跨设备撤销 | Windows 撤销后得到 401。Android 热进程暂存撤销，再重启后得到 401。两端全程保留同站 `theme` 及同名 `/local` Cookie。 |

B3 两个缺陷均先在实际链路复现。`b3-e2e-forward-four` 记录 Android 冷恢复后同一份持久 Cookie 反向回传；`b3-changed-account-diagnostic-branch` 记录同 epoch 下 Bob 已持久入箱但 Windows 未显式报出冲突。修复后 `b3-changed-account-green` 的 11 项双向 HTTP/SQLite/Git 及 9 项冷恢复定向测试通过，最终全链验证通过。

## 第二阶段 · Android 日常使用

- [x] **H0 · 判定热 profile 恢复与退役（1–1.5 h，专用预研；03F）**。沿用草稿相同 provider、独立 profile 与隔离 AVD。创建并落盘后，用两个独立新进程/分开的 profile 样本分别验证非创建恢复与首次操作即删除，再次启动核验退役。用断言体现结果，记录 provider、API、动作顺序及异常；可输出否定结论。只有恢复、隔离、确切退役都可用才选定此实现；否则先给出候选替代与单项验证成本。
- [x] **H1 · 热 profile 接入（替代退役平台预研已完成，实施暂估 9–14 h；03F）**。按[持久退役队列](../architecture/source-session-audit-followup.md#后续平台与材料)依次完成持久激活与崩溃恢复、固定 HTTP call/迟到 body 与观察、WebView 绑定与旧代次退役，每段各验真实 ART 入口。原 8–12 h 实施估计增加 1–2 h，用于残余 profile 上限、待退役项复核及冷导入回退验证。总验收为使用过网页/HTTP 后接收新账号，旧页面或迟到响应不能复活旧组。取消、进程死亡及退役失败保留实际可恢复状态。S/M 预研可独立推进。
- [x] **H2 · 日常自动消费（2–3.5 h；05C）**。复用 SyncRuntime 的启动/前台/既有调度，dirty 按 scope 去重，Revoke 单独保留。沿 B3 的站点和同一仓库，在两端都已使用过网页和受管 HTTP 后验证双向应用、离线恢复、用户编辑优先以及停用后旧任务零写入。只补调度和热生命周期的差异。

H0 证据（2026-11-19）：两次使用 API 36 x86_64 独立 AVD，provider 均为 `com.google.android.webview` 133.0.6943.137，AndroidX WebKit 1.12.1。用 [AndroidHotProfileLifecycleGateTest](../../app/src/androidTest/java/eu/kanade/tachiyomi/network/AndroidHotProfileLifecycleGateTest.kt) 中四个方法按文件顺序逐个运行，runner 传 `-e rs03cLabel h0-profile-lifecycle`。在每次启动前 force-stop 同一 dev 宿主并保留数据。两次均通过创建/隔离、非创建恢复及首次操作即删的当场断言。无等待对照的四个进程 PID 为 2511、4424、4640、4745，最后一项因退役样本重新出现而失败。另一次仅在退役进程用 runner 的 `-e delay_msec 15000` 让进程在删除后继续运行 15 秒。PID 为 2517、4309、4452、4622，最后一项枚举已无样本，但非创建查询返回非空 `ProfileImpl`，仍未通过。两次有限文件观测均未定位 registry 的持久文件。原始日志和 APK/安装签名核验见 worktree 的 `.gradle-coordinator/h0-art/result.json` 与 `.gradle-coordinator/h0-art-settled/result.json`。两次自启动 AVD 已正常退出。

最终专用复验使用另一个隔离 AVD，保留 15 秒对照。进程 PID 为 3429、3618、3742、3892，前 3 项通过。最后一项再次观察到枚举已移除，`getProfile` 返回非空对象，读取其 CookieManager 抛出 `NullPointerException`，因此退役仍未通过。专用测试已通过定向 ktlint。宿主与 test APK 的签名和已安装哈希一致，原始证据见 `.gradle-coordinator/h0-art-final-resume/result.json`，本次 AVD 已退出，serial 消失。

H1 替代方案平台证据（2026-11-19）：[AndroidHotProfileRetirementResearchTest](../../app/src/androidTest/java/eu/kanade/tachiyomi/network/AndroidHotProfileRetirementResearchTest.kt) 使用 API 36 x86_64、WebView 133.0.6943.137 的新隔离 AVD。runner 传 `-e rs03cLabel h1-profile-retirement`，按文件顺序分进程运行三个方法并保留应用数据。PID 2574 验证旧 HTTP 迟到写入与新 profile 隔离，PID 4250 在精确过期及 flush 读回后到达检查点并主动终止，PID 4427 从原子文件读回路由和待退役项，确认旧 SID 缺席及新 SID 与相邻 Cookie 保留。首尾两项通过，中间为预期中断且旧 PID 已退出。定向 ktlint、APK 签名与安装哈希通过，原始证据在 `.gradle-coordinator/h1-art-retirement/result.json`，本次 AVD 已退出。生产接线与残余上限仍由 H1 验收。

H1 启动接线阶段证据（2026-11-20）：[真实 Application 冷进程测试](../../app/src/androidTest/java/eu/kanade/tachiyomi/network/AndroidCookieActivationRecoveryInstrumentationTest.kt) 在 API 36 x86_64、WebView 133.0.6943.137 验证默认仓跨进程保持、缺失命名路由关闭对应 host、全局清除等待并保留旧值，以及 provider 版本不匹配时拒绝已经存在的原生命名仓。证据分别见 `h1-activation-default-baseline`、`h1-activation-missing-guard`、`h1-activation-clear-green`、`h1-activation-provider-mismatch`，各两进程通过。命名仓创建后立即结束进程的对照没有通过原生准备条件。给创建步骤留出原生注册落盘窗口后，`h1-activation-known-red-settled` 通过非创建原生读回并复现正式导出失败。`h1-activation-known-green` 则由正式客户端读到命名仓账号 200，收到更新响应后从该仓读到新 SID，旧默认仓保持原值。等待参数只用于建立测试样本。真实热切换、迟到响应、网页和持续退役队列仍未接入。

独立复核发现回写选择仓与启动准入之间的竞态。将选择放入准入区间后，`b2-h1-verified-foundations2` 的定向格式和 APK 构建通过，`h1-activation-known-final` 重新通过两个 Android 进程及安装签名核验。本阶段复验使用 `-e h1Activation known-named`，分进程调用 `seedDefaultAndKnownNamedProfileRoute`、`applicationRoutesProductionHttpAndExportToKnownProfile`，仅创建样本的 runner 传 `-e delay_msec 15000`。模拟器已退出。

H1 默认仓退役证据（2026-11-20）：`h1-activation-retire-default-red` 确认新进程可非创建读到原生命名仓，随后实际应用因待退役项进入 `RepairRequired`。修复后 `h1-retire-default-green-apks` 定向格式和两份 APK 构建通过。`h1-activation-retire-default-green` 三进程证实旧默认仓仅清指定根路径 SID，主题及同名 `/local` Cookie 保留，命名仓受保护 HTTP 为 200，第三进程仍读到确认和原生缺席。`h1-activation-retire-unavailable` 与 `h1-activation-retire-missing-material` 各通过两进程，分别保留后端缺失及命名仓缺少受管组时的旧 SID 和待办。`h1-activation-retire-legacy-v1` 在准备检查点收到预期的宿主中断，后续进程通过原有 v1 恢复、待办清除及实际 HTTP 验证。四次运行均核对安装摘要与签名并清理模拟器。

H1 旧命名仓退役证据（2026-11-20）：`h1-activation-retire-named-red` 在两个原生命名仓均通过非创建前置检查后，复现应用因新退役记录进入 `RepairRequired`。定向格式和 APK 构建 `h1-retire-named-green-apks2` 通过。`h1-activation-retire-named-green` 三进程证实只清旧命名仓的受管根路径 SID，旧仓主题、同名 `/local` 值和默认仓保留，当前命名仓持续返回 200。第三进程仍可非创建打开旧物理仓，读取相邻 Cookie 及持久退役确认。`h1-activation-retire-named-unavailable` 两进程证实旧名缺失时保留原待办及旧身份，当前命名仓 HTTP 仍为 200。当前容量计入已确认的残余命名记录，热切换耗尽与回退留待生产写入路径验证。

同一对签名 APK 在 `h1-activation-retire-default-regression` 中重新通过默认仓退役三进程。旧命名、旧名缺失、旧默认三组均核对安装摘要及设备退出。

H1 命名仓预留证据（2026-11-20）：`h1-activation-reserve-provision-red` 复现准备动作返回待重启却未持久化预留，`h1-activation-reserve-budget-red` 复现应用启动拒绝含待核实名字的合法状态。`h1-prepare-profile-green-apks` 与 `h1-prepare-profile-replay-test-apk` 定向格式、 APK 构建通过。`h1-activation-reserve-provision-green` 两进程实际核对唯一空仓，同进程重复准备及重启后重复准备均未新增记录，默认仓继续返回原账号 200。`h1-activation-reserve-budget-green` 两进程验证两个不可核实旧名仍占同 host 容量、原生查询未创建它们、日志保持原样，既有冷补丁更新了受保护 HTTP 身份并保全两项无关 Cookie。设备签名、安装摘要和退出均已核对。预留尚未接入交换入口，下一段验证运行中原子切换、旧 HTTP 代次和网页绑定。

H1 内部激活与 HTTP 证据（2026-11-20）：`h1-activation-activate-late-response-red` 确认空命名仓和旧请求已就绪后，复现激活返回 `NeedsRestart`。`h1-activate-late-response-green-apks3` 的两份 APK 和定向格式通过。`h1-activation-activate-late-response-green` 两进程验证首个新请求返回 200、迟到初始响应只更新默认仓，当前身份及主题、同名 `/local` Cookie 保持。`h1-activation-http-cold-guard-green` 两进程复验未读响应体继续阻止冷导入及嵌套客户端无法绕过冷准入。

`h1-activate-extended-test-apk` 的定向格式和测试 APK 通过，使用相同宿主补验三组。`h1-activation-activate-late-trailers-green` 两进程验证旧读完和关闭响应时的尾部 Cookie 仅写旧仓，活跃仓观察没有产生旧写入事件，当前 HTTP 仍返回 200。`h1-activation-activate-revoked-before-commit-green` 三进程验证原生写完后调用方失效，日志保持原路由，已写的预留跨进程隔离，下一次准备选择另一原生名。`h1-activation-activate-after-restart-green` 三进程验证真实激活产出的日志驱动启动退役，仅清旧根路径 SID，主题及同名 `/local` 保留。各组核对 APK 签名与安装摘要，模拟器均退出。网页绑定、运行中退役及交换入口仍待验。

H1 内置浏览器启动证据（2026-11-20）：`h1-activation-webview-named-red` 先确认命名仓存在且有账号，随后实际 `WebViewActivity` 未发出受保护页请求。`h1-webview-named-green-apks2` 的两份 APK 和定向格式通过。`h1-activation-webview-named-green` 两进程验证同一入口的网页请求带命名仓账号，网页响应回写到命名仓，正式导出同步读到新值，默认仓原账号保留。`h1-activation-browser-cold-guard-green` 复验实际默认仓 Activity 关闭后冷导入仍须重启。签名、安装摘要及退出均已核对。持续打开的页面、后台 WebView 和真正交换阶段仍待验。

H1 已打开页面证据（2026-11-20）：`h1-activation-webview-late-page-red` 确认旧浏览器发出带默认账号的请求后，复现激活仍返回 `NeedsRestart`。`h1-webview-late-page-green-apks2` 的两份 APK 和定向格式通过。`h1-activation-webview-late-page-green` 两进程验证持有旧页面时新路由可提交，迟到网页 Cookie 只写默认仓，当前命名仓 HTTP 仍返回 200，旧页面实际销毁且原生释放完毕后当前观察代次未推进。`h1-activation-webview-named-lifecycle-regression`、`h1-activation-browser-owner-lifecycle-regression` 与 `h1-activation-browser-cold-lifecycle-regression` 分别复验命名仓首次加载、原生弹窗释放及旧冷导入保护。各组核对 APK 签名、安装摘要及模拟器退出。

H1 后台网页证据（2026-11-20）：`h1-activation-webview-late-background-red` 在旧 HTTP 请求已到达、新路由已提交的情况下复现旧挑战 Cookie 清理失败，浏览器尚未发起登录表单。`h1-webview-late-background-green-apks` 的两份 APK 和定向格式通过。`h1-activation-webview-late-background-green` 两进程通过本地挑战页触发真实后台 WebView，带旧账号提交 HTML 表单并使用新收到的旧仓挑战 Cookie 重试 200，命名仓保持当前账号 200，旧网页未发布当前账号观察。普通后台表单和迟到响应后的新进程退役分别由 `h1-activation-browser-background-default-regression` 和 `h1-activation-browser-background-http-regression` 复验。三组均核对安装摘要与签名并确认模拟器退出。

H1 运行中退役证据（2026-11-20）：`h1-activation-retire-live-red` 验证旧网页及 HTTP 均已释放后，现进程仍等不到退役确认。`h1-retire-live-green-apks` 的两份 APK 和定向格式通过。`h1-activation-retire-live-green` 两进程确认旧原生网页销毁后，未消费的旧响应仍维持旧组；最后关闭该响应后，当前进程精确清除默认仓根路径 SID 并持久确认，默认与新仓都保留各自相邻 Cookie，当前身份 HTTP 200。固定同一套 APK 的响应头、尾部 Cookie、后台网页及旧命名仓启动恢复分别通过 `h1-activation-retire-live-response-regression`、`h1-activation-retire-live-trailers-regression`、`h1-activation-retire-live-background-regression`、`h1-activation-retire-live-startup-named-regression`。五组核对签名、安装摘要与模拟器退出。

H1 命名仓冷回退证据（2026-11-20）：`h1-activation-named-cold-budget-red` 在两项不可核实预留占满容量、命名仓本身可读时，复现冷补丁返回 `NeedsAdapter`。`h1-named-cold-green-apks2` 的两份 APK 和定向格式通过。`h1-activation-named-cold-budget-green` 两进程验证现有命名仓受保护请求更新为 200，默认仓原账号、主题和同名 `/local` 保留，预留日志保持。`h1-activation-named-cold-crash-green` 在持久化完整命名路由身份后主动终止真实进程，第三进程恢复正确命名仓原账号并清除待恢复记录。`h1-activation-named-cold-legacy-regression` 重跑既有默认仓中断与恢复。三组均核对安装摘要、签名和设备退出。

H1 正式交换热接收证据（2026-11-20）：`b3-e2e-h1-warm-red` 在同一真实 Windows Git 夹具已发布会话、Android 已通过受信签名 APK 使用网页和 HTTP 后，复现正常加入同步空间的结果仍为 `NEEDS_RESTART`。`h1-b3-warm-green-apks3` 的两份 APK、定向格式和 12 项运行时授权测试通过。`b3-e2e-h1-warm-green` 由一轮 Windows 及两轮 Android 进程验证正式加入在已使用网页和 HTTP 的 Android 进程内应用会话，受保护请求由 401 变为 200，主题、同名 `/local` 和书架项目保留，重复同步不增加远端会话写入。已声明本机保留键的唯一验收契约是签名回环源。`b3-e2e-h1-b3-cold-regression` 同版本复验原 B3 Windows 与 Android 五阶段。两组核对签名、安装摘要及设备退出。显式热应用、撤销及停用竞态仍待验证。

H1 显式冲突热应用证据（2026-11-20）：`b3-e2e-h1-conflict-red` 在受信 Android 源已使用网页及 HTTP、保留本机 Bob 并显示冲突后，复现面板选择 Windows 的 Alice 仍返回 `NEEDS_RESTART`。`h1-b3-conflict-green-apks2` 的两份 APK、定向格式及运行时与双向交换 JVM 测试通过。首次双端运行在 ADB 转发前退出，原 APK 在 `b3-e2e-h1-conflict-green-retry` 两进程复验通过，选择前 Bob 保留，选择后不重启即可访问 Alice，主题与同名 `/local` 保留，Windows 无额外授权写入。`b3-e2e-h1-conflict-cold-regression` 同版本复验 Windows 冲突选择和 Android 五阶段冷路径。成功组核对签名、安装摘要及设备退出。

H1 远端热撤销证据（2026-11-20）：共享 ADB 在 `b3-e2e-h1-revoke-red` 进入应用前断开。`b3-e2e-h1-revoke-red-private` 用本任务专属 ADB 服务跑到真实用例，Windows 撤销成功后，已使用网页和 HTTP 的 Android 返回 `NEEDS_RESTART`。`h1-b3-revoke-green-apks2` 的两份 APK 及定向格式通过。`b3-e2e-h1-revoke-green` 通过同进程撤销，`b3-e2e-h1-revoke-restart-green` 使用新增测试 APK 再验证同进程清除及重启后 401，主题和 `/local` 保留，旧默认仓根路径 Cookie 已清除，Windows 未收到回传写入。`h1-activation-revoke-requires-absence-proof` 复验缺少受管组时没有对应撤销记录则保留旧仓。成功组核对签名、安装摘要、模拟器及独立 ADB 退出。

H1 离线热恢复证据（2026-11-20）：`b3-e2e-h1-offline-red` 第一进程以正式加入流程持久保存收件箱和备用仓，移除 Git 转发后，第二个已使用网页和 HTTP 的进程复现本地恢复仍返回 `NEEDS_RESTART`。`h1-b3-offline-green-apks` 的两份 APK、定向格式及运行时授权测试通过。`b3-e2e-h1-offline-green` 同样切断 Git 转发并保留站点连接，Android 在运行中的进程从本机收件箱应用会话，受保护请求为 200，主题与同名 `/local` 保留，Windows 无额外会话写入。`b3-e2e-h1-offline-cold-regression` 复验原有冷收件箱与停用授权后的普通书架同步。两组均核对签名、安装摘要、模拟器和独立 ADB 退出。

H1 停用竞态与收口证据（2026-11-20）：`b3-e2e-h1-opt-out-red` 在旧任务持久标记备用仓并等待原生写入时提交真实停用设置，复现活动路由保持原样但备用仓出现待传入 Cookie。`h1-b3-opt-out-green-apks` 的两份 APK、定向格式及 23 项运行时与双向交换 JVM 测试通过。`b3-e2e-h1-opt-out-green` 证明停用后备用仓及其 `/local` 均为空，应用继续用原路由，Windows 未收到额外会话写入。`b3-e2e-h1-opt-out-warm-regression` 同版本复验正常热接收和 200。两组核验签名与安装摘要，模拟器和本次专属 ADB 均已退出。H1 勾选范围是 API 36、WebView 133.0.6943.137、WebKit 1.12.1 的签名回环组与上述恢复测试。H2 调度、真实站点、设备绑定及各平台体验仍由对应项验收。

H2 会话重试证据（2026-11-20）：`h2-session-retry-red` 通过真实图源 HTTP 登录和两个故障的 Git 发布轮次，复现同一材料产生两个待发 ID。`h2-session-retry-green` 验证两次失败期间始终使用同一 ID 和密文，第三轮成功后只剩该远端记录，旧撤销重试用例继续通过。定向双向交换 12 项与格式通过。自动调度与重启去重仍待验。

H2 发送端去重证据（2026-11-20）：`h2-publisher-reassembly-red` 用实际发布的会话与同一 SQLDelight 数据库重新装配生产交换端口，复现原会话重复提交。`h2-publisher-reassembly-green` 验证远端 Git 提交和活动头保持原值，13 项定向交换全部通过。`h2-publisher-reassembly-green2` 修正测试导入顺序后的定向格式通过，沿用同一行为验证结果。应用进程重启仍由双端自动链路验收。

H2 待发会话合并证据（2026-11-20）：`h2-scope-supersede-red2` 在 Alice 尚未发布时通过同一站点登为 Bob，第二次 Git 失败后复现两条同 scope 会话仍待发。`h2-scope-supersede-green` 验证旧普通会话在同一事务退出待发队列，Bob 发布后是唯一远端活动记录且保留指向旧记录的因果边。定向交换、SQLDelight 存储及格式通过，撤销保留和独立重试继续通过。

H2 发件箱恢复证据（2026-11-20）：`h2-auth-resume-red` 在图源 HTTP 登录后注入 Git 发布 500，普通书架任务成功结束，恢复入口漏掉唯一待发会话。`h2-auth-resume-green` 证明关闭授权后通过恢复入口或直接触发恢复均产生零 Git 请求，重新授权后发布原持久 ID。定向交换、授权和用户暂停回归共 28 项，格式通过。平台自动唤醒仍待验证。

H2 调度恢复证据（2026-11-20）：`h2-auth-scheduled-red` 复现有授权待发记录时恢复调度误判无工作。`h2-auth-scheduled-platform-green` 通过 32 项共享运行时、协调器、Windows 调度器和 Android Worker 定向测试。`h2-auth-scheduled-apks2` 的宿主、测试 APK 及定向格式通过。`b3-e2e-h2-scheduled-windows-warm-android` 在同一密码仓库注入一次 Git 发布 500，Windows 后续由生产调度器自动执行恢复并提交原会话，Android 在真实网页和受管 HTTP 已使用的原进程中收到，同站保护请求返回 200。核对两份 APK 安装摘要、签名、模拟器及专属 ADB 退出。Android Worker 已通过定向测试，原生双端的本机变更触发和离线调度仍待验。

H2 Windows 本机变更证据（2026-11-20）：`h2-dirty-windows-red` 复现签名图源通过受管 HTTP 登入后没有自动发布。`h2-dirty-windows-green2` 验证连写同一范围只发布一条会话与索引，相邻 Cookie 产生零 Git 请求，停用保留本机账号且待执行唤醒产生零 Git 请求。`h2-dirty-snapshot-red` 和 `h2-dirty-snapshot-green` 复现并修复首次 Git 快照返回 500 时本机变化丢失，按退避自动恢复同一阶段。`h2-dirty-auth-epoch-red` 在连接繁忙时切换停用并重开，复现旧事件取得新权限并多写一条会话。`h2-dirty-auth-epoch-green` 证明旧事件不再写入，同时本机更新的账号保持。`h2-dirty-windows-focused` 的 HTTP Cookie、双向交换、连接切换及 Windows 调度行为共 45 项通过，`h2-dirty-auth-epoch-format` 定向复验授权竞态和格式通过。

H2 Android 本机变更证据（2026-11-20）：`b3-e2e-h2-dirty-android-red` 实际 HTTP 登入 Bob 并得到保护请求 200，未唤醒恢复。`b3-e2e-h2-dirty-android-worker2` 证明受管写入自动入队，经隔离宿主唤醒对应 WorkManager 系统任务后，真实 Worker 发布 Bob，Windows 验证同一 Git 仓库的新记录。`b3-e2e-h2-dirty-android-browser-red` 实际网页写入 Bob，关闭网页无本机信号。`b3-e2e-h2-dirty-android-browser-foreground` 证明归还网页自动入队，生产前台恢复入口消费并发布。`b3-e2e-h2-dirty-android-stale-browser-red` 和同名 `green` 复现并修复网页打开期间关闭再重开授权会导致旧网页触发新唤醒，修复后本机账号仍为 Bob，远端保留原记录。`h2-android-worker-successor-red` 复现运行中的恢复 Worker 发出网络失败后无法追加后继。`h2-dirty-android-stale-browser-green-apks2` 验证后继进入 WorkManager 等待队列、13 项定向及格式通过。

H2 Android 自然联网恢复（2026-11-20）：`b3-e2e-h2-natural-network-explicit-rejoin` 在 API 36 隔离 AVD 与真实 Windows WebView2 上通过。两端先经原生网页及受管 HTTP 使用同一图源。Android 确认无默认网络后由受管 HTTP 保存本机 Bob 会话，同一恢复任务保持 `ENQUEUED`、尝试次数为 0。恢复 Wi‑Fi 后，系统验证新默认网络，原任务完成为 `SUCCEEDED`，同进程的 `RECOVERY` 完成状态为成功。此路径由网络约束自然唤醒，宿主只操作隔离 AVD 的 Wi‑Fi。Windows 侧从同一加密 Git 仓库读到 Android 账号，同时验证 Windows 更新的本机会话保留到明确选择冲突结果。两项 Android 阶段、一个 Windows 原生用例、APK 签名及安装字节核对通过，模拟器与私有 ADB 正常收尾。

复现时先用正常 B3 路径完成网页和受管 HTTP，再在隔离 AVD 配置本机 HTTP 204 网络验证探针。实验使用 `-feature -WiFiPacketStream` 和模拟器的 `10.0.2.2` 主机回环别名，关闭该 AVD 的移动数据，并将 HTTP-only 验证设置限定到该次模拟器。收到 `Awaiting validated Wi-Fi` 后重连已确认的 `AndroidWifi`，收到 `Awaiting Wi-Fi disconnect` 后关闭 Wi‑Fi，等测试记录同一任务仍排队后，通过 `svc wifi enable` 和 `cmd wifi connect-network AndroidWifi open` 重连。需核对断网时无默认网络、重连前后默认网络 ID 变化，以及本机探针两次收到请求并返回 204。前四次双端尝试停在不同的等待点，第四次明确记录仅重新启用 Wi‑Fi 后没有形成默认网络。最终使用显式重连，产品网络配置未改动。[模拟器网络地址规则](https://developer.android.com/studio/run/emulator-networking-address)

同一候选的 `b3-e2e-h2-dirty-android-browser-final` 与 `b3-e2e-h2-dirty-android-http-final` 复验正向网页返回和受管 HTTP。两组均核对 APK 安装摘要、签名及模拟器与专属 ADB 退出；Windows 同仓核实 Android 发布的会话。

H2 发布截止证据（2026-11-20）：`h2-auth-egress-optout-red` 在待发记录已持久化、发布方仍等待 Git 快照时停用，原实现实际发送 blob、tree、commit、ref。`h2-auth-egress-between-writes-red` 在首个 blob 已发出时停用，复现其余三类仍发送。`h2-auth-egress-optout-green` 分别验证后续写请求为零、远端头保持、原待发记录仍在；双向交换、Git 通道、策略租约与账户 HTTP 门禁共 47 项定向及格式通过。

`b3-e2e-h2-auth-egress-native-regression` 在同一源码候选复验 Windows 自动发布、Android 暖进程网页登录与前台消费，核对签名、两份 APK 安装摘要及专属设备进程退出。

H2 Windows 原生网页证据（2026-11-20）：`h2-dirty-windows-browser-red` 在实际离屏 WebView2 写入并归还 Cookie 后，受管 HTTP 为 Alice 200，Git 没有自动发布。`h2-dirty-windows-browser-green` 原生用例通过，之后 `h2-dirty-windows-browser-stale` 复验归还前关闭再开启授权，本机登录保留且唤醒和 Git 写入均为零，定向格式通过。`b3-e2e-h2-windows-browser-bidirectional` 和 `b3-e2e-h2-windows-browser-newer-local` 使用真实 Windows WebView2、Android WebView 和受管 HTTP，同一签名图源和加密 Git 仓库。Android 收到 Windows Alice，随后真实网页登入 Bob 并经前台恢复发布。Windows 在同一进程的定期同步接收 Bob，保留先前已刷新为不同 SID 的本机 Alice，用户明确选择后才更新到 Bob，`/local` 同名 Cookie 保持。核对签名、安装摘要及独立设备进程退出。

`h2-windows-browser-regressions` 的 18 项定向测试及格式通过，覆盖原生归还期间并发受管 HTTP、终止的登录恢复、Cookie 提交和观察。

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

M 前置实测（2026-11-20）：已有 Mac 恢复连接，运行 macOS 14.8.4 x86_64 与 Xcode SDK 15.2。隔离探针用两个 WebKit UUID 存储完成直连／HTTP CONNECT、同名 Cookie 按域和路径发送、WebKit 枚举后替换 Cookie 的 HTTPS 请求，以及关闭后有界清理。确认初始请求头会随重定向跨 origin，而子资源与 XHR 没有继承它。公开 Cookie 枚举不足以判断分区材料。实施时先覆盖这些失败边界，再接入 Mihon 受管 HTTP 和项目原生验收入口。[设计与实测约束](../architecture/source-browser-and-session-sync.md#62-macos)

M 产品红测（2026-11-20）：`mac-source-browser-login-aqua-red` 通过 LaunchServices 进入同一 Mac 的图形会话，执行一项 `MacSourceBrowserNativeTest`。本机受保护请求的初始响应为 401，调用生产浏览器控制器时返回 `Source browser unavailable`，尚未导航到登录页。此前 SSH 直接启动的 25 秒超时对应 AWT 无法访问 WindowServer，单独保留该环境失败。[窗口测试启动经验](../automation/MACOS_ACCEPTANCE.md#ssh-下的-jvm-窗口定向测试)

M 首条产品绿测（2026-11-20）：`mac-source-browser-native-aqua-local` 在同一 Mac 的图形会话通过一项 `MacSourceBrowserNativeTest`。WKWebView 通过回环 CONNECT 登录并发出带 HttpOnly Cookie 的校验请求，受管 HTTP 在打开前和网页登录后均为 401，归还后为 200，窗口会话已关闭。测试限定 Strict 的非 Secure Cookie，并使用独立测试动态库及 `.local` 夹具 CA。仍须验收其他受支持 Cookie、应用包启动、真实窗口操作、清除与重开、失效请求不重试和同仓交换。

M 预览构建（2026-11-20）：干净快照 `f8763c8ac11f58fb336d5d696e0200cb8a315b4e` 用项目 `preview` 入口生成 macOS x86_64 `0.11.24.10.f8763c8`（ID `20261120T032046Z-7803`），清单记录构建 PASS，运行与原生交互为 NOT_RUN。应用内 `libmihon-source-browser.dylib` 的 Mach-O UUID、代码段和导出符号与生产资源一致，不含夹具信任入口。包内动态库的 ad-hoc 签名通过单文件校验，整份预览应用未签名。包内启动、真实窗口行为和跨端交换仍待验收。

M 预览启动（2026-11-20）：同一 `0.11.24.10.f8763c8` 通过 LaunchServices 从新 Test Mode 配置运行。验收绑定实际包路径、应用 PID 与回环端口，健康检查与 `/test/source-browser/state` 均通过，仅对该实例发出一次正常关停，应用和启动包装器均退出。同版隔离副本使用独立探针入口，从包内 JRE 加载正式动态库，创建并关闭 WebKit 宿主。实际应用的图源窗口入口、前台输入和跨端交换仍待验证。

M 取消与清除（2026-11-20）：`mac-source-browser-native-clear-red` 确认取消与正常归还已可用，确认清除仍尝试打开 Windows 宿主并失败。Mac 清除改用独立、无页面的 WebKit Cookie 存储。`mac-source-browser-native-clear-final` 真机测试确认取消的登录未进入受管 HTTP，归还后的会话可重新投影，确认清除后网页与受管 HTTP 均返回 401，另一域的受管 Cookie 保留。同期 `mac-browser-clear-windows-regression2` 的 Windows 两项原生清除回归和定向格式检查通过。上述预览版本仍对应清除修复前的源码。

M 包内 HTTP 路由对照（2026-11-20）：从同一预览的隔离副本经 LaunchServices 启动探针，使用包内 JRE 和同 SHA-256 的正式动态库。显式配置回环 CONNECT 代理后，`127.0.0.1` HTTP 文档、样式和 XHR 全部携带指定 UA 到达源站，代理无请求，WebKit 完成导航。将地址替换为仅夹具代理知道映射的 `.local` HTTP 目标，八秒观察期内导航未完成，代理和源站均无请求，两个宿主均正常退出。现有回环 Test Mode 站点可检查页面加载。代理等价仍需独立验收，继续保留 HTTPS CONNECT 已验证范围。原始探针结果与代理、源站日志位于 `.gradle-coordinator/mac-source-wk-probe/`。真实应用图源入口及前台操作仍待验证。

M 同仓 HTTP 交换（2026-11-20）：`b3-mac-cold-cross-2` 用干净快照 `daad637645` 在 macOS 14.8.4 x86_64 运行原 B3 Desktop 定向测试。Windows 上的 API 36 隔离模拟器经仅绑定回环的 SSH 转发访问同一加密 Git 夹具和已签名图源。Mac 一项及 Android 五个阶段通过。Android 冷恢复 Mac 会话，停用授权时保留本机变更且不发布，重新授权后向同一仓发布；Mac 保留本机会话直到明确选择冲突，再发布撤销，Android 冷恢复后受保护请求返回 401。已核对两份 APK 实际安装摘要、签名、模拟器退出、专用 ADB 和转发端口关闭。证据见 `.gradle-coordinator/b3-e2e-mac-cold-cross-2/`。该组从 Mac 受管 HTTP 登录发起，预览内网页登录归还至同仓的完整路径仍待验。

M 预览图源入口（2026-11-20）：含 macOS 清除修复的干净快照 `daad637645` 生成预览 `0.11.24.10.daad637`（ID `20261120T040518Z-9234`）。使用统一验收入口的 LaunchServices、身份和会话保护，Test Mode 只准备回环夹具并定位浏览页。实际鼠标进入图源、点登录、点“网页内容”、在已聚焦的 WKWebView 表单提交并点“返回应用”。结果为一次目录 401、一次网页登录和一次恢复的目录 200，原目录显示一部作品，浏览器与 HTTP 的 UA 均匹配。受管目录请求经夹具 HTTP 代理，网页走回环；代理等价另验。应用、包装器、电源辅助进程及测试端口均退出。证据见 `.gradle-coordinator/mac-source-wk-probe/source-entry-web-ax.json`、同名 `.controls.json` 和预览清单。

M 预览取消与清除（2026-11-20）：同一预览用新配置执行 `source-entry-lifecycle-verified`。原生提交表单后取消，目录无重试且原请求身份保持。再次登录归还触发一次成功重试。普通网页归还和确认清除均无额外目录请求。确认后宿主关闭，重开的网页收到请求，再从浏览页进入该源时新目录请求返回 401，恢复操作为 `OPEN_LOGIN`。浏览器及受管 HTTP 的 UA 均匹配，应用与辅助进程正常退出。最终目录计数为两次 401、一次 200。原始报告和控件观测见 `.gradle-coordinator/mac-source-wk-probe/source-entry-lifecycle-verified.json` 与同名 `.controls.json`。详情入口、失效请求及网页登录后同仓发布仍待验。

M 详情入口与离开图源（2026-11-20）：同一预览的 `source-entry-detail` 通过实际作品列表打开详情，原生点“在 WebView 中打开”。站点计数结合代理响应证实网页带投影 Cookie 请求受保护的作品地址并返回 200，回到详情后目录请求仍为原先的 401 和一次成功重试。`source-entry-leave` 在真实网页登录表单提交后，经 Test Mode 导航离开图源，原图源观测端卸载，浏览器随之关闭，目录计数保持原来的单次 401。两组应用、启动包装器和电源辅助进程均正常退出。同页切换代次的前台对照未建立新代次，因此新的请求代次生效后再归还、网页登录后同仓发布仍待验。原始报告及控件观测在 `.gradle-coordinator/mac-source-wk-probe/`。

M 到期精度与原生网页同仓交换（2026-11-20）：`b3-mac-native-diagnosis` 在网页登录前复现原生 Cookie 投影失败并返回 `SnapshotIncomplete`。真机探针证实秒内余数为 731 毫秒的 Cookie 经 NSHTTPCookie 与 WebKit 后读回整秒。`scope-mac-expiry-red` 用固定毫秒值再次在首航前失败，`scope-mac-expiry-green` 验证整秒原生投影、普通及 Secure 种子的原始毫秒保全、取消、正常归还与清除重开。定向格式和只读独立审查完成。

`b3-mac-native-cross-2` 用上述四份候选源码及 `daad637645` 基线运行 Mac 图形会话的离屏原生用例。由真实 WKWebView 写入并发送签名回环源的 Cookie，归还前受管 HTTP 仍为 401 且 Git 未发布会话。归还后受管 HTTP 返回 200，调度器自动发布一组加密记录。Mac 一项与 Android API 36 模拟器五阶段通过，覆盖冷恢复、停用期间不发布、反向发布、冲突选择及撤销后的 401。核对两份 APK 签名与安装摘要、四份候选源码摘要、Mac 包装器及独立 ADB、模拟器和转发端口退出。证据见 `.gradle-coordinator/b3-e2e-mac-native-cross-2/` 和 `.gradle-coordinator/mac-source-wk-probe/`。当前已验预览包早于精度修复，包内同仓与同页新请求代次仍待验。

M 包内到期精度对照（2026-11-20）：用干净快照 `5f070be6bc` 构建预览 `0.11.24.10.5f070be`（ID `20261120T045633Z-13014`），清单的源码完整性和构建均通过。对照与候选分别使用全新配置。固定回环代理仅在首个目录 401 响应中附加 Lax 的虚构 `Max-Age` Cookie，隔离配置读回的到期值含毫秒。旧预览 `0.11.24.10.daad637` 的真实登录入口提示浏览器不可用，登录页请求为零。新预览用实际鼠标完成登录、取消、重新登录归还、普通返回、确认清除和重开。登录归还后持久 Cookie 的到期毫秒值和其它属性完全一致，确认清除后该 Cookie 消失，新的受管目录请求返回 401。旧包和新包均执行精确关停，包装器、辅助进程与测试端口均退出。报告 `source-expiry-preview-before.json`、`source-expiry-preview-after.json`、对应控件记录及清单位于 `.gradle-coordinator/mac-source-wk-probe/`。本对照的网页走回环，跨端发布与同页代次另验。

M 同页新代次（2026-11-20）：`scope-mac-stale-recovery-final` 在 Mac 图形会话运行离屏原生宿主、实际查询协调器和登录票据。网页登录期间发出的新搜索以新的代次返回 401。随后归还成功，新代次状态保持同一对象，站点请求计数未变化；显式提交下一次搜索才使用归还的 Cookie 并返回 200。原精度、取消及清除断言也通过，定向格式通过，应用包装器已退出。首轮仅因把夹具的空列表误断言为有内容而失败，两个报告分别为 `.gradle-coordinator/mac-source-wk-probe/mac-native-stale-first.xml` 和 `mac-native-stale-final.xml`。前台对照期间主窗口保有登录对话框，未取得同页代次替换证据。

M 包内同页新代次（2026-11-20）：`source-fixture-reload-red` 在真实 HTTP 服务复现同页测试入口缺失，旧包返回 404。引入固定夹具重载后，`source-fixture-reload-green` 的 8 项定向测试通过，包括同一代次的两个并发调用只产生一次新请求、旧代次和关闭端口零请求。用干净提交 `aa0f8f6b93` 构建预览 `0.11.24.10.aa0f8f6`（ID `20261120T060212Z-16018`），清单的源码完整性及构建均通过。全新配置中用原生鼠标打开图源登录并提交固定表单。网页尚打开时，固定 Test Mode 路由通过同一页面协调器将原第 1 代目录替换为第 2 代并收到 401。原生归还关闭网页，第 2 代请求身份不变，目录保持两次 401、零次 200。随后显式重载的第 3 代才使用归还的 Cookie，目录新增一次 200，网页及 HTTP 的 UA 均匹配。实例、包装器、辅助进程及测试端口均已释放。报告 `source-stale-reload-preview.json`、控件记录和候选清单位于 `.gradle-coordinator/mac-source-wk-probe/`。请求替换经 Test Mode 发起，打开、表单提交和归还使用原生鼠标。

M 包内原生后退（2026-11-20）：`source-history-preview` 在 `0.11.24.10.5f070be` 的全新配置完成实际图源登录与表单跳转。原生鼠标第一次点击宿主“后退”，网页窗口保留，目录计数仍为一次 401、零次 200。第二次点击后窗口关闭，原目录恢复一项结果，计数为一次 401、一次 200。LaunchServices 实例、包装器、辅助进程和回环测试端口均已退出。报告与控件记录位于 `.gradle-coordinator/mac-source-wk-probe/source-history-preview.json` 和同名 `.controls.json`。本次使用同源表单跳转验证工具栏，键盘后退与跨源历史另验。

M 包内键盘后退（2026-11-20）。在 macOS 14.8.4 x86_64 的预览 `0.11.24.10.5f070be` 中，网页区取得焦点后，第一次原生 Option+← 回到表单，第二次停在原窗口，目录共一次 401、零次 200。AppKit 现将焦点在当前网页子树内的 Option+← 交给现有会话，按实际历史后退或归还。首次修复包观察到第二次按下即触发目录 200。另一次复验捕获 AppKit 在辅助功能查询中等待 AWT，AWT 同时卡在原生挂载等待 AppKit。精确确认隔离进程后发送 TERM 收尾。修复后 AWT 只读取几何，完整 JAWT surface 操作和 AppKit 挂载交由后台线程发起。

最终预览 `20261120T100317Z-19859` 基于 `3ac32598ab` 与两处产品文件差异，清单记录 `dirty=true` 及产品输入摘要。两份新配置经统一入口执行相同的网页焦点和键盘场景。第一次按键回到原表单并保留两窗口，目录各一次 401、零次 200。等表单与窗口稳定后第二次按键，一次归还、一次目录 200，观察到一部作品，两个 UA 均匹配。两轮实例、包装器和辅助进程均正常退出，相关端口全部释放。Kotlin 定向格式和独立审查通过。证据见 `.gradle-coordinator/mac-source-wk-probe/` 的 `source-keyboard-back.json`、`source-keyboard-back-verified.sample.txt`、`source-keyboard-back-verified.threads.txt`、`source-keyboard-back-final.json`、`source-keyboard-back-repeat.json` 及预览清单。测试使用进程定向原生事件和回环夹具。连续快速按键、跨源历史与代理一致性另验。

M 包内连续键盘后退（2026-11-20）。Mac 恢复连接后复用 `20261120T100317Z-19859`，重新核对应用包树摘要，用新配置经统一入口进入本地图源登录。原生表单提交后，逐事件核对目标窗口并连续发送两次 Option+←，两次按下间隔 321.362 ms，期间未等待网页稳定。第二次按下后已回到主窗口，输入保护因网页失焦停止发送最后一次抬键。目录只有初始一次 401 和归还后一次 200，恢复一项作品，两个 UA 均匹配。应用、包装器和辅助进程已退出，两个测试端口均释放。报告见 `.gradle-coordinator/mac-source-wk-probe/source-keyboard-back-pair.json` 及同名 `.controls.json`。这组只覆盖该间隔及同源历史，更短间隔、跨源历史及代理出口一致性仍待验。

M 包内网络模式边界（2026-11-20）：同一预览用两份全新配置分别验证默认“跟随系统”与显式“直连”，读回隔离偏好分别为 `SYSTEM`、`DIRECT`。两组受管 HTTP 都以预期 UA 向回环目录发出一次请求并收到 401。原生点击登录后，界面均显示当前网络设置不可用于网页。两组站点页请求、登录及目录重试计数均为零，应用、包装器、辅助进程及端口正常退出。此 Mac 的系统配置同时有 HTTP、HTTPS、SOCKS 和绕过项，不能用单个无绕过的 CONNECT 端点表达。此轮未修改系统设置。证据见 `.gradle-coordinator/mac-source-wk-probe/source-system-preview.json`、`source-direct-preview.json` 及各自的控件报告。显式 CONNECT 的通过范围见上述 HTTPS 定向测试。

M 包内代理拒绝对照（2026-11-20）：在 macOS 14.8.4 x86_64 使用 `0.11.24.10.5f070be` 的隔离配置，受管目录经显式代理到达回环源站并收到 401。随后代理对夹具登录 URL 返回 503，控制请求核实该状态。原生点击登录并聚焦网页区后仍出现夹具表单，源站收到一次带预期 UA 的网页请求，代理没有收到本次网页请求。取消后目录仍仅一次 401，零登录提交。首轮未聚焦网页区，无法观察表单，已保留该轮结果。第二轮补齐表单观测，两轮应用、包装器和端口均已退出或释放。报告位于 `.gradle-coordinator/mac-source-wk-probe/` 的 `source-proxy-denied.json` 和 `source-proxy-denied-focused.json` 及对应控件记录。显式代理配置下的出口一致性还缺这条回环 HTTP 路径。

M 代理拒绝的协议对照（2026-11-20）：同一 Mac 上，从 `0.11.24.10.5f070be` 的隔离副本经 LaunchServices 启动探针，复用候选的 JRE 和正式 WebKit 桥。代理一律拒绝。直接请求回环 IP 的 HTTP 到达源站并完成加载，HTTPS 则有六次 TLS 握手直达源站，代理在两组均无请求。以独立 `.local` 名称请求 HTTPS 时，代理收到两次 CONNECT，源站零连接。TLS 监听器只记录握手起始，未建立受信会话。三个原生宿主均关闭，独立实例已退出。结果见 `.gradle-coordinator/mac-source-wk-probe/mac-route-denial-matrix.json`。按 scheme 拒绝 HTTP 无法修复这条回环出口差异。

M 原生策略反例（2026-11-20）：同一台 macOS 14.8.4 x86_64 的独立 WKWebView 探针，经 LaunchServices 分批执行 8 和 12 个单次场景。对固定回环端口启用内容规则后，HTTP 首航、重定向、图片、Fetch 和 WebSocket 均未发送相应请求。补测连接计数时，HTTP 首航仍接受一次 TCP 连接，HTTPS 首航仍收到三次 TLS 起始。叠加导航 delegate 取消后，两项连接计数未变。控制页面的 HTTPS 预连接在无规则、有规则和叠加 delegate 三组均收到三次 TLS 起始。HTTPS 重定向对照中，无规则组三次 TLS，另外两组零连接。该探针仅验证 OS WebKit API，使用默认路由及两个隔离回环监听器，未启用应用代理，也未建立受信 TLS。所有探针已退出。证据见 `.gradle-coordinator/mac-source-wk-probe/content-rule-requests.json` 与 `content-rule-connections.json`。内容规则和导航代理无法保证连接出口一致性，产品修改仍需可在连接前约束路由的边界。

M 显式代理域匹配对照（2026-11-20）。同一台 macOS 14.8.4 x86_64 经 LaunchServices 运行独立 WKWebView 探针。比较默认 CONNECT 与优先配置明确匹配 `127.0.0.1`、`localhost` 及夹具域名的 CONNECT，两个配置均禁用代理失败回退。8 组对照中，两种模式的回环 IP HTTP 均直接到达源站，回环 IP 和 `localhost` 的 HTTPS 均有 TLS 起始直达源站，代理在这六组均无请求。两组夹具域名 HTTPS 均走拒绝请求的 CONNECT 代理，源站零连接。证据见 `.gradle-coordinator/mac-source-wk-probe/domain-match.json`。这次只比较首航，未建立受信 TLS，探针已全部退出。增加明确的域匹配未给当前 OS 提供所需的出口保证，M 的代理验收仍保持开放。

M 代理传输与 URLSession 对照（2026-11-20）。macOS 14.8.4 x86_64 上经 LaunchServices 启动两个独立后台探针。WKWebView 的 HTTP CONNECT 和 SOCKSv5 均禁用失败回退。每种传输依次验证 IPv4 回环 HTTP、IPv4 回环 HTTPS、IPv6 `[::1]` HTTPS、`localhost` HTTPS 及夹具域名 HTTPS。前四项代理均零连接，HTTP 请求或 TLS 起始直接到达回环源站。夹具域名 HTTPS 的精确目标均到达拒绝代理，源站零连接。直接用独立的临时 URLSession 配置 CONNECT 复现同样五个结果。额外的夹具域名 HTTP 在三秒观测窗内仍为 pending，两侧都未收到连接，不判断其出口。回环源站只收本组流量，两种代理只拒绝且不转发，全部探针已退出。报告见 `.gradle-coordinator/mac-source-wk-probe/proxy-transport.json` 与 `proxy-urlsession.json`。这次增加了 IPv6 边界并排除更换 SOCKSv5 传输作为修复。直接 URLSession 也能复现现象，后续方案须在首个 TCP/TLS 连接前约束实际出口。产品代理验收保持开放。

M CFNetwork 选择对照（2026-11-20）。Mac 重新上线后在同一 macOS 14.8.4 x86_64 经 LaunchServices 后台运行 10 组独立 URLSession 场景。比较禁用失败回退的 CONNECT 配置和明确启用 HTTP/HTTPS、清空例外列表、禁用简单主机名排除和自动代理的 `connectionProxyDictionary`。两种配置下 IPv4 回环 HTTP 各直接到达源站一次，IPv4 回环 HTTPS、IPv6 `[::1]` HTTPS、`localhost` HTTPS 各有三次 TLS 起始直达源站，代理共零连接。命名 HTTPS 在两种配置下均向代理发出精确目标的 CONNECT，源站零连接。对同一合成字典，`CFNetworkCopyProxiesForURL` 对回环返回 `kCFProxyTypeNone`，对照域名返回 `kCFProxyTypeHTTPS`。探针全部退出，报告在 `.gradle-coordinator/mac-source-wk-probe/cfnetwork-routing/results.json`。旧配置路径也存在同一出口差异，不能作为 WKWebView 的严格代理实现。该实验没有运行 Mihon 候选包，M 的产品代理验收仍待完成。

M Chromium 首航对照（2026-11-20）。同一 Mac 使用已安装的 Google Chrome `150.0.7871.125`，LaunchServices 后台包装器以独立临时配置运行 10 组 headless 场景。使用默认代理例外时，IPv4 回环 HTTP 和 HTTPS 及 `localhost` HTTPS 的代理目标数均为零，源站分别接受 3、14、14 次 TCP。IPv6 回环对照两侧均未收到连接，保留未判定。加入 `--proxy-bypass-list=<-loopback>` 后，IPv4 回环 HTTP、IPv4 和 IPv6 回环 HTTPS、`localhost` HTTPS、命名 HTTPS 均到达拒绝代理，目标次数为 1、7、7、7、7，五组源站均零 TCP。仅用拒绝代理和本地监听器。两次等待页面输出的尝试超时，最终改为在有界时间内观测监听器，启动和退出均已核对，全部探针已退出。报告见 `.gradle-coordinator/mac-source-wk-probe/cfnetwork-routing/chrome-results.json`。结果支持单独评估 Chromium 嵌入路线的出口控制，JCEF 装载、重定向、子资源、Cookie 保真和包体成本仍待验证。[Chromium 回环代理规则](https://chromium.googlesource.com/chromium/src/+/main/net/docs/proxy.md#implicit-bypass-rules)

M 独立 JCEF 嵌入探针（2026-11-20）。Mac 恢复连接后，在 macOS 14.8.4 Intel、Homebrew JDK 21.0.10 上经 LaunchServices 启动 AWT 宿主。Maven Central 的 Intel 原生 JAR 为 153,880,493 字节，上传后摘要与发布值一致。嵌入内核实际报告 CEF 152.0.6。默认回环例外时，IPv4 回环 HTTP、HTTPS 和 `localhost` HTTPS 直接到达源站，分别为 3、14、8 次 TCP。IPv6 回环两侧均无连接，保留未判定。命名 HTTPS 经拒绝代理 7 次。启用 `--proxy-bypass-list=<-loopback>` 后，五个目标按上述 Chrome 对照的顺序到达拒绝代理 1、6、6、6、6 次，源站零 TCP。

两组宿主均在关闭时出现 `SIGILL`。补齐 JCEF API 声明的依赖并显式等待实际浏览器关闭回调后，严格代理复验仍有五个目标到达代理、源站零 TCP。宿主在 `CefApp.N_Shutdown` 经原生 `Context::Destroy` 进入 AppKit 时再次崩溃。各探针 PID 与监听器均已退出。原始记录在 `.gradle-coordinator/mac-jcef-proxy/first/` 和 `sequenced/`。探针只验证隔离 JVM 中的浏览器级首航选路及关闭边界。正常退出、产品包与请求上下文隔离、子资源和 Cookie 仍待验证，未引入 JCEF 产品依赖。[JCEF Maven](https://github.com/jcefmaven/jcefmaven#how-to-use)

M 包内网页到 Android 冷接收（2026-11-20）：用 `aa0f8f6b93` 及仅存在于隔离工作树的合成接线构建 `20261120T061336Z-16660`，清单记录 `dirty=true` 及源码摘要。接线仅用于独立 Test Mode 配置，沿用生产签名安装、Cookie 声明匹配、浏览器归还和同步调度。通过固定测试动作打开回环网页，原生鼠标提交并归还。归还前网页已确认虚构账号，受管请求仍为 401，Git 会话路径写入为零。归还后签名源受保护请求为 200，生产调度自动写入索引和一份加密会话。首轮 Android 停在书架前置断言。新仓补执行一次普通书架同步后，API 36 模拟器的热排队及冷启动恢复两项均通过，实际受保护请求验证接收身份，停用后本机改账号未新增远端会话写入，最终仍为两次授权路径写入和一份会话。两份 APK 签名与安装摘要匹配。Mac 应用、夹具、两套转发、专用 ADB 和模拟器均已退出。报告见 `.gradle-coordinator/mac-source-wk-probe/` 的 `mac-packaged-browser-ordinary.json`、打包清单、host XML，以及 `.gradle-coordinator/b3-e2e-mac-packaged-forward-2/`。包内反向接收、冲突和撤销另验。

M 包内同仓往返（2026-11-20）：同一个新 Git 夹具、一轮 Mac 和五个 Android 阶段。Mac 使用隔离验收包 `20261120T062357Z-17325`，清单固定 `aa0f8f6b93`、合成接线摘要及 `dirty=true`。原生鼠标提交网页并归还，固定 Test Mode 动作通过生产同步入口验证书架、冲突选择及撤销。归还前 Git 会话写入为零，归还后 Mac 自动发布一组，Android 先热排队再冷恢复。Android 停用同步后本机改账号，Mac 同步时收到书架变更且会话写入未增加。Android 重新启用后发布新账号。Mac 冲突选择前仍以原账号请求，选用远端后请求使用新账号，主题和同名不同路径的本机 Cookie 保留。Mac 发布撤销后两端均用受保护请求核实 401，Android 在另一进程冷恢复，最终授权路径累计写入 6 次、scope 树仍只有一项。两份 APK 签名及安装摘要一致，Mac 应用和包装器、夹具、模拟器、专用 ADB 和转发均已退出。证据见 `.gradle-coordinator/mac-source-wk-probe/` 的 `mac-packaged-browser-roundtrip.json`、清单和 `host-stopped-roundtrip.properties`，以及 `.gradle-coordinator/b3-e2e-mac-packaged-roundtrip-1/`。代理出口一致性和真实站点仍待验。

S1/S3 前置证据（2026-11-19）：旧计划以站点名称列样本。已核验历史发布 `b035310-3` 的 Komiic 1.6.11，包名 `eu.kanade.tachiyomi.extension.zh.komiic`，版本码 106011，APK SHA-256 `25e0ec8c24cf80fa8e906ef0ed238020cff3e3511eafc49c1c085bcd2ca8572e`，签名 SHA-256 `9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2`。同发布的 CCC 1.6.4 声明 SHA-256 为 `ff642ad6632d19bf33859d46ff55a9c3169110c9f93c986af18134153e4eec40`，下载页和资产 API 均返回 404，实物及签名仍待核验。[历史发布](https://github.com/keiyoushi/extensions/releases/tag/b035310-3)

- Komiic 插件在图片请求前检查 `komiic-access-token` 的到期时间，并可能调用 `/auth/refresh`。匿名 `accountQuery` 在 `/api/query` 返回 HTTP 200、`account=null` 和一条 GraphQL 错误。验收应检查账号 ID 并走真实图片请求。Cookie 完整组、属性、轮换及跨设备行为待核验。[固定源码](https://raw.githubusercontent.com/keiyoushi/extensions-source/b0353107338f4d7eb110a70f0c5ff83f83f75fba/src/zh/komiic/src/eu/kanade/tachiyomi/extension/zh/komiic/Komiic.kt) [公开网页脚本](https://komiic.com/assets/index-Qe6s1nt9.js)
- CCC 插件从 `https://www.creative-comic.tw` 读取 localStorage 的 `accessToken`，同时缓存令牌及其派生的页面解密参数。匿名访问 API 的 `/member` 返回 HTTP 401。网页用该接口的 `data.id` 识别账号，401 时会尝试使用自身 refresh 材料。验收应核对新令牌导入后的插件缓存失效、相邻键保留以及旧刷新材料是否能覆盖新账号。[固定源码](https://raw.githubusercontent.com/keiyoushi/extensions-source/b0353107338f4d7eb110a70f0c5ff83f83f75fba/src/zh/creativecomic/src/eu/kanade/tachiyomi/extension/zh/creativecomic/Creativecomic.kt) [公开网页脚本](https://www.creative-comic.tw/js/app.3733dbea.js)

S1 Windows 固定 APK 兼容及 Cookie 补验（2026-11-20）。历史发布记录列出 Komiic 1.6.11 JAR 的 SHA-256 `fd2a40d1e8f7e07411f9e3d2ff69248e2e38e22a1ca5258cadabba20550c9864`，该下载及仓库 JAR 路径本次均返回 404。已有同版 APK 为 59,263 字节，发布摘要及签名复核吻合。实际 AXML 的包名是 `eu.kanade.tachiyomi.extension.zh.komiic`，入口为 `keiyoushi.source.Generated`，原 DEX 内声明图源 ID `792932060924485302`。由生产 Desktop 安装链导入该明确指定的 APK，`s1-komiic-apk-check-installer` 复现共享入口被类名前缀拒绝。随后 `s1-komiic-signed-generated` 复现转换成功后读图拦截器触发 `VerifyError`。现仅对此签名固定件严格核对清单、入口归属与图源 ID，转换重算帧时使用归档内已知父类。仓库仍优先选择 JAR，路径未增加自动降级。

`s1-komiic-signed-apk-focused` 的 88 项定向用例及格式通过。实际 APK 安装拒绝错误签名、错误包名、空图源声明及错误图源 ID，正确安装后走原插件读图拦截器。回环 HTTPS 观察到新鲜 access Cookie 直接读图，临近到期时先向 `/auth/refresh` 发送匹配路径的夹具 Cookie，随后图片请求携带更新的 access Cookie。刷新返回 401 时未发图片请求。另用仅存在于归档的父类验证两个分支都能经过 JVM 验证并执行。真实站点返回的完整 Cookie 属性、Android 端读图、实际轮换和跨端交换仍待验。 [固定发布](https://github.com/keiyoushi/extensions/releases/expanded_assets/b035310-3)

S1 Android 固定 APK 读图补验（2026-11-20）。`s1-komiic-android-debug-guarded` 的定向格式、x86_64 Debug 主 APK 及测试 APK 构建通过。新 API 36 隔离模拟器通过生产私有扩展安装、签名信任、SourceManager 加载并确认原 `keiyoushi.source.Generated`。保留原 HTTPS URL、拦截器和 Android 系统 CookieJar，仅让指定域的套接字到回环 TLS，包括一次新鲜 access Cookie 直接读图、一次带 `/auth` 路径 Cookie 的刷新后读图，以及刷新返回 401 后零图片请求。刷新响应的新 access Cookie 已从 Android CookieJar 读回，401 后保持刷新前的值。提取的同一回环夹具也复跑了再漫画 1.6.2 原账号切换与重登用例，两项 ART 验证通过。核对主 APK 和测试 APK 的签名及实际安装摘要、原插件摘要、WebView `133.0.6943.137`、模拟器退出和专用 ADB 端口释放。证据见 `.gradle-coordinator/s1-komiic-art-run/`。本轮用合成 Cookie 和受控响应验证插件行为，真实站点返回的完整属性、轮换和双向交换仍待验。

S3 固定产物补查（2026-11-20）：官方发布资产 ID `723272881`、同版本 `b035310-0` 至 `b035310-2` 的对应下载路径均返回 404。固定发布索引指向的提交仅包含索引、图标和元数据。公开归档索引对精确下载 URL 及资产 API URL 均未返回快照。补齐实物后需按已记录的 APK SHA-256 核验字节及签名，再进行真实账号验证。[固定发布索引](https://raw.githubusercontent.com/keiyoushi/extensions/518bda2a9f996531aa4be8c9d63b1526bebd5083/release-assets.json)

本机留存的发布元数据只列出同一条 CCC 1.6.4 APK 记录，字节数为 65,011。已知下载目录、应用扩展目录和本项目夹具的固定版本文件名查找未命中。

S3 找到新发布的同版本配对产物（2026-11-20）：官方现用 gzip 压缩的 `index.pb`，其中 CCC 1.6.4 指向 `02402ef` 的 APK 和 JAR，两份均成功下载。APK 为 65,455 字节，SHA-256 `5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e`。JAR 为 154,776 字节，SHA-256 `076e6e8ad393ca675baa7b8a797e3dfcedb15e11db21fa3f20f87b889f2f1976`。两份均匹配发布资产摘要和既有仓库签名。新旧源提交中的 `Creativecomic.kt` SHA-256 均为 `8a32de597f1881822044ad9228512dfca376853df122f0a1b74e6b8251d0a5f2`。`s3-ccc-load-red` 复现夹具未登记，`s3-ccc-load-green` 由生产签名校验及加载器在禁止联网的隔离进程验证官方配对，构造预期图源 ID `8346821279138091413`。这组新发布二进制已固定到项目夹具。真实登录、材料更新与跨端应用仍待验。[现用索引说明](https://github.com/keiyoushi/extensions/blob/repo/README.md#usage) [签名发布](https://github.com/keiyoushi/extensions/releases/tag/02402ef)

S3 Desktop 目录路径补测（2026-11-20）：固定官方 JAR 通过生产扩展加载器和隔离偏好后，`s3-ccc-directory-red` 从原插件调用 `getPopularManga(1)`。实测在 Android 兼容类 `WebView.getSettings()` 抛出 `Desktop WebView engine unavailable`，未到达受管客户端。`s3-ccc-directory-boundary-final` 同时校验加载和目录失败边界，拒绝任何外发请求并断言客户端收到零次调用。固定源码和字节码显示，这段读取依赖离屏 WebView 在原 origin 上执行 JavaScript，插件还会缓存令牌结果（含空值）及派生的读图参数。S3 实现需要让原插件读取经身份校验的声明键，并在变更、清除及远端应用后使旧插件缓存失效。Android 原生 WebView、实际站点和双向同步另待验证。

S3 Windows 原生站点存储对照（2026-11-20）：`s3-windows-native-storage-verified` 在 WebView2 `157.0.4341.60` 的隐藏宿主和独立配置中通过两项定向测试。网页改写 `Storage.prototype.getItem` 后，普通页面脚本读到替代值，独立脚本上下文只读声明的 `accessToken` 得到浏览器保存值，传入相邻来源时返回空。原生替换在宿主重开后保留，精确删除保留同源另一键与相邻端口来源的值。离开声明来源后，原生直接读取旧来源失败。没有 Service Worker 时，宿主提供的同源空白文档让旧值重新可读，夹具服务器零请求。预先注册并确认 Service Worker 控制后，Worker 能接管空白文档导航并修改测试键；即使在导航前收到 `Network.setBypassServiceWorker` 成功回调也复现。零站点请求不足以证明文档由宿主提供。后续归还接线应先验证当前已确认的顶层文档、执行上下文身份与代次，再仅接收声明键；跨来源读取及无页面应用仍需独立验证。两项均为 Windows 本地合成夹具，留在测试 DLL。插件读取接线、原生写入补偿、实际站点及双向交换仍待验。[WebView2 脚本与 CDP 接口](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2?view=webview2-1.0.3856.49) [Chromium 隔离上下文](https://chromedevtools.github.io/devtools-protocol/tot/Page/#method-createIsolatedWorld)

S3 Windows 原生声明键读取（2026-11-20）：`s3-windows-capture-boundary-red` 通过真实 WebView2 调用生产原生桥，旧实现缺少声明键读取操作。新增可选 `sb_storage_abi=1` 和 Kotlin 宿主接口。正式 DLL 只对 CCC 的 HTTPS 来源读取 `accessToken`，仅在目标来源成功提交后启用 Runtime 观察。读取绑定顶层文档代次、精确来源、隔离世界 frame 及唯一执行上下文，区分值缺失与读取失败。`s3-windows-capture-final` 的 13 项站点存储、网页历史及既有原生测试通过，含相邻来源和同源 iframe 拒绝、SPA 跳转仍读取、文档换代后旧证明拒绝、明确缺失、租约失效及超限。`s3-windows-capture-legacy-2` 另用缺少该导出的旧 ABI 8 DLL 验证 Cookie 首航。独立审查先指出数字上下文 ID 的复用风险，改用系统唯一 ID 后复审通过。正式 DLL 已核对导出，测试命令仅出现在测试 DLL。当前只交付 Windows 原生读取边界，读取中 renderer 崩溃仍未做故障注入，浏览器归还事务、原扩展消费、真实账户与双向同步仍待验。 [Chromium Runtime 上下文协议](https://chromedevtools.github.io/devtools-protocol/tot/Runtime/#method-evaluate)

S3 共享整组应用前置（2026-11-20）。`s3-group-preimage-http-red` 用真实冲突选择、加密收件和受管 Cookie HTTP，复现旧适配器丢弃附加令牌却写入远端 Cookie，受保护请求由 Bob 改成 Alice。`s3-group-preimage-refresh-red` 复现采集返回的材料列表在本机代次检查期间被刷新，迟冻结会把新令牌当成旧前像。现在采集后立即冻结 Cookie、原始附加材料和操作代次，自动接收、显式采用及冷重试均沿用整组入口。默认适配器拒绝两端任一组含附加材料，远端部分写入被拒绝。`s3-group-preimage-final` 的 15 项定向测试及格式通过，覆盖 Cookie 路径、合成令牌刷新冲突、冷恢复和真实 Desktop DI。Android Release Kotlin 编译与独立审查均完成。本机发起跨设备撤销仍沿用原有的远端发布语义，后续 CCC 接线须验证平台原子清除和失败反馈。当前附加令牌由夹具提供，CCC 原生写入、实际站点与双向交换仍待验。

S3 Desktop 原插件消费（2026-11-20）。`s3-ccc-signed-install-red` 用官方 JAR 经真实验签安装和注册，仍在 `WebView.getSettings()` 失败且目录零请求。现由加载器以固定原档整 SHA 或无 manifest/签名条目的固定 Page 适配档中央目录内容，启用 CCC 专用读取。每个插件实例读取一次本配置加密存储快照，保留原目录与读图逻辑。`s3-ccc-signed-install-final` 中，原插件经物理回环 TLS 完成匿名和带合成令牌的目录请求。两次加载使用不同合成令牌，真实图片地址解析均以各自请求对应材料解出固定标记；普通宿主调用及已关闭旧实例均被拒绝，未额外发出 HTTP。另验证加入 manifest 的候选失去适配资格，常规安装和加载器回归通过。33 项定向测试、Kotlin 格式及独立审查通过。当前档案由合成安全存储记录驱动，浏览器归还写入、整组撤销和真实站点双向交换仍待验。

S3 Desktop 整组恢复门禁（2026-11-20）。`s3-material-settlement-red` 通过实际 Desktop DI 和回环 HTTP 复现附加材料结算失败后仍返回 Applied。现在 Cookie 主文件和恢复标记保留所需参与者，原生投影后按主文件提交结果确认新材料或补偿旧材料。结算缺失、失败或租约换代时受管 HTTP 继续拦截。重新打开同一配置，登记匹配参与者并重试成功后，首个受保护请求才带新 Cookie 到达源站。旧二进制读取缺少标记的格式 3 主文件时，真实 HTTP 抛出异常，源站零请求。定向格式、39 项测试及独立审查通过。证据见 `.gradle-coordinator/s3-material-settlement-verified.log` 和 `.gradle-coordinator/s3-material-legacy/legacy-http-result.txt`。本次使用可控的参与者测试回调，CCC 安全存储写入、插件换代和双端站点验证仍待接线。

S3 Desktop 旧插件拦截（2026-11-20）。`s3-ccc-retired-valid-request-red` 用已换代的原插件缓存客户端携带旧合成令牌请求回环 API，服务器额外收到一次真实 HTTP。增加实例复核后，固定签名插件替换且旧加载器关闭，缓存客户端零新增请求，新客户端请求及原读图地址解析通过。签名配对、15 项加载器回归、定向格式及独立审查通过。证据见 `.gradle-coordinator/s3-ccc-staging-lifecycle-verified.log`。在途请求准入与网页归还的插件换代顺序还须在同一次实际归还中验证。

S3 Desktop 生产配置恢复（2026-11-20）。`s3-ccc-stage-claim-red` 复现暂存失败仍提交 Cookie。`s3-ccc-profile-binding-red` 复现生产配置没有注册恢复参与者。`s3-ccc-request-drain-signed-red` 复现签名插件收到响应头时门禁已经报告排空。`s3-ccc-late-cookie-red` 中，MockWebServer 的旧请求先发出，整组 Cookie 提交后才返回 `Set-Cookie`，旧代码接受响应。现在取得提交权、写入 Cookie 标记后才暂存凭据，待应用期间拒绝影响会话作用域的迟到响应写入。CCC 客户端从准入起持有租约直到响应体结束，重启期间新的 CCC 请求仍被拒绝。生产配置重开后，注入未通过签名身份核对的候选，恢复保持待应用且回环服务零请求。恢复有效安装信息后，安全存储重复结算、新实例发布和旧实例关闭，随后新实例才到达源站。实际生产入口为配置恢复，测试用隔离环境、合成令牌和固定签名插件发起事务。原生网页的站点账户证明、配套材料准入、真实账号和双向交换仍待验。

`s3-ccc-profile-recovery-final` 与 `s3-ccc-request-gate-discovery` 合计覆盖 101 项不同的定向用例，全部通过。定向格式与独立审查通过。恢复以生产启动的单配置实例锁为前提。安装和卸载继续沿用原生命周期准入。批次横跨持久 Cookie、配置依赖、扩展生命周期和真实 HTTP，结算需要在同一门禁内保护这四处接线。

S3 Windows 网页归还准入（2026-11-20）。固定签名扩展经实际 Desktop 配置加载，原代码因插件拦截器形状与通用来源不同，拒绝内置网页网络上下文。另在隐藏 WebView2 宿主复现同源新文档读出相同测试值时，不能用值相等继续复用旧证明。现在仅识别已核对的固定拦截器变化，保留通用网络严格检查。原frame和文档代次跟随捕获证明，换代后拒绝旧证明。`/member` 在回环 HTTPS 夹具中验证服务端账户身份，额外复现 `503 + Retry-After: 0` 触发二次请求，并增加发送前的单次限制。生产网页归还入口调用上述准入，配套 Cookie 须完全不变。受控的提交测试会修改候选 Cookie、取消领取、以及在领取前换代，确认没有激活令牌。签名插件、回环 HTTP 和原生探针共同覆盖各边界。真实站点页面登录、配套 Cookie 及刷新契约、站点清除和 Android 双向验证仍待完成。

`s3-ccc-return-final-pass` 的 22 项定向用例和格式通过，独立审查通过。生产配置中的固定插件经过回环 HTTPS 身份证明和真实加密结算，激活合成令牌并发布新插件实例，Cookie 保持原值。该整合场景以受控捕获端替代网页，隐藏 WebView2 另外验证原生捕获与旧文档拒绝。此批次同时覆盖网络入口、原生身份、HTTP 证明与本机事务，四者是同一次归还的必要条件。

S3 站点清除材料（2026-11-20）。通过既有代理取回固定公开脚本 `app.3733dbea.js`，280668 字节，SHA-256 `bcd4a5d2bfec9be1c3f9cac0288e42f16f11faf4f6840b72248274e7356621aa`。代码在登录时保存访问与刷新令牌，在 401 路径可用后者重新获取令牌。站点退出会请求 API 撤销，并从本地删除 `accessToken`、`refreshToken`、`userId`、`isTaskSign`。公开脚本没有直接读写 `document.cookie`，这个观察无法核实服务端登录、刷新或边缘网络的 Cookie。此轮只读取公开静态资产，未执行站点退出或进行真实登录。 [固定网页脚本](https://www.creative-comic.tw/js/app.3733dbea.js)

S3 整组清除事务（2026-11-20）。`s3-clean-group-core-red` 上原清除提交了 Cookie 删除却绕过附加材料暂存及结算。现在整组清除沿用真实删除栅栏，持久化参与者并共享原生投影后结算。5 项真实 Jar 用例覆盖顺序、主存和暂存故障补偿、冷重试、陈旧确认与取消。生产浏览器清除入口仍需接入原生声明键删除。

S3 隐藏宿主清除对照（2026-11-20）。复用同一独立 WebView2 存储，新宿主未导航时，DOMStorage 无法枚举目标来源。禁用文档脚本、监听所有请求来源并启用绕过 Service Worker 后，宿主能删除四个声明键，但 `s3-clean-native-confrontation` 仍看到已注册 Worker 向源站发出一次 HTTP 请求。另用明确拒绝转发的回环代理重开同一独立配置，代理收到精确的 Worker 请求 URL，源站登录页和 Worker 请求计数均为零。两组清除后冷重开，目标四键消失，同源邻键及相邻来源五键均保留。探针只在测试 DLL 中使用。HTTPS、其他底层连接、部分删除后的产品冷恢复及清除按钮接线仍待验。`s3-clean-group-and-proxy-confirmed` 的 49 项定向用例、格式及独立审查通过。 [WebView2 文档脚本设置](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2settings) [请求来源过滤接口](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2_22)

S3 Windows 产品清除及冷恢复（2026-11-20）。已将 CCC 浏览器确认接到同一持久清除事务。仅在 Windows 上对固定签名扩展和精确声明 scope 执行。确认后清除受管 Cookie、CCC 安全存储令牌及官方 origin 的四个声明键，随后重载插件，使旧进程缓存失效。同源邻键及其他 origin 保留。按期结算失败时维持受保护请求门禁，冷重开沿原操作 ID 继续，且不依赖当前网页登录的代理模式。旧原生库缺少清除 ABI 时返回不可用。确认内容已明确该操作的本机范围。

`s3-ccc-desktop-clear-lease-red` 复现归还与清除无法同时登记，`s3-ccc-clear-port-red-and-tls` 复现生产隔离宿主缺失。后一轮的 HTTPS 正负对照中，未隔离时回环 IP 与 localhost 的源站均收到 TLS 起始。启用拒绝代理后，代理收到两个精确 CONNECT 目标，源站零次 TLS 起始。`s3-ccc-product-clear-focused` 的格式检查及 24 项定向用例通过。用签名插件、实际隔离配置及 WebView2 测试库模拟删到第一键后中断，重开后由产品清除链沿原操作 ID 完成，验证了旧令牌失效、插件替换、目标键消失与邻键保留。该轮没有实际点击确认，也未登录公开站点。拒绝代理改用独占监听端口后，`s3-ccc-clear-exclusive-native` 重跑 11 项原生用例通过。本轮原生清除仍需枚举同源存储，超过解析上限时会维持待恢复状态。独立复审覆盖归还与清除的恢复接线以及原生隔离所有权。真实账号的成组材料、刷新与 Android 同仓交换仍待验。

S3 大邻键补验（2026-11-20）。`s3-ccc-large-neighbor-red-confirm` 复现同源大值使原生清除返回失败。现在以固定四键的布尔校验替代同源枚举，仍绑定受保护顶层文档的唯一隔离上下文。WebView2 重开后验证四个声明键均消失，同源 106,496 字符的邻值完整保留。沿用拒绝代理及禁用网页脚本的隔离设置。`s3-ccc-large-neighbor-formatted` 的格式和 12 项原生定向用例通过，独立审查通过。

S3 清除确认接线补验（2026-11-20）。在生产 DI 中注册固定签名 CCC 扩展，给真实控制器提供仅由本机拒绝转发代理回应的 HTTP 页面。隐藏原生宿主运行 WebView2，离屏 Compose 挂载生产清除控件并执行其点击动作。打开弹层显示 CCC 本机清除范围。取消后 Cookie、版本、代次、安全存储令牌和扩展实例均保留。再次打开并确认后，WebView2 专用清除宿主按生产 HTTPS origin 运行，活动会话关闭，受管 Cookie 和应用安全存储令牌清空，扩展实例替换，原代理仍只有首次页面请求。`s3-ccc-confirm-ui-focused` 的格式及 8 项控件、普通清除与 CCC 定向用例通过。这次使用合成页面并从真实控制器打开，公开 HTTPS 登录入口及前台物理鼠标另验。

S3 Android 原插件站点存储（2026-11-20）。在全新 x86_64 API 36 模拟器和 WebView `133.0.6943.137` 上，沿用生产的签名信任、私有扩展安装、SourceManager 及卸载入口。固定 `02402ef` 的 CCC 1.6.4 APK 原字节与签名已核验。在准确的 HTTPS origin 上用原生 WebView 写入合成 `accessToken`，再让原 APK 自己读取。现场回环 TLS 收到目录及读图请求，四次请求均用令牌 A。网页已改用 B 时，旧实例仍用 A，原插件仍解出 A 的读图密钥。由扩展管理器卸载再安装后，新实例的两次请求均用 B，解出 B 的读图密钥。六次请求均带 Android CookieJar 中的合成 Cookie。新实例读到过期令牌时明确要求重新登录，回环 API 无新增请求。

首轮探针只删除扩展文件，等待 SourceManager 注销超时。改用生产管理器后，下一轮观察到一次 WebView 请求被本机的拒绝代理拦下，该代理不转发。最终轮 `s3-ccc-android-storage-apks-final` 的定向格式、Debug 主 APK 和测试 APK 构建及一项 ART 测试通过。两份 APK 的签名及安装摘要一致，模拟器已退出，专用 ADB 端口已释放。证据见 `.gradle-coordinator/s3-ccc-art-run-v3/`。这轮覆盖原 APK 在 Android 的实际读取、缓存和过期行为。公开站点的配套 Cookie 与刷新约定、Android 整组应用接线和同仓双向交换仍待验。

S3 两端共享账户证明（2026-11-20）。`s3-shared-member-proof-red` 用固定 HTTPS `/member` 回环响应复现两个 `data.id` 仍返回已验证账户。Desktop 归还改用数据模块的共享验证器，复用同步格式已有的严格 JSON 解析。验证器只接受无歧义的服务端账户字段及 JWT 到期字段，保留单次发送和 Cookie 隔离。无 Content-Length 的响应在 16 KiB 边界按实读大小判断。Android 构建使用 Okio 有界读取。原同步描述符和加密载荷保留各自的字节与深度限制。

`s3-shared-member-desktop-final` 的定向格式、8 项账户证明及 3 项签名 JAR 归还／恢复测试通过。`s3-shared-member-proof-green` 的 7 项同步格式回归和两份 Android Debug APK 构建通过。新 API 36 模拟器中的 ART 定向测试让同一验证器通过生产网络客户端对两个合成令牌实际发出两次 TLS `/member` 请求。响应分别证明两个账户，浏览器 Cookie 未发送，过期令牌未新增请求。原签名 APK 的目录、读图及缓存断言同时通过。已复核安装摘要、模拟器退出和专用 ADB 端口释放。结果见 `.gradle-coordinator/s3-ccc-art-run-proof/`。独立审查通过。Android 生产接线仍需确认写入的 WebView 与原插件读到的是同一个 profile，并在应用新组期间处理旧插件实例。

S3 Android 声明键清除与插件引用（2026-11-20）。同一个准确 HTTPS origin 在默认和命名 WebView profile 分别放入不同合成令牌。原签名 APK 只发出了默认 profile 的令牌。生产网页 Cookie 清除删除了夹具 Cookie，默认 WebView 的 `accessToken` 仍在。隔离探针用新建隐藏 WebView 载入固定文档，核对来源和文档标记后，仅删除 `accessToken`、`refreshToken`、`userId`、`isTaskSign`。新建 WebView 读回四键均不存在，同源 106,496 字符的邻键、同主机相邻端口的键和命名 profile 的令牌均保留。

删除后，旧插件继续向回环 API 发送旧令牌，并解出旧读图密钥。经生产扩展管理器卸载并重新加载，新实例目录请求没有 Authorization。保留的旧引用此时仍能另外发出带旧令牌的目录请求。Android 清除事务须在原插件实际读取的 profile 中操作，并阻断旧实例请求。新建隐藏 WebView 只验证普通存储场景，无 Service Worker 或跨应用进程持久性结论。首轮直接通过 CookieJar 写入测试 Cookie，因该写入缺少受管请求归属，正式清除拒绝继续。最终改用原生 CookieManager 回调种入夹具，`s3-android-native-storage-clear-final` 的定向格式、两份 Debug APK 构建及一项 API 36 ART 测试通过。证据见 `.gradle-coordinator/s3-ccc-art-run-clear-v2/`，安装签名和摘要已核验，模拟器与专用 ADB 已退出。

S3 Android 旧插件请求准入（2026-11-20）。`s3-android-retired-red` 使用原签名 CCC APK，通过正式扩展管理器卸载并重新安装。新实例的匿名目录已到达回环 TLS。旧对象和此前缓存的 HTTP 客户端分别再发出一次请求，回环 API 计数从 9 增至 11。原 APK 的 `getClient()` 从自己的惰性字段取客户端，绕过了 `HttpSource` 的默认实现。现在装载器只对 APK 摘要、包、版本、当前签名、图源和类加载器均匹配的产物，于发布前包装原惰性客户端。请求发出前以现有安装管理器复核确切对象的可信登记。固定产物无法接线时进入加载失败。

`s3-android-retired-green` 的格式检查、Debug 主包和测试包构建及一项 API 36 ART 场景均通过。旧对象与缓存客户端都得到 I/O 错误，API 计数保持为 9。新实例的匿名请求、原插件的令牌及读图解析、账号证明和过期拦截一并通过。独立审查通过，两份 APK 的安装签名及摘要已核验，模拟器和专用 ADB 已退出。报告见 `.gradle-coordinator/s3-ccc-art-run-retired-red/` 和 `.gradle-coordinator/s3-ccc-art-run-retired-green/`。 `s3-android-retired-loader-final` 的 10 项 Release JVM 定向回归通过。首轮元数据夹具缺少系统当前签名字段，补齐该字段，并断言可信加载结果记录当前签名。此处关闭旧实例的新请求；在途响应排空、生产清除和会话恢复仍待接入。

S3 CCC 在途请求排空（2026-11-20）。`s3-android-request-drain-red` 通过原签名 APK 请求回环 TLS，收到响应头后保持响应体打开，旧 Android 接线仍报告可排空。`s3-desktop-request-drain-cancel-red` 确认 Desktop 已进入条件等待后取消，等待任务未在 2 秒内退出。两端现在共享请求和响应体计数。门禁先取得计数，再在锁外查验当前扩展实例。Android 固定 APK 沿原签名装载路径接进进程门禁。关闭期间拒绝新请求，超时或取消后保持关闭。取消不再等待原条件超时，事务拥有者可以重试。

`s3-android-request-drain-green` 的格式、9 项 Desktop 定向测试、两份 Android Debug APK 构建及一项 API 36 ART 场景通过。原签名 APK 收到响应头且响应体未关闭时仍无法排空，关闭门禁后回环 API 无新增受管请求。同主机的未绑定对照客户端仍可请求。关闭正文或读到 EOF 后均可排空及恢复准入，退休的缓存客户端继续被拒绝。独立审查通过，安装签名与摘要已核对，隔离模拟器和专用 ADB 已退出。ART 证据见 `.gradle-coordinator/s3-ccc-art-run-drain-green/`。此批覆盖进程内的准入及正文所有权。Android 清除、应用和恢复的事务所有权、持久 pending 状态仍待接线。

S3 Android 冷启动清除准入（2026-11-20）。`s3-android-clear-admission-red` 在 API 36 用真实 `SyncSecureStore` 写入合成清除标记，终止隔离应用后以不同 PID 重开。新版测试读回同一加密记录，旧接线仍让原签名插件向回环 TLS 发出一次目录请求。现在主进程启动异步读取专用清除槽。固定插件门禁先关闭，仅在确认记录不存在后开放。存在记录、读取失败或取消时保持关闭。原 Cookie 导入日志仍维持其原恢复语义。

`s3-android-clear-admission-final` 的定向格式、两份 Debug APK 构建和三段 ART 场景通过。普通路径先确认 Ready，原签名 APK 的目录、读图及在途排空均通过。另一个进程写入合成记录后退出，随后以不同 PID 重开，确认应用已读到 Pending，再验证原签名插件目录零 HTTP 到达。同主机普通客户端照常请求，加密标记仍在。安装签名和摘要一致，模拟器与专用 ADB 已退出。证据见 `.gradle-coordinator/s3-ccc-art-run-clear-admission-v2/`，独立审查及复审通过。当前仅验证冷启动请求准入。生产写入清除意图、实际删 Cookie 和声明键、换代及恢复重试仍待接入。

S3 Android 冷启动清除声明键（2026-11-20）。`s3-android-site-cold-red` 在不同进程重开后仍读到已声明的键。API 36 的 WebView 会将 `loadDataWithBaseURL` 的本地主文档送入拦截回调。生产宿主只放行所属视图的一次本地 `data:` 主文档，显式固定历史 URL；校验原生 URL、顶层来源及私有文档标记后执行四键删除。通用 Cookie 日志恢复先于清除。首次日志读取失败且之后走公开重试时，回滚成功后仍执行该步骤。新视图确认四键缺失才写入同一操作的阶段记录。阶段记录存在时，下次冷启动再次删除和读回。整组清除待续做时，签名插件仍拒绝请求，实际内置网页入口显示恢复提示。

`s3-android-site-cold-verified-v6-b` 的定向格式、两份 Debug APK 构建及六段 ART 场景通过。正常路径使用固定签名插件。跨四个独立应用进程验证写入夹具、Cookie 恢复重试、清除、模拟重新出现的残留键及再次清除。旧 Cookie 的回滚值、同源邻键和同主机相邻端口均保留。实际 Compose 入口在创建 WebView 前停止。两份 APK 的安装摘要及签名一致，模拟器与专用 ADB 已退出。证据见 `.gradle-coordinator/s3-ccc-art-run-site-cold-v6/`，启动所有权和离线文档边界完成独立审查。本批跨越 Cookie 启动、原生清除和浏览器准入，三处需在同一运行验证。WebView 读回确认当前可见状态，清除确认入口、生产写入意图、Cookie 删除、插件换代和整组双向交换仍待接入。

S3 Android 本机确认清除（2026-11-20）。`s3-android-ccc-menu-red-b` 在真实 Android Compose 导航中复现固定签名 CCC 的“清除 Cookie”缺少确认框，普通站点同一控件仍能直接清 Cookie。现在精确 HTTPS 来源在实际内置网页菜单打开本机确认；取消保留材料和当前扩展，确认写入加密意图、关闭网页并提示重启。完成前旧固定插件拒绝请求。下次启动在通用 Cookie 恢复后清除首页和确认页可见的 host-only Cookie，删除并读回四个网页键，再加载固定签名插件的新实例。图源目录确认新实例且当前代次仍有效后才移除意图和开放准入。此批需要同时验证确认界面、冷启动所有权、原生读回和插件注册。

`s3-android-ccc-menu-green-v3` 的定向格式、两份 Debug APK 构建及九段 API 36 ART 场景通过。菜单测试验证取消、确认意图和重启前旧实例拒绝；另一进程验证清除范围、标记移除、Ready 和同一新实例在扩展与图源目录注册。同名父域 Cookie 在网页与 API 子域都保留，同名邻接路径和同源网页邻键也保留。无图源元数据打开精确 CCC 来源仍要求确认。旧阶段的 Cookie 回滚、残留键重删和待恢复网页门禁通过。先前两轮分别暴露反馈线程错误及缺少跨进程 Cookie 持久化的夹具；最终版在主线程反馈，并在测试强制结束进程前验证及 flush 预置 Cookie。APK 签名与实际安装摘要一致，六个持久化阶段使用不同 PID，隔离模拟器及专用 ADB 已退出。证据见 `.gradle-coordinator/s3-ccc-art-run-menu-green-v3/`。本机清除只支持默认 WebView profile 和上述可证明的 Cookie 范围，真实账号、网页归还、整组交换与最终提交窗口的故障注入仍待验。

S3 Android 清除最终提交故障注入（2026-11-20）。测试安装固定签名 APK 并通过实际扩展管理器发布替换实例。在安全存储成功移除确认意图后、当前进程放行前发送真实替换广播，等待该实例失去受信登记。实际结算写回同一个确认意图，CCC 保持 Pending，内置网页仍拒绝精确来源。故障注入集中验证最后发布窗口，原生 Cookie 和网页删除沿用上轮真实端到端证据。

S3 Android 网页归还原生前置（2026-11-20）。`s3-android-ccc-return-read-red` 在 API 36、WebView 133 的真实同源页面证实，覆盖 `Storage.prototype.getItem` 后，页内读取返回替代值。新增定向读契约在实现前失败。候选实现以固定静态文档、独立 nonce 和实际 profile 绑定，仅读 `accessToken`。`s3-android-ccc-return-read-green-b` 用含候选读代码的测试 APK 执行四项定向用例。以上故障注入通过，另外验证默认隔离文档不采用页面覆盖、长度与控制字符限制、失效租约、缺键、两个命名 profile 的不同值、拒绝错误或空操作绑定及邻接来源保留。离线测试代理零请求，既有默认 profile 的声明键清除仍通过。定向格式、APK 实际安装摘要及签名、隔离模拟器和专用 ADB 收尾均已核实。证据见 `.gradle-coordinator/s3-ccc-art-run-return-read-green/`。读实现和对应契约测试留在隔离工作树，待受管候选网页的生产接线。真实归还的 profile 持久登记与冷回收、取值与证明的共同租约、Cookie 同组提交和真实账号交换仍待实现或验证。

S3 Android 候选生命周期（2026-11-20）。`s3-android-ccc-candidate-lifecycle-red` 复现冷启动后安全存储中的候选登记未结算。本次红测中候选名已不在原生名单中，所以无法判断原生目录是否回收。`s3-android-ccc-candidate-lifecycle-green-e` 的两份 APK 和定向格式通过，随后在 API 36、WebView 133 的五个不同进程中执行定向场景。夹具先在 `pref_store` 核对两个原生名称确实落盘。产品冷启动移除已登记的候选名称与安全存储记录，独立命名 profile、默认 profile 的不同 Cookie 与 LocalStorage 值均保留。

实际签名源测试覆盖先登记再绑定、重复打开拒绝、固定键离线捕获、读取与关闭交错时丢弃结果、释放完成后用新名称再次打开。下一进程回收两项生产租约。最后模拟安全登记存在但原生名称缺失，普通 Cookie 仍可用，候选登记保留并阻止新候选。签名、安装摘要及隔离模拟器和专用 ADB 收尾已核实。运行证据见 `.gradle-coordinator/s3-ccc-art-run-candidate-lifecycle-green-d/result.json`。候选实现仍在隔离工作树，等编号目录的冷隔离和网页入口接线完成后再处理真实凭据。Cookie 同组提交和真实账号交换仍待验。

S2 前置证据（2026-11-20）：本地已核对历史发布 `b035310-3` 的再漫画 1.6.2 配对产物。APK 63311 字节，SHA-256 `dacd9547f06cc2f93669c8a3615ab918f422ed5b1329dbbecad480dde4e0a9b3`。Desktop JAR 158787 字节，SHA-256 `e577425bc642edeab11502a71c953a5a02a04ea64566414cf7d15bd9153ae98f`。`Sb07RealExtensionLoadingTest` 已覆盖配对签名与生产加载，`SourceAccountChangeIntegrationTest` 的当前版本分支使用这对产物。插件从自身 `source_<sourceId>` 偏好读取 `TOKEN`，原账号设置回调会清空它。B2 实测匹配登录响应、原偏好、受管章节与当前安装实例。现有 Android 和 Windows 证据使用固定真实插件、受控合成 HTTPS 响应。S2 仍需核验访问令牌实际到期、设备绑定、刷新与退出行为，确认后才配置跨端声明。[配对来源与摘要](../../app-desktop/src/test/resources/extensions/real/sb07-account-artifacts.provenance.json)

S2 Windows 本地契约补验：`s2-desktop-zaimanhua-recovery` 通过定向格式及一项 1.6.2 真实扩展测试。由生产加载器打开签名产物，使用原账号设置回调清除 `TOKEN`，通过图源客户端向 `/app/v1/comic/chapter/...` 发请求，由插件登录并写回合成 JWT。将 `exp` 已过期的 JWT 放回原偏好后，图源客户端在章节请求前再次登录并发出登录响应里的令牌。另一个章节请求收到 401 后，原密码回调清除令牌，下次请求重新登录并返回 200。允许域仅映射到本地 TLS 服务。站点真实账号、令牌轮换与跨端导入仍待核验。

## 收口

- [ ] **F · 用户体验与资源测量（2.5–4 h；09）**。用相同架构、JRE 与构建条件比较基线和功能候选。记录压缩/解包体积、独立 runtime 与缓存、未开网页的阅读、首开/再开时间、打开及关闭稳定期内存/句柄、10 次开关趋势。Windows 实体 IME、图源请求头/UA/代理、取消/失效请求只重试有效原请求、各平台用户链按原设计补尚缺证据。交付可追溯的 preview 与逐平台支持表，列明哪些站点由固定插件/本地站点验证、哪些实际站点已体验。

### F · Windows preview 对照

两份独立快照来自本路线图起点 `24ab8fc4e8795b838a2bdc6b3a52bd778230d9d7` 和功能候选 `6c671592668d548e717627738103a4cc9d583f90`。基线已包含 WebView2，此处测量本路线图增量。两份使用同机、x64、Temurin 21.0.11、固定 WebView2 SDK 1.0.3537.50 和同一 `preview` 入口。构建均因 Windows 启动命令过长跳过 CDS，均通过本轮真实打包运行时的版本及固定签名扩展安装检查。ZIP 为逐文件使用相同 Deflate 级别 6 压缩解包目录后的比较值，已检查 CRC。两份解包目录的完整树摘要均复算并匹配各自的 `preview-manifest.json`。

| 字节 | 基线 `20261119T225412Z-1fe506fe` | 候选 `20261119T225509Z-55fee6e6` | 增量 |
|---|---:|---:|---:|
| ZIP 对照 | 198,730,350 | 199,047,202 | 316,852 |
| 解包目录 | 278,013,465 | 278,360,221 | 346,756 |
| 随包 JRE | 83,034,653 | 83,034,653 | 0 |
| 随包原生桥接 DLL | 323,072 | 323,072 | 0 |

WebView2 Evergreen 独立于应用包，测量时的 157.0.4341.60 安装版本目录为 920,683,993 字节。解包目录 SHA-256 基线为 `ba37d4cd1db4a5a4bf9f706d8030ceb57b5e50c1c3d0aa6a1b9b45282a943524`，候选为 `632d719af604550d56da96ea1a6aa20a689307629ba4ed6de9075e17c408d8f4`。

两份快照以相同的 `WindowsSourceBrowserResourceNativeTest` 单独启动测试 JVM 和空 profile。本地静态页成功导航后等 250 ms 采样 JVM 与六个 WebView2 进程，关闭后等进程退出再稳定 250 ms，并按原测试取三次 JVM 句柄中位数。工作集按进程相加，共享页可能重复计算。

| 资源样本 | 基线 | 候选 |
|---|---:|---:|
| 首次宿主就绪／导航完成（ms） | 1,221／1,326 | 291／366 |
| 第二次宿主就绪／导航完成（ms） | 263／293 | 246／292 |
| 后续 10 轮导航完成中位数（ms） | 274 | 279.5 |
| 打开时进程树 private bytes／工作集中位数 | 858,746,880／677,543,936 | 857,653,248／679,174,144 |
| 打开时进程树句柄中位数 | 3,583.5 | 3,584 |
| 关闭稳定后 JVM private bytes／工作集中位数 | 721,668,096／387,039,232 | 722,546,688／390,959,104 |
| 关闭稳定后 JVM 句柄 | 785, 786, 791, 791, 791, 787, 787, 790, 790, 793 | 775, 784, 785, 785, 785, 785, 785, 788, 785, 785 |
| 关闭后网页 profile（含缓存及引擎生成的其他文件，字节） | 14,009,500 | 14,009,523 |

每轮关闭后，本次采集到的六个 WebView2 进程均退出，浏览器窗口为 0，profile 锁可重新独占打开。两份均满足已有句柄门槛。原始 XML 还保留逐轮累计 CPU 采样。本组计时终点是原生宿主就绪和成功导航。系统文件缓存未重置，每个候选只采一次首开，此处保留原始值。受控首帧证据见下文，可输入时间仍待采样。

缓存补测使用相同的两份源码快照、WebView2 157.0.4341.60 和相同的十轮测试代码。退出并释放 profile 后，统计实际文件大小。HTTP 和代码缓存分别来自 `EBWebView/Default/Cache` 与 `Code Cache`，图形缓存合计 Default 下的 GPU/Dawn 缓存与 EBWebView 下的 GPU/着色器缓存。三项均已计入 profile 总量。

| 关闭后的字节数 | 基线 | 候选 |
|---|---:|---:|
| HTTP 缓存 | 856,456 | 856,456 |
| 代码缓存 | 144 | 144 |
| 图形缓存 | 7,018,288 | 7,018,288 |
| 整个 profile | 14,009,474 | 14,009,526 |

`f-windows-candidate-cache` 首次复验的第 10 轮 JVM 句柄为 820，超过该次 786 基线的原阈值。该轮浏览器进程与窗口均退出，profile 锁已释放。相同快照的 `f-windows-candidate-cache-followup` 使用原阈值通过，基线 809、峰值 821、末轮 815；`f-windows-baseline-cache-final` 也通过，基线 813、峰值 820、末轮 817。首次峰值的具体归属未证实。补测在超限时额外记录延后采样，原样本仍用于判定。

`f-windows-gpu-baseline` 和 `f-windows-gpu-candidate` 分别运行一项相同的可见 Compose／WebView2 原生夹具。环境为 RTX 3070 与 WebView2 157.0.4341.60。启动前确认无本次 profile 对应的浏览器进程。确认内部已渲染中性测试页后，按已绑定 JVM 及其 WebView2 树的 PID 从 Windows GPU Engine 计数器采三点，点间隔约 1.8–1.9 秒。两次采样窗口均未处于前台。

| GPU Engine 计数器观察 | 基线 | 候选 |
|---|---:|---:|
| 打开时 WebView2 进程数 | 6 | 6 |
| 首次采样有累计活动的 3D／Copy 实例数 | 3 | 3 |
| 后续两个间隔累计值增长的实例数 | 0／0 | 1／0（3D） |
| 各采样点最高单引擎利用率整数读数 | 0% | 0% |
| 正常关闭后的本次进程／计数项 | 0／0 | 0／0 |

两份夹具的原生运行和精确关停均通过。整数利用率和非前台静态页面的少量采样无法分辨性能差异。前台使用、验证码页面和其他 GPU 场景仍待验证。[Microsoft GPU Engine 计数说明](https://devblogs.microsoft.com/directx/gpus-in-the-task-manager/)

`f-windows-baseline-native`、`f-windows-candidate-resource-isolated` 各通过一项单独资源对照。候选的 `f-windows-candidate-focused` 通过定向格式和 16 项测试，覆盖原生文档/XHR/资源请求、UA、跨 origin 重定向头部隔离、HTTP 代理及 HTTPS CONNECT、有效恢复请求只重试一次、切换图源/查询及离开时保留提交结果、普通网页归还无重试，以及不打开图源网页的实际阅读会话和中性 IME 测试夹具。混合测试中的 WebView2 已受其他测试预热，因此上表只采用候选的单独资源对照。

两份 preview 的实际 EXE 分别用全新隔离 profile 启动带主窗口的 Test Mode。由既有历史夹具经生产导航打开四页作品，两份均完成真实页面和图片请求，Reader 分别在 264 ms 和 251 ms 报告 Loaded，随后正常关闭。期间在本次包装器进程树的 10／11 次采样中均未看到 WebView2，也未生成 WebView2 profile，关停后核对本次进程均退出。计时只对应本地数据进入 Loaded，未测实际像素首帧。

`f-windows-visible-ime` 使用本轮候选源码、实际 Compose／WebView2 窗口和只读诊断桥。窗口身份匹配，点击后可见输入焦点，系统键事件在 DOM 记录 `compositionstart=1`、`compositionupdate=2`、`compositionend=1`。本轮可见字段最终为拉丁字母，尚未观察到中文候选确认及上屏。通过本次夹具的独立回环关闭入口正常释放窗口，协调器 exit 0，本次 JVM 和监听端口均退出。

`f-windows-visible-ime-pinyin` 使用新的隔离实例复验。诊断确认目标窗口已在前台、WebView2 controller 可见且页面发出 `ready`。首次截图与前置窗口后的复查均只显示黑色客户区，无法定位输入框。此次没有派发输入，中文候选状态仍未确认。回环关闭返回 200，窗口、JVM 和监听端口均正常退出。

`f-windows-visible-internal-render` 在新的同款 Compose／WebView2 夹具上复用只读 `CapturePreview` 接口。等待页面 `ready` 后获得 1,419 × 930 PNG，抽样背景与固定页面的 `#f8fafc` 一致，网格包含 132 个深色像素样本。失败时原生诊断直接报告采集失败或内容不匹配。该证据覆盖本次 WebView2 内部渲染。前次外部黑屏的原因、桌面像素、中文候选窗及确认上屏仍待复验。本次由回环入口正常关停，定向格式、3 项夹具测试和 1 项原生诊断均通过。

`f-visible-compositor-frame` 在同一个隔离窗口实例内先验证 WebView2 内部渲染，再从现有 Windows Graphics Capture 工具按 PID、HWND、可执行路径和构建摘要采集合成帧。窗口没有处于前台。收到 3 帧，3 帧记录完整。首份保存图像的客户区网格有 1,836 个采样点，1,359 个匹配测试页背景，黑色采样点为 0。该结果确认本次窗口的合成内容可见。窗口采集在页面已经渲染后才启动，首次呈现时刻、物理屏幕输出和前次黑屏原因仍待验证。原生测试及回环关停通过。

受控合成首帧对照复用以上两份源码快照和同一份测试代码。用 `-PsourceBrowserHoldPageResponse=true` 只在隔离夹具内挂起首个本地导航。采集器按 HWND、PID 和可执行路径锁定窗口。先确认收到一帧且页面尚未 `ready`，再向 fixture 日志的同源 `release` 地址发送一次 POST。以同一 QPC 时钟记录请求前后时刻，由窗口合成帧时间戳找到首次匹配固定页面背景的画面。单次放行前无请求和重复放行均被拒绝，未放行时的等待上限为 30 秒。基线第一次启动超时，原因是测量端错误地等待导航完成后再放行，调整后测量端在导航仍等待响应时握手。[Windows 合成帧时间戳定义](https://learn.microsoft.com/en-us/uwp/api/windows.graphics.capture.direct3d11captureframe.systemrelativetime)

| 放行后的首次已观测合成帧 | 基线 `f-frame-observed-baseline-v2` | 候选 `f-frame-observed-candidate` |
|---|---:|---:|
| 从实际放行到首帧的包络（ms） | 240.558–255.760 | 223.442–224.311 |
| 放行前采到的帧数 | 1 | 1 |
| 首次匹配的合成帧编号 | 2 | 2 |
| 已记录帧数／丢失帧数 | 6／0 | 6／0 |

两次各使用一个新 profile，采样窗口未处于前台。定向格式、4 项夹具测试、两次原生运行和关停均通过。这组范围从本地响应放行开始，覆盖受控页面进入合成画面的时间。前台按键到首帧、物理屏幕输出、可输入时间和实体 IME 仍待验证。两个单次样本仅供核对采集链路和观测值。

`f-windows-ime-composition` 先确认新的隔离实例获得 1,419 × 864 的 WebView2 内部 PNG，背景和深色像素检查通过。computer-use 窗口截图在前置窗口前后均为黑色客户区，前置后原生元数据确认该 HWND 确实在前台。在未能定位输入框的情况下只执行关停，页面事件仅收到一次 `ready`。已复核窗口、进程和连接退出，中文候选和可输入时间仍待验证。

`f-windows-ime-visible-uia` 使用生产 Compose 浏览器窗口、WebView2 和新的中性回环夹具。Windows Graphics Capture 绑定 JVM PID 和 HWND 后获得一帧，690 个抽样像素中 502 个符合夹具背景，纯黑为零。外部工具首次画面未与目标匹配。使用返回的同一窗口对象前置并刷新一次后，截图同时显示真实网页及输入框。点击后，页面报告 `INPUT#words` 且已获得焦点，窗口线程语言 ID 为 `0x0804`。逐键发送 N、I 后出现系统中文候选，按空格提交“你”。实际 DOM 收到一次 compositionstart、三次 compositionupdate、一次 compositionend；截图确认提交后的汉字。回环关停返回 200，窗口闭合，测试 JVM 退出，定向任务通过。报告 `f-windows-ime-visible-uia-compositor.json`、`f-windows-ime-visible-uia-observation.json` 及日志位于 `.gradle-coordinator/`。实体输入法链路已验，可输入时间和物理显示扫描仍未测。

`f-input-timing-window` 在新的生产 Compose/WebView2 窗口记录同一 JVM 单调时钟。从启动窗口到服务收到网页 `ready` 为 1,528 ms。前置并观察后手动点击，首次收到可信的输入框聚焦为 23,882 ms，发送 N 后首次收到可信的 `input` 为 31,078 ms，同时观察到系统拼音候选。后两项包含工具观察和操作等待，为本次成功输入的上界；最早稳定可输入时间及物理显示扫描仍未测。记录保留首个合格事件，忽略非可信或非聚焦事件。五项夹具测试及原生场景通过，关停返回 200，窗口和 JVM 已退出。证据见 `.gradle-coordinator/f-input-timing-window-observation.json` 和同名日志。

Windows 预览包网络模式前置（2026-11-20）：复算 `0.11.24.10.6c67159` 候选完整解包树摘要并匹配清单。新隔离配置从实际浏览页进入 RS02 图源，受管目录收到一次 401。原生点击登录后，主窗口显示网页无法使用图源当前网络设置；有界观测未出现网页窗口，夹具网页及登录请求均为零。此次使用新配置的默认网络模式，保留实际提示作为判据，没有采到首帧或可输入时间。外部工具随后报告输入干预，立即停止操作。通过精确 PID、包路径、profile 与端口核对身份后正常关停，包装器和应用进程均结束，测试端口释放。报告见 `.gradle-coordinator/f-packaged-visible-open.json`。

Windows 预览网络设置补证（2026-11-20）：只读比较客户端使用的 HKCU 手动配置与 `WinHttpGetIEProxyConfigForCurrentUser`。手动代理开启，二者返回同一个未标注协议的端点，均有绕过规则；WinHTTP 无自动检测、无 PAC。这些形状分别触发浏览器快照已有的保守拒绝，和预览的“网页无法使用当前网络设置”一致。`f-windows-proxy-shape-and-host` 的 13 项定向测试通过，覆盖受管网络上下文、System 快照以及 WebView2 直连和 HTTPS CONNECT。真实预览的直连前台计时仍待验。本轮未写系统代理，也未操作桌面。脱敏配置形状见 `.gradle-coordinator/f-windows-proxy-config-shape.json`。

### F · macOS preview 对照

同一台 macOS 14.8.4 x86_64 用项目 `preview` 构建路线图基线 `24ab8fc4e8` 和候选 `5f070be6bc`。两包的 Java 21.0.10、`libjvm.dylib` 和完整随包 JRE 树摘要一致，应用包树摘要分别复算并匹配清单。ZIP 比较采用相同的 Deflate 级别 6 和固定时间戳，两个归档均通过 CRC 核验。

| 字节 | 基线 `20261120T052334Z-14112` | 候选 `20261120T045633Z-13014` | 增量 |
|---|---:|---:|---:|
| ZIP 对照 | 205,384,589 | 205,817,969 | 433,380 |
| 解包目录 | 289,612,079 | 290,147,628 | 535,549 |
| 随包 JRE | 87,923,561 | 87,923,561 | 0 |
| 随包原生浏览器桥 | 0 | 78,016 | 78,016 |

两包分别用新 profile，在同一回环图源收到目录 401 后等待 600 ms。未打开网页时，基线和候选的应用进程 RSS 分别为 368,276 和 370,428 KiB，文件描述符均为 302。测试退出后，两份网络缓存目录的普通文件均为 36 字节。此前置采样覆盖图源页。

同一对包另各用一个新 profile，复用 Windows 的四页历史记录夹具。通过 Test Mode 从历史记录进入真实阅读器，两包均从已记录的第 1 页（零基）打开，报告 Loaded 和四页，图源夹具各收到 2 次页列表请求和 4 次图片请求，关闭后均确认 production reader 已退出。阅读前后浏览器均未准备且网页请求计数为零。从发出打开动作到首次观测 Loaded，两包均为 265 ms，到同时观测到图片和页列表请求均为 399 ms。每包只运行一次，状态轮询间隔为 100 ms，未测量物理显示首帧。应用进程 RSS 在历史页到阅读器采样时分别由 389,568 增至 439,544 KiB，以及由 392,788 增至 445,992 KiB。两包描述符均由 302 增至 313。包装器、应用 PID 及测试端口均已退出或释放。报告见同目录的 `source-reader-baseline.json` 与 `source-reader-candidate.json`。

候选从实际图源页连续打开与取消网页十次。首次从发起鼠标动作到观测到页面请求为 1,147 ms，后九次中位数 944 ms，范围 704–952 ms。该时间包含事件保护与轮询间隔。页面请求后和窗口关闭后各等待 600 ms，应用进程描述符每轮分别为 310 与 309。关闭后 RSS 从首轮 401,972 KiB 上升至第十轮 420,016 KiB，最后几轮仍在上升，原因待查。此采样只统计应用 PID，未归集系统 WebKit 子进程，也未测合成首帧。十次普通网页操作均无目录重试，两包、包装器及测试端口均已退出。清单、包比较和运行报告见 `.gradle-coordinator/mac-source-wk-probe/` 下的 `mac-preview-resource-compare.json`、`source-resource-baseline.json` 与 `source-resource-preview.json`。

同版候选的补充对照在两个新 profile 中分别运行十次开关和等时长图源页空闲。空闲组按开关组实际采样偏移跟测，13 个采样点的时间偏差为 18–22 ms。最后关窗 15 秒后，开关组较本组起点增加 56,984 KiB，空闲组同期增加 17,216 KiB，相差 39,768 KiB。十轮关窗时应用描述符均为 309，末次等待后为 311；空闲组末次为 304。两组起点均为 302。两次实例均退出，空闲组无网页请求，开关组十次打开均无目录重试。该顺序对照复现了应用进程的 RSS 留存，具体分配、回收周期及 WebKit 子进程仍待定位。报告见同目录的 `source-resource-followup.json` 与 `source-resource-idle.json`。

同版候选再用两个新 profile 对照单次网页保持打开及关闭后的稳定期。网页打开和关闭后均在 0、2、5、15、30 秒采样，空闲组按本轮相同偏移采样，偏差为 18–22 ms。打开时主进程描述符由 310 增至 312，关闭后的五个采样点均为 311，空闲组同期为 304。网页组和空闲组的 RSS 起点分别是 414,408 与 370,220 KiB。关闭后 30 秒，两组较各自起点分别增加 53,664 与 14,600 KiB，增量相差 39,064 KiB。两组各一次，起点差异较大，观测范围仅为应用主进程；WebKit 子进程、内存分配和更长回收周期未测。网页组仅一次网页请求，空闲组为零，两组均无目录重试，应用、包装器和端口均已释放。报告见同目录的 `source-stability-open.json` 与 `source-stability-idle.json`。

同版候选于 macOS 恢复连接后补做两分钟对照。网页组在新配置打开一次普通图源网页并保持 30 秒，原生取消后继续采样 120 秒。空闲组使用另一份新配置，按网页组十个采样偏移跟测，偏差 18–24 ms。关窗 30、60、120 秒后，两组相对各自起点的主进程 RSS 增量差依次为 41,028、40,020、42,004 KiB。120 秒时网页组增长 53,144 KiB，空闲组增长 11,140 KiB；描述符由共同起点 302 变为 311 和 302。网页组一次网页请求，空闲组零次，两组均无目录重试。两组各运行一次，显示主进程差异持续到两分钟，未归因到具体分配或 WebKit 子进程。首次空闲组复用上一轮端口，预检拒绝且未启动；改用独立端口后通过。两次实际应用、包装器和辅助进程均正常退出，四个检查端口无监听。报告见同目录的 `source-stability-120s-open.json`、`source-stability-120s-idle.json` 及 `source-stability-120s-idle-preflight.json`。

Mac 内存分类补测（2026-11-20）。复用 macOS 14.8.4 x86_64 及预览 `0.11.24.10.5f070be`，通过统一原生入口启动两个新配置。网页组打开普通图源网页、观察 30 秒后原生取消，关窗再观察 30 秒。空闲组保持同一图源页并按对应偏移采样。`vmmap -summary` 本轮单次采集约 1.5–2 秒，空闲组的采样完成时间比网页组的对应偏移晚约 1.5 秒。两组各运行一次。

- 关窗后最后一轮，网页组 RSS 从 371,372 增至 423,832 KiB，空闲组从 382,964 增至 388,220 KiB，两组增量差为 47,204 KiB。网页组物理内存占用从 341.0 增至 387.3 MiB，空闲组从 346.7 增至 351.8 MiB，两组增量差约 41.2 MiB。描述符由共同起点 302 分别增至 311 和 304。
- 脏页增量差主要见于 `VM_ALLOCATE`（约 24.1 MiB）和 `IOAccelerator (graphics)`（约 7.5 MiB）。这些是应用进程的内存区域分类，具体分配来源仍未定位。
- 网页组打开时出现 WebKit Networking、WebContent 和 GPU 进程。关窗后的每个样本都只观察到同一个 GPU 进程，最后一次的 RSS 为 17,800 KiB。空闲组各次采样均无这三类进程。系统进程采样未查到负责进程关系，保留时间对应观察。
- 网页组一次网页请求，空闲组零次，两组均无登录或目录重试。两轮的应用、包装器和辅助进程均退出，观察到的三个 WebKit PID 均消失，四个测试端口均释放。报告见 `.gradle-coordinator/mac-source-wk-probe/vmmap-open.json`、`vmmap-idle.json` 及对应控件报告。

### 平台验收范围

| 平台 | 已验证路径 | 站点及剩余验收 |
|---|---|---|
| Windows x64 | WebView2 本地登录归还、受管 HTTP、同仓双向交换、冲突与撤销 | 本地站点及固定签名再漫画 JAR。本地生产窗口已验实体中文 IME。真实站点账号和人工验证码待验。 |
| Android API 36 | 签名 APK 同仓双向交换、WebView 归还、热接收、断网重连后的自动发布、冲突与撤销、关闭后隔离 | 在本地夹具用固定签名再漫画、Komiic 和 CCC 原 APK 验证对应请求。真实站点账号、站点材料双向交换和实体设备路径待验。 |
| macOS 14.8.4 x86_64 | 回环 HTTPS 定向测试覆盖经 CONNECT 登录、取消、清除重开、到期精度和同页旧代次零重试。预览包内通过实际图源页登录归还、详情普通返回、工具栏后退、取消、清除重开和离开图源零重试。受管 HTTP 和离屏 WKWebView 归还均与 Android 通过同仓双向交换、冲突与撤销。 | 当前入口只接受显式 HTTP CONNECT 配置。包内已验证同页替换代次后零重试。包内网页归还与 Android 同仓双向交换、冲突选择及撤销均已通过合成夹具。实际代理出口一致性和真实站点待验。 |

原 **42–66 小时**总估计以旧热 profile 候选通过 H0 为前提。H1 的替代退役方案已更新专项预算，原有其他分项估计仍按各自条件使用。设备/站点不可用的等待另记。优先验收点为 B3、H2、各代表源、Mac 及 F，进度以实际完成的验收项记录。
