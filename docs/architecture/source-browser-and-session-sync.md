# 图源内置浏览器、会话桥与双向登录态同步：实现设计

2026-11-20 接续。当前范围见[交付设计](source-session-delivery.md)，执行顺序见[交付路线图](../roadmap/2026-11-20-source-session-delivery.md)。下文保留原契约和历史证据。

2026-11-19 更新。本文保留完整产品契约和历次实现记录。该期设计与实施证据见[审查后续设计](source-session-audit-followup.md)和[11 月 19 日路线图](../roadmap/2026-11-19-source-session-followup.md)。

本文是 [ADR-0002](adr/0002-platform-interface-boundaries.md) 的后续设计补充，定义拟增加的 Web/Auth adapter，不将规划写成已经生效的架构事实。任务完成与用户验收分别记录。

## 1. 需求权威与范围

本轮用户明确要求五项能力：

1. 从作品详情、图源页面打开内置浏览器，网页登录后返回应用，自动接回会话；Windows 优先 WebView2，macOS 独立 adapter。
2. 浏览器与实际图源请求统一 Cookie 桥，保留属性，处理退出、过期及并发，禁止部分 URL 快照覆盖整站。
3. 复用现有会话校验、持久化、取消及失败恢复，仅重试仍有效的原失败请求；保持源 headers、UA、网络出口语义。
4. 补齐插件原有登录回调、偏好命名空间和 Cookie 接线，特殊 Android API 按明确适配边界处理。
5. Android/Desktop 双向登录态同步**默认开启**，有总开关与按图源开关；总开关同时出现在同步配置流程和设置界面。

第 5 项覆盖先前讨论中的“默认关闭”建议。总开关与每源偏好的缺省值均为 `true`；可用性、保护条件和用户选择是不同状态，不用默认关闭伪装不支持。

不纳入：通用多标签浏览器、密码管理器、系统浏览器账号读取、完整浏览器 profile 复制、任意 Android Activity/WebView ABI 仿真、绕过站点设备绑定、同步用户原始密码、改造全部图源请求栈、自动发布或正式版本分配。Linux 保留明确 unavailable 和既有外部浏览器路径，不因此删除既有能力。

## 2. 已读取的起点（SOURCE）

文档编写基线：工作区 `e3843ff1c47a157458ace2b8e8469ba05258ad87`，分支 `codex/extension-compatibility-preserved-20261106`。该目录有其他任务未提交内容，特别是同步 runtime、SQL 与共享 UI；本文不覆盖这些改动。后续实现先核对主干、并发和实际基线，不在此脏工作区换分支。

| 现有入口 | 事实与复用边界 |
|---|---|
| [SourceLoginSession](../../domain/src/commonMain/kotlin/tachiyomi/domain/source/service/SourceLoginSession.kt) | 已有 BrowserLoginAdapter、会话域校验、取消/超时及有限原子提交；不是完整浏览器上下文协议 |
| [DesktopBrowserLoginAdapter](../../app-desktop/src/main/kotlin/mihon/desktop/network/DesktopBrowserLoginAdapter.kt) | opaque ticket 单次完成；默认启动系统浏览器；committer 接生产 CookieJar |
| [DesktopSourceLoginController](../../app-desktop/src/main/kotlin/mihon/desktop/ui/browse/DesktopSourceLoginDialog.kt) / [查询 coordinator](../../app-desktop/src/main/kotlin/mihon/desktop/ui/browse/DesktopSourceQueryCoordinators.kt) | 手工 Cookie 导入后重试；`retryAfterLogin` 检查 request 和 recovery action，保留其代际保护 |
| [DesktopCookieJar](../../core/common/src/jvmMain/kotlin/eu/kanade/tachiyomi/network/DesktopCookieJar.kt) | name/domain/path 身份、属性知识、revision/epoch、B/W/C 与 journal 恢复；旧 complete-session 仍替换目标 host 可发送的 Cookie，网页增量必须走新事务 |
| [DesktopNetworkHelper](../../app-desktop/src/main/kotlin/mihon/desktop/platform/DesktopNetworkHelper.kt) | 受管插件客户端派生自共享基础客户端；代理/DoH/插件路由不会自动进入浏览器 |
| [AndroidCookieJar](../../core/common/src/androidMain/kotlin/eu/kanade/tachiyomi/network/AndroidCookieJar.kt) / [WebViewActivity](../../app/src/main/java/eu/kanade/tachiyomi/ui/webview/WebViewActivity.kt) | Android 已与系统 CookieManager 接线；`getCookie()` 只有 name/value，尚非完整属性导出 |
| [Desktop CookieManager ABI](../../app-desktop/src/main/kotlin/android/webkit/CookieManager.kt) / [WebView ABI](../../app-desktop/src/main/kotlin/android/webkit/WebViewCompat.kt) | 前者在 runtime 内绑定同一生产 Jar，无 owner 时才保留独立内存；后者明确没有网页引擎。新增用户浏览器不等于消除所有扩展 ABI 缺口 |
| [PreferenceScreen 转换](../../source-api/src/jvmMain/kotlin/eu/kanade/tachiyomi/source/PreferenceScreen.kt) / [设置 adapter](../../app-desktop/src/main/kotlin/mihon/desktop/ui/extension/DesktopAndroidPreferenceAdapter.kt) / [设置 UI](../../app-desktop/src/main/kotlin/mihon/desktop/ui/extension/SourcePreferencesScreen.kt) | 当前仅复制若干描述字段与输入校验；普通 action 和 change listener 缺失；命名空间须按真实扩展核对 |
| [SyncProtocol](../../domain/src/commonMain/kotlin/mihon/domain/sync/SyncProtocol.kt) | 现有类别仅 FAVORITE/FOLLOW/READING；不混入认证事件破坏旧客户端解析 |
| [SyncSpaceCrypto](../../data/src/commonMain/kotlin/mihon/data/sync/crypto/SyncSpaceCrypto.kt) / [Git transport](../../data/src/commonMain/kotlin/mihon/data/sync/transport/GitHubGitDatabaseClient.kt) | 已有 Password/None、加密、Git 非强推与冲突重试；常规写树基于现有 tree，未知命名空间仍须混版本行为测试保护 |

先前研究的 56 项测试是已有 Cookie/会话实现的历史基线，不是新功能测试结果；详见[研究报告](../research/2026-11-15-desktop-source-login-feasibility.md)。已实现接口与测试以 roadmap 证据及实际代码为准；未实施阶段的新增接口名、表名、测试类名仍为拟定名称。

## 3. 分层与依赖（PROJECT_POLICY）

| 层 | 责任与拟新增对象 | 禁止事项 |
|---|---|---|
| `domain` | `SourceSessionScope`、会话可迁移策略、开关与有效状态、跨端会话因果关系；消费下层 Cookie 契约 | 不依赖 COM/AppKit/android.webkit；不直接访问磁盘或图源私有实现 |
| `core/common` | `SessionCookie`、本地 `CookieScope`、snapshot coverage/delta、B/W/C reconcile、规范化/验证与平台 Cookie port，沿用现有网络包；受管客户端的同步通知 | 不反向依赖 `domain`；不额外创建一套不经过插件路由的 HTTP client |
| `data` | 会话变更持久化元数据、auth 加密传输、应用/回滚 journal、与现有 sync runtime 接线 | 不在普通 SQL、诊断或日志写 Cookie/token 明文 |
| `app-desktop` | BrowserHost/CookieStore/NetworkContext adapter、WebView2/WKWebView、Voyager 入口、扩展设置兼容、DI | UI 不直接操作 HWND/NSView/系统 Cookie 数据库 |
| Android `app` / `core androidMain` | 复用现有 WebView，补 Cookie 属性采集、会话应用和插件令牌 adapter | 不引入 Desktop stubs、JNA 或桌面 scheduler |
| `presentation-sync` | 共享总开关、保护状态、待确认/失败与按源会话状态投影 | 不持有秘密、平台 Cookie 对象或执行网络认证 |

优先在现有模块中扩展，不先建浏览器/状态服务工程。DI owner 负责创建、生命周期、关闭；浏览器对外通过接口暴露 immutable DTO。新增 commonMain 依赖必须共同适用，平台 binding 留在各自 source set。

SB-02 的窄 Cookie 契约放在 `core/common` 的既有 `eu.kanade.tachiyomi.network` 包：`domain` 已依赖 `core/common`，实际 DesktopCookieJar 与后续 Android port 必须消费同一实现，不能为原拟 `domain` 位置引入循环依赖或复制 DTO。此处 `CookieScope(id, allowedHosts)` 仅描述本地 Cookie 范围，不代表含扩展签名、账号及来源归属的完整 `SourceSessionScope`。低层 epoch 是生产 port 签发的不透明代际；身份、策略与跨端因果仍由上层负责。旧 `AuthenticatedSession` 完整替换接口保持原语义，增量提交使用独立 reconcile/CAS 入口。

```mermaid
flowchart LR
  Entry[作品详情 / 图源 / 登录恢复] --> Session[共享会话协调与代际校验]
  Session --> Browser[平台 BrowserHost]
  Browser <--> Bridge[Cookie 与站点存储 adapter]
  Bridge <--> Jar[现有生产 Cookie port]
  Jar --> HTTP[插件 / 章节 / 图片 / 下载请求]
  Bridge --> Policy[每源开关与可迁移策略]
  Policy --> Auth[加密 auth 通道]
  Auth <--> Remote[现有 Git 同步传输]
  Auth --> Apply[接收校验与应用 journal]
  Apply --> Bridge
```

## 4. 图源、站点与浏览器请求身份

`SourceSessionScope` 必须包含宿主登记的 source ID、扩展包归属与签名身份、adapter ID/version、允许的 origin 集合、站点账号标识（能可靠获取时）及本机会话 epoch。稳定源 ID 来自现有登记，不能在失败 UI 中再次调用坏扩展 getter。

账号标识不可用时标记 Unknown，不从 Cookie 值推断或将 token hash 当跨站账号 ID；远端导入不得自动覆盖已有不同/未知身份的本地会话。多账号同时合并不在首版，冲突由用户保留本机或使用收到的完整会话解决。

拟扩展 `DesktopBrowserOpener` 为接收完整 `SourceBrowserRequest`，字段：scope、初始 URL、来源 headers、实际 UA、effective network policy 快照、浏览器 profile 引用、purpose（Browse/LoginRecovery）、attempt 和原请求引用。原 URI-only opener 保留在外部浏览器 fallback，不能再被认作自动接线实现。

跨域策略：页面可进行正常 SSO 重定向；初始 Authorization/Cookie/自定义敏感 headers 仅发往允许 origin，不跟随到身份提供方或广告域。HTTP Cookie 的发送仍按标准域/路径/secure 规则。允许 API sibling host 必须由站点 adapter 声明并验证，不把整个公共后缀放进 allowlist。用户手动导航到另一站点不自动扩大原图源同步范围。

profile 从真实 `DesktopPlatformPaths`/Android 实例隔离配置派生；常用、test、preview、恢复实例互不读写。相同站点多源本地按 Android 域共享语义工作；跨设备导出和远端应用只有在所有共享同一会话组的已登记图源开关都允许时生效，避免源 A 关闭后由别名源 B 泄漏或间接改写其会话。界面及清除/撤销确认提示全部关联源并允许一次调整，不能自动改用户开关。

## 5. Cookie 桥与本机会话事务

### 5.1 数据契约

`SessionCookie` 至少保存 name/value/domain/hostOnly/path/expiresAt（空代表 session）/secure/httpOnly/sameSite/partitionKey（有则保留）/partitionKnowledge；`CookieKey` 为 name+规范化 domain+path+partitionKey，hostOnly 为属性且必须保真。未知属性能力不能伪造：不能表示的分区 Cookie 不导出，缺失关键属性的记录标记 NeedsAdapter。

`CookieSnapshot` 包含 scope、revision、读取时间和 `coverage`：EnumeratedDomains 或明确的 URL/path 范围。URL 查询结果绝不能声明覆盖整域。`CookieDelta` 区分 Upsert/ExplicitDelete/Expired/Unknown；空集合本身不证明退出登录。值和账号不得出现在 toString、崩溃附件、Test Mode/HTTP API、SQL 参数诊断或同步进度中。

Android 优先经 `CookieManagerCompat.getCookieInfo()` 并检测 GET_COOKIE_INFO；不支持时保留本地网页登录，接收有完整属性的受支持记录可单独声明能力，导出不降级为猜测 domain/expiry。不得读取 WebView 私有 SQLite 或依靠 root。原生 URL 枚举还会漏掉未知 path，需要组合 HTTP Set-Cookie 观察与站点声明的 URL 集合；覆盖不足时不产生删除事件。

#### RS-03 Android 属性读取端口（只读批次）

`AndroidCookieJar.exportSession` 直接读取同一系统 CookieManager，`NetworkHelper` 的真实受管请求继续使用该 Jar。自动观察只保留 origin/root 和 HTTP 已解析 Cookie 的 path，去除 userinfo/query/fragment；站点声明的 URL 同样拒绝这些敏感部分。观察集合最多64个URL、单path最多2048字符，覆盖只声明实际查询的 `CookieCoverage.Urls`；未观察的路径、被有界集合淘汰的URL及未知分区不产生删除事实。不复制Cookie值到观察表，也不读取WebView私有数据库。

先检测 `GET_COOKIE_INFO`，严格解析系统属性字符串，缺字段、陌生属性、无法表示的分区或同key读取冲突整组返回 `NeedsAdapter`，不影响既有本地网页登录。native序列化的domain无前导点代表host-only，有点代表domain Cookie，不能直接套用HTTP头的Domain语义。依据[当前实测WebView 133的查询实现](https://chromium.googlesource.com/chromium/src/%2B/refs/tags/133.0.6943.137/android_webview/browser/cookie_manager.cc)、[精确分区查找](https://chromium.googlesource.com/chromium/src/%2B/refs/tags/133.0.6943.137/net/cookies/cookie_monster.cc)和[包含nonce的key比较](https://chromium.googlesource.com/chromium/src/%2B/refs/tags/133.0.6943.137/net/cookies/cookie_partition_key.cc)，该URL查询不返回nonce分区，返回的普通分区有标志但没有完整key，须拒绝导出；无标志成员的未分区知识仅限该查询，不证明profile不存在其他分区。更新WebView/AndroidX后须复验相同ART契约。

本批结果是有界系统视图，不是跨URL原子快照；revision=0和随机epoch仅标识reader生命周期，不能作为native变更版本或导入CAS凭据。正式交换尚未开放；冷生命周期的持久patch及恢复门禁见下节，其余本机变更观察和平台能力仍须完成后再接正式交换。当前OkHttp 5.3.2的既有 `Cookie.toString()` 回写已由真实HTTP响应验证保留HttpOnly、SameSite=Strict和path，无需为此新增拦截器。当前同版本API探针证实 `Partitioned` 在既有HTTP解析/重建中不保留，故系统当前属性准确不等于原响应材料完整；本端口尚未接入交换。受管HTTP的Bridge前拒收见下一节；若后续需要更完整的属性来源接线，仍须在Bridge保存时单次消费可信exchange，不能在返回后第二次写值覆盖更新的Cookie。

#### RS-03 Android 受管 HTTP 的原始属性检查

`NetworkHelper` 的两个生产客户端共用同一 `AndroidCookieHttpGuard`、原Jar和EventListener.Factory：首位network interceptor检查最终返回的原始Set-Cookie，cacheHit检查纯缓存及304合并头，均在Bridge保存前执行。任一属性名为Partitioned时关闭响应并抛出不含站点或材料的固定IOException，整组不写入系统CookieManager；普通响应沿既有Bridge单次保存链，不在响应返回后再次覆盖Cookie。Android与Desktop使用同一个纯属性识别策略，并分别保留平台HTTP接线验证；不将Desktop的receipt/清除事务搬入Android。

来源判定限定当前OkHttp5.3.2的精确RealCall类及其公开getClient getter，核对实际Jar、首位guard与同一factory。私有Jar、重排网络拦截器、替换listener及未知调用实现离开这项受管保证，保持原有本地兼容行为；不能据此授予跨端导出能力。此处不保存Cookie值、跨Call receipt或持久taint，不证明历史已扁平化材料和所有插件自建客户端完整，也不补足native只读视图的原子版本。检查对象限network/cache响应头；[OkHttp5.3.2的CookieJar契约](https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp/src/commonJvmAndroid/kotlin/okhttp3/CookieJar.kt)允许trailer再次保存，[HTTP1正文结束实现](https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/http1/Http1ExchangeCodec.kt)会在EOF/close时直接写入这些Cookie。当前raw guard不提供trailer完整属性保证，不能据响应头检查通过授予全部回调来源知识；导入门禁必须另外覆盖这一迟到写入边界。Android反射入口依赖现有app规则 `-dontobfuscate` 及 `-keep,allowoptimization class okhttp3.** { public protected *; }` 保留精确类名与公开getter；本批未增加保留规则，Debug实测不替代Release/R8运行证明。更新OkHttp或改动客户端构造/保留规则时必须复验真实network/redirect/cache/304与派生边界；正式交换与其余导入能力仍待后续任务完成。

#### RS-03 Android 冷生命周期的持久 Cookie patch

`AndroidCookieSessions` 是同一进程/native profile 的唯一协调者；新建Helper/Jar、销毁网页或退出页面都不能重置其历史。真实App在lazy业务DI前执行 `beginInitialization` 关闭门禁，再以 `AndroidCookieSessionJournal` 适配既有 `AndroidSyncSecureStore`；异步读取/恢复完成后才开放。未注册App恢复owner的普通ABI调用只保持本地兼容，不因此取得导入能力。普通Cookie值仍只由系统CookieManager权威保存，pending是加密操作日志而非第二普通Jar，跟随实际Context的noBackup/profile隔离。

本批只支持从未尝试创建宿主WebView的冷生命周期。Activity、ScreenContent保活窗口及popup、隐藏CF和临时WebView都必须在构造前准入；调用destroy不证明整个Cookie store静止，不能解除everCreated。曾尝试创建返回NeedsRestart；Ready期间公开Jar读取、未证明绑定的请求读取以及任意普通Jar保存/删除保持本地行为，但不可逆地使本进程后续导入NeedsAdapter。仅存在外层受管调用不能授予嵌套客户端身份；绑定帧须同时证明单次Bridge读取和对应network/cache来源，缺失或多次读取保守失效；帧本身保留预约至校验完成，并在同一锁内失效及释放，不能因空正文提前callEnd留下准入窗口。普通保存即使发生在受管Call内也不获得导入资格，后续若要放开须另以真实exchange/receipt覆盖迟到trailer等来源；此限制不改变既有本地保存内容。导入、初始化或修复期间真实Jar读取、写入、删除及新网页构造均受阻，UI给出安全反馈。完整受管Call的预约持续到callEnd/callFailed，包含未读body与trailer；未知迟到写入不能借已经结束的响应头重新获得准入。拒绝通过正常IO错误链传递，不能从EventListener提前抛错跳过异步onFailure。

patch限定规范ASCII单host、host-only、非分区、expiry整秒且属性完整的持久Cookie，最多16个显式key、每组8KiB材料（单Cookie最多1KiB）及24KiB序列化pending；超限/不支持在native写入前整组拒绝。被触碰的旧或新材料为session-only时拒绝，不持久化其秘密，也不清除未触碰的本地session。只修改显式key，未知path和未列入的Cookie不作为删除依据。必须拒绝会被URL/native规范化改变身份的域或路径，包括大小写别名、numeric IPv4别名及当前未证明支持的IPv6；不能在读不到旧值后错误补偿为空组。隔离profile若既有 `WebViewUtil.storageAccessible` 为false，端口禁止任何native读写，不能绕过旧Jar的null-manager去访问默认profile；有pending则继续封闭。调用方提供expected native preimage，协调者在真实预约内重读并比较，不同即Conflict零写；这是有限key的值条件，不是将reader的revision0升级为全profile CAS或账号授权。

先耐久Prepared，再在MainLooper等待逐项setCookie完成，flush并读回核验。明确失败且旧native操作已settled时补偿原组；完成新写或补偿都须核验并CAS清除同一pending，不确定则保持RepairRequired，禁止半组会话继续发出。重启恢复旧权威的结果须与原导入Applied区分。调用取消在claim前零写，claim后的有限提交收尾返回实际结果。此端口尚未接正式跨端交换；热网页、domain/multihost、通用session转交、耐久撤销消费及账号组策略仍按RS-03/后续任务收口，不能把本批cold patch说成完整站点同步。

2026-11-17 的[剩余计划](../roadmap/2026-11-16-source-session-remaining-roadmap.md)将这些缺口分开交付：RS-03C/D 建立本机变更及账号失效输入，RS-04A/B 完成保密记录和传输，RS-05A 首先验证受限双向持久 Cookie 链。冷条件不满足时区分待重启与需适配，重启后重新准入，不将已接收认定为已应用。日常热应用仍是必做目标，由 RS-03E 的平台实证决定 RS-03F 的策略，再接 RS-05C；domain/多 host、session-only 和站点存储按代表源的实际材料独立适配。此拆分不放宽现有门禁，不将冷导入或单个 Prepared 恢复点扩充为完整平台保证。

#### RS-03C Android 本机观察契约

RS-03C 已完成 Activity、隐藏 Cloudflare 和共享 WebViewScreenContent／ScreenModel 的观察、清除及退出释放失败承接。成对原生归因在修正测试帧同步后证明原父peer/DOM及零重载保活成立。正式消费者保持 Unsupported；本机观察不等于账号认证、耐久撤销或跨端应用。

未知后台写入保留原两参数 native 提交语义，不增加主线程等待；无法证明完成时序时，整个 profile 的观察返回 NeedsAdapter，覆盖 Domain Cookie 的关联影响，仍记录 dirty。普通本机保存和既有冷准入规则继续保留；不能将这种未知完成当作 settled。

本机观察与 Cookie 值存储分开：`AndroidCookieChanges` 只保存显式声明的单 host、认证 key、读取 URL、操作代次和有界 dirty 元数据；实际材料仍经原 `AndroidCookieJar.exportSession` 从系统读取。观察代次不同于 reader 的 revision/epoch，也不授予导入 CAS 或认证成功权限。账号不能可靠确定时保持 Unknown，普通 HTTP 保存、网页打开/返回和 Cookie 刷新不创建新的登录 epoch。

采集必须携带本次声明及操作代次，在读取前后检查尚未完成的 native 操作和后来的本机操作；失败、过期票据或能力不足不能成为可发布的成功快照。远端应用与恢复也要失效旧采集，但不产生本机 dirty/新登录反馈。此端口尚未实现正式交换；后续消费者仍须复核 source/owner、策略 lease、账号及副作用边界。

注册固定规范化的单 host/key/无敏感 URL，冻结输入集合；关闭再注册会签发新的不透明身份，旧采集不能复活。当前最多64个声明，每个声明保留64个非秘密事件；事件带操作代次和已经核验的明确删除事实，后来的保存不能抹去环中仍保留的删除事实。事件 sequence 只作为消费游标，不是登录 epoch、持久因果 actor 或 native 事务版本，也不能把 callback 完成顺序当账号胜负。非法游标或事件被淘汰要求 rescan；重新采集只能恢复当前值，不能补造已经丢失的明确删除/撤销历史。后续消费者需要完整历史却遇到缺口时必须暂停该 scope 并保留缺口，不能按当前存在或缺席猜测撤销结果。

明确删除只接受宿主已经执行的精确声明 key 操作，并等待系统 callback 与 native 读回确认。普通 URL 删除的数量不是成功删除证明；过期、401、未覆盖 path 或普通空读取也不是整组 Revoke。宿主清除可补充删除已声明认证 key 的精确 path，未声明 Cookie 保持既有清除语义。网页仍沿 Android 即时 native 保存语义；返回只通知重新采集，取消不能撤回已经提交的本地登录。

Android 内置网页的“清除此站 Cookie”在系统支持 `GET_COOKIE_INFO` 时，按当前网址可见的原生 domain、path 和 host-only 形态逐槽过期，等待系统回调后复读验证。清除期间按观察到的共享父域与并发写入仲裁。分区 Cookie、邻站的 host-only Cookie 和当前网址以外的未声明路径保留原值。遇到无法解析的原生属性时提示清除失败。缺少 `GET_COOKIE_INFO` 的 WebView 沿用原普通 URL 清除能力，无法确认共享父域和路径上的精确删除。

原生释放由真实 App 安装的 `AndroidCookieWebViewReleases` 使用既有 ProcessLifecycleOwner.lifecycleScope 在 Main 执行，按实际 peer identity 保留未释放资源；共享页面 owner 包括已 pop 但 destroy 失败的 child，临时 detach 的父页保持原 peer。一次周期含首次最多3次尝试，后续间隔250/500ms；耗尽仍保留引用/Busy，真实 App.onStart 仅为未释放项重新开启有界周期。页面 scope 结束不会丢弃队列，全组释放成功才结束 visit。普通 stopLoading RuntimeException 仍继续 destroy，致命 Error 传播；成功回调只交付一次。

此队列仅为进程内资源所有权，不复制 Cookie 值、不新增磁盘日志。持续原生故障可能保留资源直至后续前台重试或进程结束，不能以假成功解除观察屏障。destroy 返回成功只表示该次资源释放完成，不证明原生 Cookie 写入静止，也不重置 everCreated/未知 writer 历史或恢复冷导入资格；冷接收时序与日常热应用须由 RS-03E/03F 分别验证。

#### RS-03E 平台应用可行性研究（2026-11-17 至 18 日）

本轮从 `164b5f7d60` 开始，仅研究冷接收时序与一个 multi-profile 代次隔离候选，不改变当前 production 端口。结论是冷接收存在有条件窗口，热profile隔离原语成立，但命名身份耐久恢复/删除尚未建立；冷/热正式交换均未接线。真实 App 在导入 lazy DI 前关闭 Cookie 访问，再异步恢复 native journal；随后启动既有同步调度。`SyncPanelController.submitPassword` 使用 `SyncSpaceCrypto.unlock` 解锁，已保存空间材料通过安全存储读回；这些操作本身不构造网页。同步专用 `SyncHttpClient` 从 production client 继承网络配置，但清除图源拦截器并禁用 Cookie Jar/缓存/重定向；事件监听仍继承，须用实际请求完成后的准入探针验证，不能仅凭这个 builder 推断冷窗口存在。

当前正式 `SyncRuntime` 在安全存储读取、账号/仓库核验后才调用 source-session stage，默认 `SourceSessionExchangePort.Unsupported`。本轮的未来 inbox 边界探针不能替代 RS-04/05 的真实接收接线。冷窗口的必要条件是该进程尚未发生不安全 Jar 访问/普通写入或任何宿主网页构造，条件覆盖整个 native profile；用户等待解锁时可以发生其他业务活动，最终应用时仍须重新准入。默认 UA 是偏好中的固定值，普通 NetworkHelper 创建不必构造 WebView；显式调用 inferred-UA 的临时 WebView 同样关闭冷准入，不能只统计可见窗口。

唯一热候选用 native profile 隔离旧页面/响应与新会话，研究 adapter 不另存 Cookie 值。项目固定 `androidx.webkit:webkit:1.12.1`，本地 AAR SHA256 `18a0a51ad129e0c8563f031d46c8a7e61169f56ae84e562a0d75686941262111`；不升级依赖。官方 [Profile](https://developer.android.com/reference/kotlin/androidx/webkit/Profile) 提供各自 CookieManager/WebStorage，需检测 MULTI_PROFILE；[WebViewCompat.setProfile](https://developer.android.com/reference/androidx/webkit/WebViewCompat#setProfile(android.webkit.WebView,java.lang.String)) 必须在除 attach 外的操作前选定，已导航网页不能原位换 profile。既有默认 CookieManager 调用仍针对默认 profile，不能把研究新 profile 请求200当成现有 Jar 已接线。ProfileStore 删除还受活网页及进程内已加载资源限制，部分磁盘删除异步；研究只清理本轮命名资源并保留实际结果，见 [ProfileStore](https://developer.android.com/reference/androidx/webkit/ProfileStore)。

研究判定同时要求旧 JS/真实迟到响应隔离、请求绑定而非完成时取动态指针、失败不激活新组、原本地登录仍可用，并检查 localStorage/其他登录保全。即使隔离原语成立，scope 到 profile 的耐久路由、既有默认 profile 的迁移、旧页面反馈/重开和扩展兼容仍须分别建立 production 契约，不据此勾选 RS-03F。

本轮 ART 实证（API36/x86_64，WebView 133.0.6943.137；最终协议复验与收尾见路线图）：

| 问题 | 实际观察 | 可支持的结论 |
|---|---|---|
| 解锁/安全存储/同步 HTTP 是否必然消耗冷准入 | 真实 App/DI 中，production material codec + AndroidSyncSecureStore + 实际密码解锁/AEAD 往返后，专用同步请求200；原生已有sentinel却未出站，响应Set-Cookie未回写；随后有限patch Applied、真实production managed请求新组200 | 存在有条件的冷接收窗口；不能替代正式inbox接线或保证用户等待期间无其他活动 |
| 旧网页与未读HTTP是否能污染固定的新profile | 新profile实际网页请求使用精确新组200；随后旧页JS可写标记、迟到网页Set-Cookie、production未读body的trailer均到达default，新profile请求仍200 | 该provider的native profile能隔离这三条旧writer；不是destroy后的静止证明 |
| 只在完成时读取当前profile指针是否安全 | 研究adapter发出旧请求后换指针，读取真实trailer将旧值存入新profile，新组请求401；重播种后200 | response保存必须沿用request取得的profile身份；这是被证伪的研究设计，不是现有production漏洞 |
| 失败与本地保全 | 非法Domain原生set callback=false，新profile401，原default登录仍200；default另一host登录200、新profile同host401；localStorage只在旧profile，已加载旧页setProfile抛错 | staging失败可以不触碰旧store；全局换成空profile会丢失未迁移本地状态，不能做透明全局替换 |

当前未实现耐久profile激活或scope路由；生产Jar固定默认manager，Activity/共享网页/隐藏CF也没有本轮profile切换。可继续评估单声明host/scope的新旧代次路由、默认profile保留未迁移站点的方式，但跨host导航、共享Domain、session-only、站点存储以及扩展直接使用默认CookieManager均无本轮支持证明。研究固定UA与production provider一致、HTTP adapter继承production nonCloudflare builder的网络配置但移除原guard并直读native；它只证明Direct loopback当前环境，不覆盖代理、真实站点或适配器完整性。

跨进程是本候选的明确未通过边界。当前133 provider在新进程中不枚举本轮命名profile，非创建 `getProfile` 返回的wrapper在取得CookieManager时发生内部NPE；直接delete返回false。默认Cookie只读、无导航默认WebView构造、拆分Main调用并推进主队列idle均未消除该现象，失败日志保留。固定已安装APK不重装后，按同一名字getOrCreate能观察到此前的固定材料；这不证明同一命名身份与native存储目录的耐久关联已经成立，也不能据此启用正式恢复。协议探针允许报告这个能力限制，runner结束成功不等于恢复能力通过。

精确 [Chromium 133 ProfileStore](https://chromium.googlesource.com/chromium/src/+/refs/tags/133.0.6943.137/android_webview/glue/java/src/com/android/webview/chromium/ProfileStore.java) 及 [AwBrowserContextStore](https://chromium.googlesource.com/chromium/src/+/refs/tags/133.0.6943.137/android_webview/browser/aw_browser_context_store.cc) 源码表明，name/path来自native PrefService registry，枚举并非只列已加载实例；创建还更新profile序号与path，Cookie读回不能单独充当注册元数据及其name/path关联的耐久回执。AndroidX1.12.1 wrapper只是委托boundary。上述源码事实不足以单独解释本次registry差异；不把它归因为flush、包替换、某个等待长度或已证实的平台数据丢失。

清理必须直接对本轮确切name尝试delete，不能因枚举缺名跳过后宣称删除。不能确认逻辑profile删除时，研究仅在已取到的native manager中精准过期本轮认证key、flush并读回，保留“profile元信息可能残留”的状态，不删除原生目录、不清默认/其他profile，也不声称全profile为空或磁盘已擦除。后续重放须保留这一前置条件。

决策：先按既定顺序继续03D、04A/B及05A的有限冷链；03F仍是必做，不能用冷链取代日常热应用。03F在production实施前增加60–90分钟的单一恢复闸门：用真实跨进程ART建立name→native存储身份的稳定关联、非创建/等价安全重开与确切退役删除条件，或交付被否证的条件和最小方案调整。没有通过不得假定profile路由可耐久激活。通过后，持久选择/Prepared激活、全Call绑定和网页/本地保全三个实现面的条件预算为8–12小时；闸门合计9–13.5小时，均不是本批授权或已承诺工期。

#### RS-03C-R 本机观察的两个边界修正（已完成）

1. **并发清除按实际影响范围仲裁。** `AndroidCookieJar.clearObserved` 从 IO 切回 Main 前后都会询问 `AndroidCookieChanges.current(op)`。当前实现比较进程最后一次操作序号。A 站开始清除、B 站随后保存 host-only Cookie，A 即可在首次原生删除前收到 IOException。宿主页会显示清除失败。在两个无公共域的站点上，B 的操作不应撤销 A 的本机动作。同域 Cookie、来源未知和全局清除仍按可能相交处理。实现时保留全局单调序号作事件身份，另在 pending 操作上标记被后续**可能相交**操作取代；限定索引容量，结束时回收。只有仍有效且精确读回缺席的声明 key 才能作为删除事实。普通来源未知时保守处理。
2. **按不同 host 计数。** `webViewNavigation` 目前先判断集合已有 16 项，再尝试插入。页面开始和历史更新都可能重复上报同一 host。达到 16 后再次访问集合内的 host 就会置进程级 unsupported。容量检查只对新 host 生效；真实第 17 个不同 host 沿用现有超界处理。集合内重访仍正常推进导航代次。

第一项用两个互不共享 Cookie 域的本地站点，挂起 A 的清除，在 B 的受管响应保存 Cookie 后恢复 A。核对 A 的系统 Cookie 缺席、B 的值仍可用、删除事实属于 A；另在 A 注入较新写入，验证旧动作被抑制。第二项复用生产观察对象，对照 16 个不同 host 后的重复通知与第 17 个不同 host。保持现有进程级能力边界，超界负例放在隔离进程或已有隔离测试环境中。

### 5.2 合并算法

1. 开浏览器前在短锁内记录生产 jar 基线 B 与 scope revision，锁外播种平台 Cookie store；播种完成后才发起首个导航。
2. Desktop浏览器导航完成及返回前异步读取快照 W，记录完整性；导航时仅更新本次 attempt 暂存，不提交生产 jar。用户返回应用时才执行下面的合并/提交步骤，Desktop普通 Browse 和 LoginRecovery 一致。与 B 比较得到浏览器确实修改的 key 集合；仅在覆盖完整且原 key 可确认消失，或原生删除事件明确时生成 delete。
3. 取得最新生产状态 C。W 未修改的 key 沿用 C；W 与 C 同改一 key 且值不同则冲突，重新采集/重试，不按墙钟时间强盖。scope 被清除或 epoch 改变时旧快照整体拒收。
4. 校验域、属性、大小与版本，用 CAS(expectedRevision) 原子提交新快照及变更序号。持锁部分仅有限本地工作；网络验证、浏览器线程等待不能持锁。
5. 主存提交成功后平台投影回写；失败时标记 NativeApplyPending、暂停同 scope 后续导出/请求恢复，重试幂等回写。Android CookieManager 无跨 Cookie 原子事务，使用 scope 应用屏障+journal/补偿，不能把多次 setCookie 叫作原生原子提交。
6. 对受管请求提供一致的提交屏障，已发出的请求不追溯修改。失败保留旧可用组；无法完整回滚时进入 RepairRequired，禁止将半组会话视为成功。重启先完成此 scope 的恢复，再解除屏障。

现有 `commitAuthenticatedSession()` 的“完整集合替换”语义和测试保留；新增 `applyDelta`/reconcile API，不静默改变旧方法使已有登录恢复全绿但行为漂移。source-local/session Cookie 的存活期限保持原语义，不补一年有效期。HTTP Set-Cookie 回写也经过同一 mutation/revision 链，浏览器投影和远端应用带 origin，不能再作为本地新登录无限上传。

Android本地WebView保留上游系统CookieManager即时生效语义，不能假装导航采集前没有发生本机变更。该平台将原生已提交事实送入revision/变更观察；共享reconcile用于带完整属性的导入与并发保护，不另建Android第二套网页Cookie权威。取消只阻止尚未提交的导入/ticket和原请求重试，不能撤回系统已经保存的网页登录态，UI须明确此平台差异；不以失败回滚删除用户既有WebView会话。Android受管请求和远端应用的屏障需覆盖真实CookieManager读写与已提交观察，不能只锁宿主镜像。

现有 Desktop CookieJar 的本地 JSON 格式不是加密保险箱。首版不重构所有历史 Cookie 存储；新建 auth outbox/inbox 的秘密必须是空间密钥加密 blob 或安全存储引用，不能增加明文副本。插件令牌需要本地持久化时复用平台安全存储，不能因加入同步而扫描/复制整个 Preferences。

#### SB-02 当前已接入部分与恢复边界

共享 `CookieCoverage.FullDomains` 指明确的 Cookie domain、包含该域所有 path，不隐含任何子域；`Urls` 结果不能据缺失生成删除。UNKNOWN 属性表示原 API 已丢失信息，不能伪造成 UNSPECIFIED；保留已有 UNKNOWN 记录允许，但浏览器新增或改变的 UNKNOWN 记录拒绝导入。公共后缀、域规范化与父域校验复用 OkHttp 的公开 API。

Desktop Jar 的 v2 JSON envelope 将持久 Cookie、SameSite 知识、revision、清除代际和最后 mutation origin 一次替换；读取旧 domain-map 格式，session Cookie 继续只驻内存。旧完整集合接口不改变语义。HTTP、手工操作、清除、旧完整提交和新 CAS 共用 revision 链；epoch 包含本次 Jar incarnation 与相关域清除代际，因此旧进程快照及清除前快照不可重新应用，无关域清除只推进 revision。CAS 在短本地锁中复验 revision/epoch，并复用共享导入校验；不在锁内等网络或 COM。

清除源 Cookie 保留既有 host/子域存储桶清理，同时按 Cookie 实际域删除可交付该站点的共享父域记录，避免 CAS 改变桶后漏删。计数仍为受影响桶数，不改为 Cookie 个数；实际被删父域也推进同一清除代际，相关 sibling scope 的旧快照同时失效。已有普通写入仍沿用尽力持久化语义，不能把所有操作描述为持久事务；域清除代际最多保存 4096 项，超限将当前清除序号提升为全局屏障并清空域表；这可能保守地失效无关旧快照，但不删除无关 Cookie，也不通过淘汰复活旧快照。全局清除同样清空域表；序号耗尽在删除前失败。旧超限元数据读取时提升屏障，不能丢掉既有最大代际。

Desktop runtime 初始化时把 Android 兼容 ABI `CookieManager` 绑定到生产 HTTP 的同一 Jar；扩展自建 CookieJar 只有经过此 ABI 才参加。每个绑定实例固定原 profile，关闭后拒绝新的调用，缓存的旧实例不能改写替换 profile；已准入的有限操作可在旧 Jar 完成。无 runtime 的兼容实例仅保留独立内存，不向后来绑定的生产 profile 自动迁移。

Desktop apply 恢复采用独立、有限大小的 Prepared marker 与主 Jar 同次原子保存的 operation receipt；marker 只含 opaque operation/scope/projection 引用、域和阶段，不保存 Cookie 值。主 v2 envelope 的可选 receipt 记录 operationId、committedRevision 与 pending，持久 Cookie 仍只保存在原 Jar 文件，session-only 材料只驻 RAM。Prepared 前须有与当前权威组一致的有效持久基线；写盘或补偿无法确定时保留 RepairRequired。重启严格读取唯一主存，不能将缺失/损坏文件按空组解除门禁，也不能仅凭全局 revision 断言某次操作已提交。恢复当前有效组不等于宣称原 attempt 成功；receipt 的 operationId 才证明归属。

`CookieApplyTransaction` 只串行一个 profile 的工作流；同步 store 操作退出 Jar/文件锁后才调用 suspend projection。Mutex 和 IO 排队都未 claim，必须在真正进入有限 prepare 前检查原 caller 取消与 owner 有效性；进入 prepare 后用不可取消的有限工作等真实结果。投影失败/能力不足保留待应用状态；finish 在短锁中复验当前 revision、epoch、operationId 与完整组，过时结果不能解除门禁。旧 complete-session 保持完整替换及单次主文件原子提交，明确 master-only 的 receipt 为 pending=false，随后只清 marker，不伪造 native 已应用。

Desktop 的整组应用可以登记一个附加材料参与者。Cookie 恢复记录保存参与者 ID，附加材料由参与者按同一操作 ID 自行保管。原生 Cookie 投影成功后，事务仍保持受管 HTTP 门禁，根据 Cookie 主文件是否已提交通知参与者确认新材料或补偿旧材料。参与者必须从耐久暂存幂等结算，返回失败时保留恢复材料。缺少参与者、结算失败或结算期间参与者或原生投影换代时，当前结算不能解除门禁。重启后须登记同一 ID 的参与者才能完成恢复。带参与者的待应用主文件使用格式 3，防止旧版本忽略参与者后释放门禁。普通 Cookie 写入和已经结算的主文件继续使用格式 2。

固定签名的 CCC 扩展在原 HTTP 拦截器入口复核加载器的登记状态。即使应用已有缓存的旧客户端，扩展正常替换并关闭旧加载器后，该客户端仍会在网络前失败。替换前已发出的请求沿原生命周期结束。网页归还仍须在 Cookie 门禁期间协调 CCC 请求、结算令牌并发布新插件实例。

CCC 的加密暂存只在实际取得提交权并写入 Cookie 准备标记后执行。暂存失败或期间重启时，以 Cookie 主文件的提交证明决定补偿。生效令牌继续使用原安全存储键，同一配置中的正式写入都经过 Cookie 门禁。进行中操作在独立密文槽记录前像和目标，目标读回确认后压缩为只含操作标识、判定和指纹的密文收据。重复结算据该收据复验，补偿不能覆盖较新的令牌。

Desktop 的单配置实例注册同一个 CCC 请求门禁和恢复参与者。待应用记录会阻止固定签名扩展的请求准入，覆盖扩展客户端实际访问的所有站点。整组待应用期间，Cookie Jar 也拦截先前已发出请求的迟到响应写入，保护作用域、已登记域和可送达该作用域的父域。恢复先在有界等待内排空已准入请求，包括未读完或未关闭的响应体。随后在扩展安装和卸载的同一生命周期准入内结算安全存储并刷新已验证的 CCC 插件。Cookie 事务在新实例发布及旧实例退出后才放行。请求仍占用、插件未安装或替换失败时，恢复保持待应用并可重试。

固定 Android CCC 1.6.4 APK 构造并缓存自己的客户端。装载器核对 APK 完整摘要、当前签名、包与版本、图源 ID 和类加载器后，在注册实例对外可见前包装原惰性客户端。派生链保留原拦截器、CookieJar 和传输设置。每次新请求在首个拦截器按当前可信安装对象复核。加载、卸载或替换使旧对象失去准入，已缓存的客户端也执行同一复核。固定产物无法完成接线时报告加载兼容错误。派生客户端使用进程内的 CCC 门禁。Android 与 Desktop 共用同一份响应体所有权实现：请求在身份复核前占用计数，取得响应头后继续持有，直至响应体读取到 EOF、关闭或读取失败。身份复核在计数锁外进行。关闭后拒绝新请求，等待超时或取消时保持关闭，可继续排空。清除、导入及恢复的调用者须串行持有事务权并决定何时重新放行。Android 主进程启动后，从当前配置的加密安全存储读取专用清除槽 `source-session.android.ccc-clear.v1`。确认记录不存在前，固定扩展继续拒绝新请求。存在记录、读取失败或读取取消时保持拒绝。通用 Cookie 日志必须先恢复，首次失败后，公开重试成功时仍执行同一个启动步骤，之后才开放受管 Cookie 和浏览器。原 Cookie 导入日志会在恢复时写回旧 Cookie，清除意图使用独立槽。

Android 内置网页按当前实际地址识别 CCC 的固定 HTTPS 来源。清除菜单先显示本机影响范围；取消时保持登录材料，确认后写入加密的 `confirmed:` 意图并关闭网页，用户在下一次启动完成清除。意图只保存随机操作标识和有界的编码路径。入口要求固定签名 APK、当前可信登记及默认 WebView 路由。没有完成清除前，固定插件及内置网页继续拒绝访问该会话。

冷启动在通用 Cookie 日志恢复后取得短生命周期的原生所有权。先对站点首页和确认页面读取 Cookie 属性，仅删除可证明为当前主机专用的确切域、名和路径组合，等待原生回调、flush 和读回。父域 Cookie、该覆盖外的路径及历史 profile 中的数据无需随本次清除而改变。命名活动 profile、属性无法证明、插件缺失或代次失效时，清除等待下次恢复。原生 Cookie 和网页键的非阻塞提交都在当前插件安装代次的授权下发出。

网页键清除在默认 WebView profile 的固定 HTTPS 来源运行。静态离线文档通过随机标记及原生 URL 核验后仅删除四个声明键，再用新视图核实四键缺失。旧的 `site-storage:` 与 `site-storage-cleared:` 记录仍只续做这一阶段并保持待处理。对正式确认意图，两处原生存储都读回通过后，才重载同一固定签名 APK，并等图源目录注册新实例。清除记录删除前后均核对同一次发布。记录删除后若发布已变化，当前进程保持拒绝并尝试恢复意图。恢复重新执行同一组删除与重载。WebView 提供的是可见状态读回，暂无公开的精确落盘确认。当前行为是本机清除，网页归还和整组双向交换另行接入。

Desktop CCC 请求准入读取当前进程已发布的事务状态。生产启动通过配置目录的实例锁授予单一属主。多个进程绕过启动入口同时直接操作同一配置的情形，仍需要单独设计持久请求准入。

Windows CCC 网页归还要求源对象仍是当前固定签名登记，网页来源严格为 `https://www.creative-comic.tw`。内置网页只识别固定插件对已知受管拦截器的改动，并复用原网络上下文对代理、DNS、TLS 和 CookieJar 的严格核对。`accessToken` 由原生受限读取获得。

Android 和 Desktop 共用固定 HTTPS `/member` 账户证明。宿主在发送前选择已核验的传输路由，并在采用账户证明前复查路由与操作代次。请求隔离 Cookie、缓存、认证回调和重定向。同一个证明最多发出一次 HTTP 请求，响应体在读取时限制为 16 KiB。服务端明确返回的 `data.id` 确定账户，JWT 只判定到期。重复 JSON 键、解析超限或无效响应均拒绝。当前 Desktop 网页归还调用共享实现。Android ART 已用回环 TLS 验证同一实现，Android 网页归还和整组交换尚未接入。

Android 固定 APK 自行从默认 profile 缓存令牌及其派生材料。已有内置网页的回退只报告 Cookie 观察并释放网页，无法作为 CCC 的提交点。受管归还需要在默认 profile 以外打开候选网页。候选使用独立的生命周期，关闭它不能触发普通 Cookie 归还或同步。事务持有期间须绑定顶层来源及插件登记代次，验证取值、账户和候选 Cookie 组后才暂存清单。正式应用期间须阻止旧扩展请求，完成既定材料的原生读回及插件换代后才开放新会话。

独立 Android profile 的创建与回收需要持久所有权。目前项目使用 AndroidX WebKit 1.12.1。绑定命名 profile 必须先于首次读取配置或网页操作，失败时终止候选。已加载的 profile 即使关闭视图也可能无法在本进程删除，回收须在冷启动且尚未装入该 profile 时执行。候选创建前记录精确标识。取消仅释放有归属的网页并安排回收，这一操作的作用域限于候选 profile。回收失败的候选保持不可访问，待下次进程重试。[AndroidX ProfileStore](https://developer.android.com/reference/androidx/webkit/ProfileStore) · [AndroidX WebViewCompat](https://developer.android.com/reference/androidx/webkit/WebViewCompat)

候选回收须先在原生名单中找到所登记的名称，再执行删除并检查该名称已经消失。名单缺失时保留登记，等可证实的回收路径。WebView 133 从偏好文件 `pref_store` 中的计数器分配编号目录，创建例程仅保证相应目录存在。凭据进入候选前，需要证明该 profile 与上一次进程可能遗留的编号目录隔离。按现有 WebView API，实际删除与应用记录结算之间的中断也需要单独复验。[WebView 133 偏好存储](https://raw.githubusercontent.com/chromium/chromium/133.0.6943.137/android_webview/browser/aw_feature_list_creator.cc) · [目录分配](https://raw.githubusercontent.com/chromium/chromium/133.0.6943.137/android_webview/browser/aw_browser_context_store.cc) · [目录创建](https://raw.githubusercontent.com/chromium/chromium/133.0.6943.137/android_webview/browser/aw_browser_context.cc)

账户检查前不写入安全存储。检查返回后及事务实际暂存前，用原宿主、frame、文档代次复验键值。复验不能证明同一文档内键值曾改变后又恢复。当前准入只接受初始网页、本机和提交前再次采集的 Cookie 整组均与打开时一致的情况。站点材料组的必要 Cookie 和刷新机制验证后再扩展。待应用恢复只认本次操作，旧组补偿不会触发登录成功。CCC 的跨设备导入仍需完整材料契约。

CCC 固定网页脚本使用 `refreshToken` 刷新 `accessToken`。站点退出同时清理 `accessToken`、`refreshToken`、`userId` 和 `isTaskSign`。实现本机清除时须删去这四个声明键，保留同源邻键及其它来源。脚本证据可以界定这四个本机键，真实登录的响应 Cookie 和服务端撤销范围需另取证。 [CCC 固定网页脚本](https://www.creative-comic.tw/js/app.3733dbea.js)

含附加材料的 Cookie 清除复用原有确认快照与清除栅栏。领取提交权后，先持久化带参与者标识的清除意图，再暂存附加材料。主存提交后完成原生投影和参与者结算。主存提交失败时按旧组补偿，提交后的中断按同一操作续做。恢复之前保持受管请求门禁，不用普通空快照覆盖清除策略。

Windows CCC 的清除确认明确列出本机登录数据的影响。关闭旧网页宿主后，专用隐藏 WebView2 宿主先建立本机拒绝代理，禁用页面脚本及直接回环绕过。代理只拒绝，不建立上游连接，直至原生核实浏览器进程退出。宿主只接受固定站点的清除文档和四个声明键。每次删除与校验都核对同一个顶层文档、来源及代次。最后用绑定该 frame 和代次的唯一隔离上下文核对四个固定键是否都已消失，仅接收布尔值。同源其他键和值不参与校验。清除记录使用独立的 `creativecomic.clear.v1` 标识，沿用既有密文槽。主 Cookie 文件提交后才删四键，读回确认后，再清安全存储并替换旧扩展。途中失败保持原操作待应用。下次打开图源网页时，在普通路由配置判定前用固定拒绝代理续做；成功替换插件后，旧图源实例不能继续本次打开。

门禁覆盖实际 Jar 请求准入与相关共享父域，不追溯修改已经发出的请求。已在途响应可更新当前 authority；若新增共享父域，需在同一有限持久链扩展受影响域，不能漏掉 sibling。无关域回应仍须可更新，跨实例写入先在短 journal 锁中重读 authority 并保留 pending receipt，不可用旧 RAM 覆盖其他 scope。RAM/disk 漂移不是回放最初 proposal 的许可；特别不能复活已被 HTTP 更新/删除的 session，无法确定完整组时必须封闭并恢复。

每个 `DesktopNetworkHelper` 只创建一个 `DesktopSourceSessionApplier`，DI 返回同一对象。仅登记已经打开的同 profile projection port，正常启动和读取 ID 不初始化引擎。每次登记的 lease 独立可撤销；原生实际执行准入和返回后的 resolver identity 均复核，关闭后未 claim 的旧任务零写入。当前 Windows port 精确替换/核验 scope，失败可能留下部分原生组，不能据逐项成功宣称原生原子事务；重试与重启恢复均在屏障内完成。

属性知识与值分开保存：SameSite UNKNOWN 与显式 UNSPECIFIED 不等价；partitionKnowledge 的 UNKNOWN/UNPARTITIONED/PARTITIONED 也不由空 partitionKey 猜测。旧 JSON 缺字段时保持 UNKNOWN；浏览器新增或修改记录必须有完整知识，未改旧记录可以保留。裸 OkHttp Cookie 回调保留可证明的非空 SameSite，但不能证明未分区。raw ABI 可证明原始属性；HTTP 调用内兼容 ABI 可能收到 Cookie.toString()，故保持未知，不能由重建字符串补出分区知识。

受管 Desktop HTTP 用首位 network interceptor 观察最终原始头，cacheHit 观察真实缓存或 304 合并头；Bridge 的 wrapper 仍只写一次 Cookie 值。每次写入签发不持久化的 opaque token，返回到 application interceptor 后按对应 exchange 次序、URL、状态与原始头确认来源，再仅对仍持同 token 的记录升级元数据。并发后来写入不能被旧响应覆盖。每 Call 最多 32 个 exchange、64 KiB 属性头，溢出或改写链路保持未知；Call tag 持有上下文，finally 清除载荷，不建立全局 Call 表或线程池。受管原始响应包含不支持的 Partitioned 时整批拒绝，不先保存普通成员。

OkHttp 5.3.2 缺公开 Call.client，本 adapter 仅对精确 RealCall 类使用公开 getClient getter 核验实际 CookieJar 与首位 network interceptor 身份，不访问私有字段或 setAccessible。更新依赖、替换实现、重排首位拦截器或自建 Jar 后无法核验时，原 HTTP Cookie 行为继续但属性知识不提升。此兼容点需随 OkHttp 升级复验真实 redirect/cache/304 与降级测试，不能把 EventListener 的早期 responseHeadersEnd 当最终头。

Windows ABI 6 仅通过固定 Storage.getCookies/Network.setCookies/Network.deleteCookies 操作补足 WebView2 Cookie API 缺失的 UNSPECIFIED 与 partition 元数据，不暴露任意 CDP。每 host 用保留 .invalid 域的随机 nonce 会话 Cookie 探测 schema、属性往返及精确删除，清理读回成功才启用；不依赖 runtime 主版本猜测。完整采集保留 base revision/epoch 与明确 FullDomains，遇到分区、opaque 或未知 schema 整组 NeedsAdapter；投影遇到未知知识返回 Unrepresentable 并保留门禁。各平台 production 接线仍按后续任务收口；Android authority/应用协议由 SB-04 对接，不建立第二套普通 Cookie Jar。v2 envelope 与 marker/receipt 不增加明文 SQL 或 Cookie 秘密副本。

#### SB-03 当前接线与取消边界

Desktop 普通 Browse 与 LoginRecovery 共用每 profile 单实例 `DesktopSourceBrowserController`，由现有 DI owner 创建并在网络 Helper 关闭前收尾。全局窗口 owner 保留组合到原生关闭；应用锁隐藏网页，主窗和网页分别应用截图保护。普通入口不持恢复 ticket，也不自动刷新查询。Recovery 固定原 Source 对象、稳定 ID 和原 coordinator action，已终态 ticket 不能回落普通 Browse 导入。

零搬运网 1.6.2 的 Windows 适配支持已核验哈希的历史安装和验签安装的已知版本。加载器核对制品、提供者及实际客户端。扩展继续用自己的 OkHttp 拦截器处理换域、缓存和压缩。浏览器访问已解析的同源网页，并使用当前图源的 UA、代理和受管 Cookie。

Windows 普通网页入口根据扩展实际公开的 OkHttp 客户端选择会话。普通扩展使用同一 CookieJar 且代理、DNS、TLS 配置匹配时，可以在网页和请求之间传递站点 Cookie。扩展的 API 拦截器继续仅处理扩展请求。网页只接收获准发往对应来源的请求头。E-Hentai 的论坛是单独核验的 Cookie 域，CopyManga 的 API 使用独立登录凭据，哔咔的 API 使用专用 DNS。它们的已核验制品有站点级适配，API 私有请求头不会发给网页。其他自定义 Jar 或 DNS 仍可退回按源隔离的浏览器；该模式显示范围，保留自己的浏览数据。登录恢复沿用原 ticket 和严格的客户端检查。

漫画柜、漫画人、漫画屋和再漫画的原插件会把作品详情链接到不同于图源首页的站点。Windows 按已验证的插件制品和完整 HTTPS 目标来源识别这些网页。详情窗口返回和清除都只操作目标站点范围，API 私有请求头不会随网页导航发送。拷贝漫画另从原插件读取当前配置的网站入口。复验新制品时需分别用 `source.baseUrl` 和原生 `getMangaUrl` 生成的目标跑 Cookie 回写与清除。

Windows 投影按名称、原始域形态和路径逐项删除已知的未分区 Cookie。原生端等待该删除操作的完成回执，再写入目标集合并读回确认。跨域站点的清除只有在所有目标域均确认后才会结束事务。引擎未确认时沿用既有待恢复日志与精确重试。

拷贝漫画签名版 1.6.87 的 API 不使用 CookieJar。Windows 在原插件启用登录、指定站点与 API 均匹配时，为其授权拦截器提供当前网站的访问令牌，沿用原插件的授权格式。用户原有的有效手填凭据优先。网站令牌按请求读取；网页登录返回后即可使用，清除对应站点 Cookie 后即失去该来源的授权。插件区分拷贝和热漫，收到 401 后只记录被拒网站令牌的摘要，重新登录产生不同令牌后可再次使用。独立测试账号的官网 `token` 是 `.copy4000.com` 根路径约 30 天的 Domain Cookie，站点没有设置 Secure 或 HttpOnly。浏览器和本机存储保留原属性，API 授权仅发往已核验的 HTTPS 来源。

拷贝漫画原生凭据收到可归属的 401 时，Windows 也会记录被拒值的摘要。插件留下过期标记后，后续网页登录获得的不同值可生效。升级前留下且无对应摘要的过期标记需经原插件重新登录。

Android 对固定签名的 1.6.87 原包及其 `www.copy4000.com` 网页、`api.copy4000.com` API 配置复用“启用登入状态浏览”。用户可先开启，再从作品详情进入内置网页登录，也可在收到网站会话之后开启。宿主设置保留插件的手工账户入口，开启时直接使用当前网站会话，免于通过原 V2 WebView 把 Cookie 复制到插件偏好。其他站点配置和无法读取完整 Cookie 属性的 WebView 继续使用原插件设置。

装载器核对原 APK 摘要、当前签名、源 ID 和原客户端布局后，只在发布前包装该源的原授权拦截器。网站授权按请求读取同一原生 Cookie 存储的精确 `.copy4000.com` 根令牌，仅向配置匹配的 HTTPS API 原点发送，并禁用该请求缓存。拦截器将原插件授权与网站授权分别交给各自分支，网站 API 返回 401 时只在进程内保留被拒令牌的摘要，换发不同令牌可直接使用。现有插件凭据及 V1 登录继续使用原拦截器。关闭登录开关或清除网站 Cookie 会停止后续网站授权。

Android 默认优先使用原插件的非空令牌槽。V1、历史 V2 和手工输入共用该槽，因此现存值及旧 `expired:` / `error:` 标记继续按原插件方式处理。持有旧值时可在原设置显式选择“使用拷贝漫画网页账号”。使用网页账号期间，网站令牌失效或清除后按访客浏览；关闭该选项后恢复当前原插件账号。网站授权的 401、账号选择和网站清除均保留原插件令牌，切换可撤回。原包的 V1 输入框清空动作只处理输入文本。

原生返回交付 `BrowserPreparedCommit`，只有显式 opt-in 的 consumer 可以使用；既有 Cloudflare guarded committer 与 legacy Completed 保持原义。交付 Prepared 不代表取得提交权，`CookieApplyTransaction` 在真实 IO 准入、有限 prepare 之前才执行 claim。排队期间的 caller 取消、ticket 超时或 Source 替换仍可撤销；claim 后等待真实保存结果，取消返回 false，不能伪报已退出。取消未提交网页登录按当前权威 C 清理原生 scope，不回放打开时 B，也不解除既有 durable pending 门禁。无法无损投影旧 UNKNOWN 属性时只丢弃 native scope，下次首航仍先恢复和播种。

Windows 普通浏览允许旧主存 Cookie 缺少 SameSite 或分区知识。打开时向 WebView2 写入属性完整的记录，并在主存保留旧记录。正常返回时，已观测到的新增和变更参与三方合并。只有本次能交给浏览器的键才可由其缺失推断删除；未进入浏览器的旧键参与原有并发冲突检测。取消按当前主存恢复，显式清除同时删除该站的旧记录和新记录。事务在日志中保留普通浏览的范围标识，重启或其他图源重新打开同一浏览器目录后可继续恢复。CCC、登录恢复和远端会话应用保持各自的属性与准入要求。

本机扩展矩阵可使用 `MIHON_INSTALLED_SOURCE_BROWSER_JARS` 提供扩展目录，`MIHON_INSTALLED_SOURCE_BROWSER_NATIVE_RESOURCES` 提供本次 Windows 生产 DLL 目录。运行 `:app-desktop:realSourceAccountTest --tests '*InstalledSourceBrowserProbe'`。测试加载实际安装制品，在隔离配置中检查 HttpOnly Cookie、按图源的读取路径以及双方清除，使用合成值。零搬运网的完整返回与显式清除另由 `RealZerobywBrowserCompatibilityTest` 覆盖。新版 nHentai.com 源工厂依赖 Android 的 `LruCache` 接口，桌面复用 AndroidX 的缓存实现。安装与重载测试以签名目录声明的 19 个源身份为准。

页面入口、返回和失败反馈已接线；网页历史及本机 Cookie 清除的当前协议见下节。站点本地存储、插件令牌、完整请求期 UA 绑定及可见交互闭环尚未完成，不能将此节当作 SB-03 退出或用户验收。

### 5.3 清除、取消与返回

| 动作 | 必须行为 |
|---|---|
| 网页后退 / Alt-Left（macOS 为 Option+←） | 在网页历史内后退；无历史时走“返回应用” |
| 顶栏返回应用、Escape（无更高层弹框）、关闭浏览器窗口 | 采集并提交已有网页变更，成功后关闭；提交失败保留窗口和重试/放弃本次导入入口 |
| 显式“取消登录恢复” | 提交前取消 ticket、拒绝迟到回调、不重试源；隔离的本次 browser profile 未提交变更需清除或隔离，下次不能悄悄导入 |
| 已开始不可取消的有限提交 | 等真实持久化结果；不能报告取消但后台实际改了会话 |
| 网页普通登出 | 采集确定删除；默认开启且可同步时输出同会话的撤销事实；不能仅根据 401 推断全端退出 |
| “清除此站登录态” | 确认框说明域共享及跨端范围；清除 jar、原生 profile 的该 scope、插件 adapter 令牌并推进 epoch；不清其他站点 |

本地完整会话清除、单纯过期、站点拒绝以及用户跨端撤销分开建模。Cookie 字符串存在不表示登录成功；反馈区分“会话已保存”“原请求恢复成功”“站点要求重新登录”。

macOS 的 WebKit 子视图拥有键盘焦点时，AppKit 只在当前焦点窗口内接收 Option+←，把非自动重复的按下交给同一会话的后退入口。其他窗口和其他按键仍由系统派发。关闭宿主时移除局部监听器。

### 5.4 SB-03 本机 Cookie 清除与旧响应边界

“清除此站 Cookie”只承诺本机 Cookie 范围，不等同全部网页登录态撤销。确认对象固定原实例/Session、Source、动作代次及快照 revision/epoch；准备确认不删除数据。展示目标与子域、共享父域和真实登记关联源，关联标签不反向扩大删除范围。返回后重新 Ready 也推进动作代次，旧确认不能借此继续执行；返回、取消和清除用原 Active 的短预留竞争，锁内不等待 COM。

Windows 的重量级 Canvas 和 SwingPanel 互操作占位会遮挡同窗口的 Compose 确认层。确认模态期间由外层 Box 保留页面布局，只将仍挂载的互操作节点尺寸降为零、隐藏同一 Canvas peer，并撤销旧原生焦点意图；不能移除组件、关闭引擎或全局切换渲染器。取消后恢复原尺寸、Canvas/HWND 和同一已加载页面，不重载、不修改 Cookie。`SourceBrowserClearPresentationNativeTest` 以真实 owned-window WGC 像素验证确认文字/按钮可见，并覆盖取消保活、确认后 HTTP401，以及真实图源入口返回的逻辑焦点和零额外查询；场景语义树不能单独替代这条原生合成验证。app-lock、窗口隐私及原清除事务继续沿用原所有权。

显式 `CookieApplyStore.prepareClear` / `CookieApplyTransaction.clear` 复用同一 journal、工作流 mutex、投影门禁与补偿，不能用空普通导入代替清除。清除目标 host/子域及可交付该站点的共享父域记录；不因父域共享而删除 sibling 的 hostOnly Cookie。主存删除、epoch 推进、operation receipt 同次耐久提交；native 观察到的相关子域只作为有界投影域元数据，不当作属性完整快照。公共后缀等无效元数据为普通拒绝，不把有效主存升成 Repair。

Controller 先关闭旧网页 Session，实际等待 browser 进程和 profile 锁释放；随后开同 profile 的隐藏、无导航 Host 绑定投影。旧网页的 JS/在途请求不作为“停止加载即静止”来推断。成功仅指 `Applied(committed=true)` 且 native 清理完成；旧组补偿 `Applied(false)`、StorageFailure 或 NothingPending 不证明清除成功。原 pending 只按 operationId 重试投影/关闭，不重新清除后来登录。已知未提交、旧组可用且无清理残留时提供“关闭（未完成）”；其他失败保留 owner 与门禁。清除不执行旧查询重试。

v2 主存 receipt 可选 `clearHosts` / `clearedSequence` 只存非秘密边界和代次，旧文件缺省 null。跨实例发现明确相邻一次清除时，只根据该证据失效相关 RAM session，保留无关 RAM 与当前磁盘 persistent 组；无法证明的多代/旧格式清除与仍存 RAM session 进入 RepairRequired，不能猜测或复制另一进程的 session 秘密。

受管 HTTP 在现有 Call scope 的首个 Cookie load 原子取得 Cookie 与清除票据，整个 Call（含 redirect/nested load）不换成后来的清除身份。保存时在真实 authority 刷新后、同短锁内按既有域清除代际检查 response URL/整批 Cookie；相关清除后旧响应整批不写值，普通响应体不因此丢弃，无关站响应保持原义。既有全局 fence 压缩边界仍可保守失效无关旧响应。纯缓存/304 合并中继承的旧 Set-Cookie 没有新登录身份：相关域曾被清除时拒绝其写回，真实 304 网络新头仍可接收，不清全局 HTTP cache。缺少可信 Frame（包括客户端替换 cacheHit 监听器）时按未证明来源保守处理，相关域清除后不借新 Call 票据重新授权；没有相关清除的兼容路径仍保留。非受管裸 callback 和私有扩展 Jar 不因此获得完整 Call 身份保证；插件 adapter 后续须单独接线。

#### 完整站点存储清理的前提（尚未实施）

固定 WebView2 SDK 1.0.3537.50 的实际 IDL 只有按 profile、数据类型或时间范围的 ClearBrowsingData 方法，没有 host/origin/storageKey 参数；[官方说明](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/clear-browsing-data)也以 profile 为清理边界。[CDP Storage](https://chromedevtools.github.io/devtools-protocol/tot/Storage/)提供按已知 origin 或完整 storage key 清除，但当前未找到完整枚举 profile 中持久 origin/key 的受支持方法。当前 Chromium 官方实现的 clearDataForOrigin 使用 first-party storage key，不能据此声称清理了全部分区键；该源码事实不冒充本机 Runtime 的完整行为验证。

因此，当前共享 profile 中“全部历史端口/子域、localStorage、IndexedDB、service worker，且不误删其他站点”的完整性尚未证明。敏感头 allowedOrigins、当前 Target/Frame、观察到的历史 origin 都不是完整存储清单；不得把它们重新命名为完整 scope，也不得用整 profile 清理替代按站清理。现有 UI 继续准确承诺 Cookie 范围，SB-03 的完整清站要求保持未完成。

后续实施须先冻结站点存储所有权及迁移契约：可选方向是由明确 scope 独占 native profile，再对该 owner 的全部 DOM/storage/worker 执行平台清理。它会影响投影 ID、同站关联源、跨站 SSO 和旧共享 profile；旧 profile 的 DOM 无已证明的按站迁移方式，不能静默复制、弃用或全量删除来冒充迁移成功。保留旧数据及需要显式确认的重置路径、Pending 的恢复归属和失败反馈必须先有真实行为测试，才能启用新所有权。站点存储清除不可逆；Cookie 已提交后部分清理失败必须保留原操作 Pending，不以补偿 Cookie 宣称所有登录材料均已恢复。插件令牌仍按声明 adapter 另行处理。

### 5.5 SB-03 网页历史

Windows ABI8 固定操作 8 在所属 STA 同次检查 CanGoBack、取得本动作的历史/导航基线，再执行 GoBack；没有任意 URI/协议命令入口。HistoryChanged 与文档加载完成分别可完成后退，不能要求同文档 pushState/fragment 必须出现新文档。Session 公布有限 historyNavigating 状态，独立焦点投影用原子更新保留该状态；无历史才沿原采集、事务和关闭链返回应用。

纯 Alt-Left 在 native accelerator 与 Compose 工具栏共用上述 Session 动作；同一物理按压的 repeats 不重复后退。窗口根与内容复用同一 shortcut closure/模态状态，根先消费时内容不重复推进；Escape 仍按原返回/弹层规则。此处接口与内部验证不能替代真实桌面焦点、键盘或可见闭环验收。

## 6. 浏览器平台 adapter 与网络约束

### 6.1 Windows

先做真实 WebView2 spike，再冻结 binding。首选小型原生 C ABI bridge + 项目现有 JNA；验证时比较嵌入式 HWND pane 与应用拥有的独立网页窗口，冻结一种宿主形态后再做业务 UI。两者都必须由 Mihon 管理 profile/会话/返回和生命周期，不能用系统浏览器冒充。

COM 在自己的 STA+消息循环创建/访问/销毁，Compose EDT 与 native STA 异步通信；回调先拷贝 Cookie 元数据再离开所属线程。不嵌套同步模态消息循环，不在 EDT 等待网络或 COM。bridge 只暴露创建/导航/读取写入 Cookie/返回事件/关闭等窄接口，网页不得拿到任意 native host object。

使用 Evergreen Runtime，按需初始化，不随包默认附带固定 Chromium；缺 Runtime/ABI 不符返回 RuntimeMissing/Unavailable 并提供安装说明和原有外部路径，不静默下载、不借用其他软件中的同名引擎。native DLL 的架构、版本和来源随候选清单记录。

Windows浏览器桥的DLL、构建来源JSON和WebView2许可证必须进入实际生产 `appResourcesRootDir`，由应用的 `compose.application.resources.dir` 加载。现有 `prepareReaderMinizAppResources` 因历史命名保留，实际汇总 reader-miniz 与 source-browser 两套原生资源，并依赖各自构建任务；不得只为native测试提供专用目录而遗漏分发包。至少一条真实登录回归清除 `mihon.sourceBrowser.resources.dir` 测试覆盖值，消费同一生产汇总目录；候选另核对实际资源和来源摘要，不能用专用测试DLL加载成功代替生产资源接线。

### 6.2 macOS

WKWebView + WKWebsiteDataStore/WKHTTPCookieStore，AppKit 主线程操作，复用统一 Cookie DTO 与窗口/返回契约。先实测当前最低系统与各架构，再固定依赖和分发清单。网络代理配置的 API 存在性、作用域、系统支持逐项检测；不因系统有 WebKit 就声称插件代理/DoH 已覆盖。

- 在已有验收机的 macOS 14.8.4 上，优先验证 `WKWebsiteDataStore` 的 UUID 持久存储与 `proxyConfigurations`。这两项公开 API 均从 macOS 14.0 可用。代理配置作用于共享该存储的所有网页视图，创建 `WKWebView` 和首次导航前须固定路由。验证时用两个独立存储对照直连与 HTTP CONNECT，检查主文档、子资源、XHR 和跨源重定向的实际出口，关闭全部相关网页视图后再删除测试存储。系统代理、SOCKS 与 DoH 的等价性需要单独证明。[WebKit 数据存储接口](https://raw.githubusercontent.com/WebKit/WebKit/main/Source/WebKit/UIProcess/API/Cocoa/WKWebsiteDataStore.h) · [Apple WebKit 代理示例](https://developer.apple.com/videos/play/wwdc2023/10002/?time=367)
- macOS 14 的 Cookie 往返采用 `getAllCookies`、`setCookie`、`deleteCookie` 与变更观察。写删回调没有错误参数，回调后须重新读取存储并核对 WKWebView 和受管 HTTP 实际发送的 Cookie。夹具覆盖同名 Cookie 的 host-only、域及路径范围，验证 HttpOnly、Secure、SameSite 及分区状态。无法证明保真的会话材料沿用 `NeedsAdapter`，关闭时注销观察者。[WebKit Cookie 存储接口](https://raw.githubusercontent.com/WebKit/WebKit/main/Source/WebKit/UIProcess/API/Cocoa/WKHTTPCookieStore.h)
- `setURLSchemeHandler` 注册内建 `https` scheme 会抛出异常，不能用它接管普通 HTTPS 的请求头。需要继承图源头的候选须实测主文档、子资源、XHR 和重定向，证明敏感头只发送给授权 origin。缺少等价能力时沿用明确不可用的反馈。[Apple URL scheme 注册接口](https://developer.apple.com/documentation/webkit/wkwebviewconfiguration/seturlschemehandler%28_%3Aforurlscheme%3A%29?language=objc)

直连策略在受管 HTTP 中使用 `Proxy.NO_PROXY`，浏览器也须在整段会话中独立于系统代理变化。WebKit 公共接口的空代理列表只清除自定义配置，无法证明严格直连，故当前继续拒绝直连和无法等价表达的系统配置。显式 CONNECT 也须验证实际出口。macOS 14.8.4 的应用预览中，代理拒绝回环 HTTP 登录 URL 时，受管目录经代理而网页表单仍由源站直接加载。已验证的 HTTPS CONNECT 与该回环 HTTP 结果按实际出口记录。 [WebKit 代理配置实现](https://raw.githubusercontent.com/WebKit/WebKit/main/Source/WebKit/UIProcess/API/Cocoa/WKWebsiteDataStore.mm) [Apple 网络代理配置](https://developer.apple.com/documentation/network/proxyconfiguration.md)

代理拒绝的配对探针确认，回环 IP 的 HTTPS 也会直接发起 TLS 握手。改用夹具域名的 HTTPS 时，探针走 CONNECT，代理拒绝后源站零连接。后续验证须按实际出口断言回环目标的首航、重定向和子资源均受策略约束，不能以 HTTPS scheme 代替出口判定。

同一台 macOS 14.8.4 的独立探针给首选 CONNECT 配置增加 `matchDomains`，明确匹配回环 IP 与 `localhost`，并禁用失败回退。回环的 HTTP 及 HTTPS 首航仍直达源站。域名匹配配置不能作为这两种目的地的代理强制依据。

独立传输对照中，macOS 14.8.4 的 `WKWebView` 在禁用失败回退的 HTTP CONNECT 及 SOCKSv5 下，都对 IPv4、IPv6 回环和 `localhost` 发出直连。两个配置在命名 HTTPS 夹具上均由代理收到精确目标。直接使用临时 `URLSession` 和显式 CONNECT 也复现了回环直连。上游 WebKit 将数据存储的代理配置应用到 `NSURLSessionConfiguration`，但这组实测没有定位系统实现中具体选择直连的分支。 [Apple 代理配置](https://developer.apple.com/documentation/network/proxyconfiguration) [WebKit 的 URLSession 接线](https://raw.githubusercontent.com/WebKit/WebKit/main/Source/WebKit/NetworkProcess/cocoa/NetworkSessionCocoa.mm)

同机的独立 WebKit 对照还发现，`WKContentRuleList` 能屏蔽已测的 HTTP 请求，但 HTTPS 首航和页面预连接仍能发出 TLS 起始，叠加导航 delegate 取消也不能阻止。代理出口治理须以实际 TCP/TLS 连接为验收边界，内容规则与导航取消只能作为页面层防护。 [Apple WebKit 内容规则](https://developer.apple.com/documentation/webkit/wkcontentruleliststore?language=objc)

macOS 14.8.4 x86_64 的本机 HTTPS 探针给出了三个实现约束：

- 命名存储能隔离直连与 HTTP CONNECT。网页设置的同名 Cookie 保留 host-only、域、路径、Secure、HttpOnly 与 Strict/Lax，实际请求在子域仅发送匹配的域 Cookie。通过 Foundation 按原响应形状构造的替换 Cookie 写入 WebKit 后，原域的受保护请求使用新值。分别设置带 `Partitioned; SameSite=None`、只带 `SameSite=None` 及省略 SameSite 的三个 Secure Cookie，三者在后续同站请求中均被发送，枚举的 `sameSitePolicy` 均为 nil，`properties` 也都没有分区或 SameSite 字段。要归还这类材料，需要枚举以外的来源证据。
- `customUserAgent` 覆盖当前夹具的主文档、子资源、XHR、重定向和脚本读取。挂在初始 `URLRequest` 的测试头缺席子资源与 XHR，同时被实际重定向带到了子域。Mac 适配器要在首航前拒绝不能等价实现的图源 header 策略，不应把这类头附加到初始请求就视为支持。
- 释放网页视图后立即删除命名存储仍可能返回网络进程占用，第二轮在约 263 ms 后重试成功，并从标识符列表核实两份测试存储已经消失。另一次独立清理在未初始化 WKWebView 时于 WebKit 的删除回调中崩溃，先用非持久 WKWebView 初始化后完成补清。关闭、释放和确认删除须分别验证；失败保留所属存储与清理状态。

同一 HTTPS 夹具通过 `WKNavigationDelegate` 取得主文档的 `HTTPURLResponse`。登录页和分区测试页的服务端响应设置了 Cookie，delegate 读取的 `Set-Cookie` 均为空。XHR 新写的 HttpOnly Cookie 也成功进入存储，但没有触发导航响应回调。该回调不能作为原始 Cookie 属性的证明来源。

上述探针范围为独立 WebKit 与本机 HTTPS 夹具。外部浏览器路径独立可用。JCEF 是严格代理的备选。macOS 14.8.4 Intel 的独立 JCEF 152 探针将五个 HTTP/HTTPS 首航目标交给拒绝代理，源站零 TCP。每次内核终止均在 AppKit 崩溃。引入该内核前须核实正常关闭，并验证跨 origin 重定向、子资源、Cookie 归还、按会话隔离的请求上下文及应用体积。[Mac 实测记录](../roadmap/2026-11-19-source-session-followup.md#第三阶段--固定中文图源与-macos)

嵌入视图探针在同一台 Mac 上从 LaunchServices 启动 JDK 21。通过 JAWT 的 `JAWT_SurfaceLayers.windowLayer` 找到 `contentView.layer` 与它一致的 AppKit 窗口，再在 AppKit 主线程装入和移除 WKWebView。真实返回值确认视图属于该窗口和内容容器。窗口层是 `MTLLayer`，其 delegate 为空。实现时按当前窗口层的唯一匹配定位，在进入主线程前释放 JAWT surface lock，找不到匹配时返回明确的打开失败。探针使用不可见的 Swing 窗口，仍须在 Mihon Compose 宿主验证几何、焦点、隐私遮挡及关停顺序。

桌面图源控制器透过当前原生宿主的 Cookie 接口获取投影端口、完整返回快照和请求策略失败状态。原生 adapter 负责读回、保真及执行时 lease，投影、归还冲突合并、清除和有效请求恢复继续使用共享控制器。

`DesktopSourceBrowserSession` 负责窗口生命周期、回退与归还状态、关闭重试及焦点准入。它通过平台工厂在 Compose 的 Canvas 就绪后取得宿主。Windows adapter 负责将 AWT peer 转为 HWND，并保留 WebView2 的原生焦点令牌和关闭失败后的资源所有权。WKWebView adapter 可以绑定同一个 Canvas，再在 AppKit 主线程依据窗口层和组件几何定位原生视图。

macOS 14 及以上的首次接线在同一 Canvas 中创建 AppKit 主线程宿主。每次打开使用独立非持久 `WKWebsiteDataStore`。原生入口接受 HTTP CONNECT 和等价 UA，关闭代理直连回退。共用层也可把受支持的固定 System 配置解析为同一 HTTP 路由；具体前提与实机边界见[当前交付设计](source-session-delivery.md)。其余请求头、Direct、无法表达的 System、SOCKS、DoH 走不可用反馈。Cookie 投影按域和路径进行，逐条在原生写入前复验 lease，并以读回结果确认。当前网页归还接受可确认的非 Secure Strict/Lax Cookie，以及与已知未分区种子完全相同的 Secure Cookie。新增或变更的 Secure Cookie、无法区分的 SameSite 和分区状态保留为未确认。

Mac 预览已核对默认跟随系统及显式直连的失败路径。在两种模式下，受管 HTTP 图源仍能请求回环目录。内置登录显示网络模式提示，停止在首个网页请求之前。扩大支持范围需要证明受管 HTTP 和 WebKit 对主文档、重定向与子资源使用等价路由，且打开后的系统代理变化不会让旧会话继续发出不符合策略的请求。WebKit 的代理配置属于整个数据存储，在创建视图前绑定。[Apple WebKit 数据存储](https://developer.apple.com/documentation/webkit/wkwebsitedatastore)

WebKit 以整秒保存持久 Cookie 的到期时间。Mac adapter 将投影的到期时间向下取到整秒，并以原生读回确认完整投影。归还时，如果读回的 Cookie 与已知种子的整秒投影全字段相同，则保留种子的原始毫秒值，可避免把平台精度差异识别为账号变更。其它 Cookie 采用实际读回的到期时间，并继续受现有 Secure、SameSite 和分区准入约束。

Mac 图形会话的 `MacSourceBrowserNativeTest` 已使用回环 HTTPS 测试源执行真实 WKWebView、Compose 宿主和受管 HTTP。测试源通过 CONNECT 访问，网页登录通过后受管 HTTP 仍为 401，归还关闭后同一请求为 200。夹具仅在测试动态库中锚定本次生成的 CA，应用资源中的动态库沿用系统 TLS。

取消先回滚原生视图内还未归还的 Cookie，再关闭本次宿主。确认清除时先关闭原浏览器并解除旧投影，再在 AppKit 主线程创建独立非持久 WebKit Cookie 存储。清除存储没有网页视图，提交前验证它为空。共享事务继续使用确认时的作用域、revision 和 epoch，并保留其他站点的受管 Cookie。存储的强引用保持到原生关闭，清理失败沿用同一投影拥有者收尾。真机夹具已覆盖取消与重开、归还、重新投影、确认清除和清除后重开。预览包已通过原生鼠标的图源登录、详情页网页返回、同源历史的工具栏后退及到期精度对照。离屏 WKWebView 已按实际归还链发布至 Android 同仓，并通过实际查询协调器验证同页旧代次无重试。包内同页代次替换及包内网页登录后同仓交换仍待验收。

### 6.3 UA、headers 与代理

浏览器初始化先固定图源实际 UA（含脚本可见 UA）和有效全局/插件路由；继承源请求必要 headers，敏感头按 origin 限定。用本地 HTTP/HTTPS、重定向及代理夹具验证主文档、子资源、XHR 和原插件请求走预期出口；TLS、DNS、代理握手分别记录结果。

首版同一实例串行开网页，不串行所有 HTTP。不同策略无法在同一 browser environment 隔离时按 network context 隔离 environment/profile；策略变化先结束旧网页登录、重建上下文，不修改正在使用的另一个上下文。不支持的显式代理/SOCKS/DoH 不静默直连；展示具体不可用与返回设置/外部路径。禁止整页转发给 OkHttp 的临时代理替代原生网络而破坏证书/JS 登录语义。

#### SB-03 Windows 请求上下文的已实施边界

ABI7 `sb_open_context` 只接受有界 UA、精确 origin/header 集与 Direct/System/HTTP proxy token，复制到所属 native owner；不接受任意 Chromium 参数。Desktop Helper 核对实际客户端的受管 CookieJar、代理/DNS/拦截器身份及全局/插件策略快照；无法证明等价的客户端、SOCKS/DoH 明确拒绝。首航前及 Host 实际 IO 准入再次核验上下文；策略变更结束旧尝试。Settings2 的 UA 在 Ready 前设置，敏感源头只给声明的 base origin，不能因前端 URL 不同而扩大授权范围。HTTP 文档/子资源/XHR、跨 origin 和显式 HTTP proxy 已有验证；HTTPS 与受支持 System 形状的固定 CONNECT 对照及其限制见下文。完整请求期 UA 等价仍按 SB-03 单独收口。

请求头策略失败时先尝试安装本地 403；创建或安装失败则将同一真实 request 改为唯一固定的 `about:blank` 并精确读回。只有中和确认后才在仍有效的 request/controller 上结束 deferral，随后排队关闭 controller；没有中和证据的请求保持未完成，原 close 返回 CleanupPending 并保留 STA/profile 所有权，不能宣称重试一定恢复。关闭控制器本身不证明请求已取消。`policyFailed` 进入 Session 的明确网络上下文失败反馈；不向失效引擎投影，也不解除主 Jar Pending。测试只证明 SetHeader 与拒绝响应创建/安装这两组实际故障，GetDeferral 本身失败或任意 COM 整体失联不在该原子保证内。

Windows adapter 同时捕获受管 selector 的 HKCU 手动配置、`WinHttpGetIEProxyConfigForCurrentUser` 的当前连接配置及相关 JVM 代理属性。无自动检测/PAC 时，支持两端一致的单一显式 `http://host:port` 或无协议的 IPv4 回环/`localhost` 端点，以及普通主机名、通配模式和 `<local>` 绕过规则。无协议回环复用受管 selector 的有界 SOCKS5 握手与缓存，支持时采用 SOCKS5，否则采用 HTTP。WebView2 在每个请求上应用冻结规则，显式撤销 Chromium 的隐式回环绕过，再按当前快照匹配指定的例外。Creative Comic 归还时按同一快照给账号验证端点选路。无活动代理的明确直连仍要求标准 JDK fallback，已禁用的 HKCU 残留值不参与。系统设置、JVM 代理属性变化和受管回环协议缓存失效会撤销本次上下文。自动检测、PAC、协议列表、显式 SOCKS、IPv6 代理端点和带 scheme、端口或 CIDR 的绕过规则仍返回 SystemProxyUnsupported。

HTTPS CONNECT 的本地对照执行真实生产 Helper/selector/context 与原生引擎：测试代理只允许固定的两个本地 HTTPS 目标，测试 DLL 仅信任夹具证书，受管 HTTP 克隆也只调整该证书信任。它证明路由及文档/资源/XHR/脚本 UA，不把测试信任适配器当作生产支持任意源 TLS 配置；源自定义 socket、SSL、hostname verifier、pinning、connection specs 或协议与受管客户端不一致时明确拒绝。当前用户系统配置是否支持须另记实测，注入的配置对照不能冒充本机系统配置验收。

浏览器初始目标的 UA 选择复用 `CloudflareChallengeManager` 原有 credential/outbound matcher 和唯一绑定表；显式 Cookie 的调用方来源仍使用原 UA，不凭 Jar 中存在 clearance 强行覆盖。Jar 的只读 request-binding 快照复用实际 Cookie.matches 和排序，仅提供本地值与 epoch 证据，不授予 HTTP 准入或解除 Pending。上下文同时冻结 opaque 绑定身份；相同 UA 字符串的新 credential、到期、替换或清除仍撤销旧上下文。无绑定的普通 Cookie 变化不应阻止常规 SSO。

只读快照不会主动读取另一实例的主存，`recover()` 无活动 marker/pending receipt 时也不保证刷新 RAM。每次 Controller.prepare 在 recover 成功后，通过原 Jar 请求读取门禁刷新一次持久清除 authority，立即复核原 context，再取 B 与播种；不能只依靠本地 epoch 或无待恢复事务推断未发生外部清除。读取失败保持原拒绝/恢复反馈，不继续首航；50ms 的上下文观察仍只读本地证据。此边界证明打开前已完成的外部清除，不承诺跨进程实时推送撤回已发出的请求。

浏览器返回通过现有 native projection 的窄装饰器，在投影成功且原 apply 门禁仍关闭时登记新 credential 的 UA，再允许 transaction.finish。只接受 W 相对 B 真正改变、且仍完整匹配当前 target 的 clearance，opening recover/seed 没有 W 证据时不重标旧材料；登记复核 target revision/epoch 和 lease，并与原 solver 提交使用同一 host 锁。仍存的其它 credential 若要求不同 UA，返回 Unrepresentable 并保留 Pending，不重新标记无关材料。旧在途 outbound Cookie 不证明新 authority 已失效，不能据此删除新绑定；仅已证实缺失或过期的材料可清理。

上述边界是初始目标与本次返回的请求身份，不是全 URL UA 等价。原生全局 Settings2 UA 尚不能表达受管 HTTP 按 host/path/Secure 选择的全部差异；凭据跨重启的 UA 身份、跨域变化及完整站点存储/插件令牌仍须按后续任务明确支持，不添加另一个 UA 表或秘密 sidecar 掩盖缺口。

## 7. 现有登录恢复接线

扩展既有 `BrowserLoginAdapter` 与 factory，仍以 SourceLoginSession 驱动状态；DesktopSourceLoginController 只消费本次 attempt 结果。普通 Browse 不携带 retry token。LoginRecovery 持有 source 对象归属、查询 request、generation、原 failure action、policy revision；完成后重新通过 coordinator 的现有校验，最多重试这一个请求一次。

完整应用的浏览器宿主和主页面必须挂在同一个 owner 的 `OwnerUiDependencies` 作用域内。浏览器是独立 ComposeWindow，但其 `DesktopTheme` 仍消费该 owner 的偏好与依赖；不能以读取全局 Injekt 或测试默认值补偿缺失的 CompositionLocal。窗口接线回归须执行生产根挂载边界，不能只在测试中额外包 provider，否则无法发现主应用把浏览器宿主放到作用域之外的错误。依赖作用域调整不改变 app-lock、隐私保护、返回事务和窗口释放的所有权。

关闭页面、改查询、切源、卸载/更新插件、账号空间改变、开关关闭或安全屏障推进后，旧结果不能自动执行网络动作。保留新本地会话是否可接收与能否重试原请求分别判断，避免把过时 UI 操作错当当前意图。章节/图片/下载的失败恢复先复用各自已有手动重试，不扩成自动重放整队列。

错误类型至少覆盖 RuntimeMissing、NavigationFailed、NetworkContextUnsupported、SnapshotIncomplete、CookiesRejected、ConcurrentMutation、CommitFailed、NativeApplyPending、Cancelled、TimedOut；映射现有反馈机制。保留手工 Cookie fallback，但不把手工拼出的 host-only 属性用于全精度跨端导出。

## 8. 插件设置登录回调

`JvmPreferenceItem` 增加 action 和原始回调 handle（实际签名在兼容 spike 冻结），handle 绑定扩展实例/类加载器代际。adapter 收集、UI 渲染和事件执行各自隔离错误，不吞掉取消/致命错误，不让一个插件损坏其他源。

文本/开关确认次序：输入验证 → 原 `callChangeListener` → 尊重 false 拒绝或插件自行写入 → 沿其实际持久化约定至多写一次 → 重新读取 summary/value。listener 可能只更新文案、清令牌或发请求，不能一律解读为登录。点击项执行原 click listener，不能伪造切换值；禁漫“立即签到”那种返回 false 的开关不能被保存为 true。

UI 的 `/mihon/source_$id`、Android兼容的命名 store 与扩展真实 `getPreferences` 绑定统一由 adapter 决定；不能统一改成 `source_prefs`。迁移只处理能证明归属的键、可回滚且不覆盖已有较新值。回调自身网络不能在 Compose EDT 阻塞；需要 Android Looper/UI 的逻辑只有已实现对应 adapter 时启用，否则明确 UnsupportedExtensionUi。

敏感输入掩码和 summary 由真实 inputType/adapter 决定；不得将密码值显示成普通字符串。绑定网页 CookieManager 的插件使用统一 Cookie port；任意自建 CookieJar、原生 Activity 或 JS 解密扩展逐项登记能力，不把本任务扩大为整套 Android UI 仿真。

固定样本：花火验证改账号后 clearTokens；再漫画/東立验证改凭据清 Token；禁漫验证“立即签到”不持久化开关；哔咔验证请求期自动登录，不误要求即时回调；喜漫/NoyAcg 的纯 summary 回调不当登录红测。真实版本固定 artifact、签名与 hash；网站故障不得冒充宿主回归。

### 8.1 Desktop 原对象绑定与执行边界

JVM 描述符增加可选 `JvmPreferenceBinding`（read/change/click/write/refresh）和敏感输入事实；旧构造器不增参数，普通动作采用 ActionPreference。绑定只保留原 Preference 及其原 listener，不重新运行 setup 来制造新对象。两条既有入口共用 collector 的可选 host binder：legacy Android PreferenceScreen 先绑定 root 再收集，JVM setup 直接添加 Android 对象时也先绑定后转换；纯 JVM 描述符不因这条兼容链强制读取 source.id。

标准 store 来自本地 Android 权威 `ConfigurableSource.preferenceKey()`，首次实际需要时捕获一次。原 SharedPreferences 仍是唯一值权威，不创建另一套偏好副本、不迁移通用 `source_prefs`。未证明绑定的持久项明确不可用。原 typed setter 与宿主保存共用同一 store；原 callback 的 false 只表示拒绝宿主写入，click 的消费布尔值不代表登录结果。[AndroidX 的 performClick 是 void ABI](https://raw.githubusercontent.com/androidx/androidx/androidx-main/preference/preference/src/main/java/androidx/preference/Preference.java)，Desktop 的布尔消费 helper 必须用独立名称，不能同名冒充该签名。

设置收集及绑定操作在 IO 执行；页面保留 Loading、可返回及安全失败反馈。每次事件在真实执行前和宿主写前核对同一个登记 Source 引用，页面释放撤销后续宿主写入；已进入原插件的网络或自写副作用不宣称能够撤回。一次页面只准入一个动作，回调结束后重新读取实际值与 summary，密码值不作为行摘要或原始错误输出。绑定反射调用解包原异常，取消和致命错误不应伪装为普通操作成功；运行时缺少支持的 Android 专用能力显示安全不可用，收集/setup 失败沿通用安全失败反馈，不声称具备所有自定义 namespace 或 UI 的适配。具体覆盖与剩余条件以 roadmap 的实际证据为准，不将受控扩展 JAR 的行为测试当作各真实站点登录验收。

持久 binding 的 read 以实际 store 是否存在该键为准，missing 返回 null；界面显示只允许使用代码明确声明的 default，不从旧 getter/cache 值推断 default。宿主先比较回调前后的真实值；原 typed setter 的同值写入还以每个原 Preference 的 opaque 写身份识别，避免再次覆盖 canonical 值。每次已准入动作结束后，纯 RAM 的 UI 代次要求所有 bound 行重新读取，避免另一项被清 Token 后仍用旧草稿。用户明确确认空文本可按原偏好语义保存空串，但不得恢复旧非空凭据。SharedPreferences 的集合与现有 DesktopPreferenceStore 同用 U+001F；U+0000 会被 JDK Preferences 拒写，不建立另一种集合格式或泛迁移历史节点。

无 key 的值控件沿用 Android 的持久化边界：只有 `isPersistent` 且 key 非空时才要求真实 store；无 key 时只读写原控件的内存状态，不能制造空 key 或猜测 namespace。禁漫的“立即签到”即使用这种开关执行原 change listener，返回 false 只阻止开关保存为 true；原插件自行启动的异步任务仍由其原代码决定结果。

目前兼容的补充 Android API 限于已被真实回调触达的 `Patterns.EMAIL_ADDRESS` 与文本 `Toast.makeText(Context, CharSequence, int).show()`。邮箱规则取自 [AOSP Android 15 固定版本](https://android.googlesource.com/platform/frameworks/base/+/android-15.0.0_r1/core/java/android/util/Patterns.java)，双端消费同一组非秘密测试输入。文本提示投递现有 `DesktopNotificationService`，由仍挂载的 Home Snackbar 消费；不建立第二通知总线，不宣称支持自定义 Toast view、资源 ID 重载或 Android 时长等价。正常插件提示与宿主捕获的安全错误反馈是不同入口，回调完成仍不表示认证成功。

固定真实图源 ID 的测试使用独立 `:app-desktop:realSourceAccountTest` 进程，JVM 启动即固定隔离 PreferencesFactory，加载原插件前再配置临时 profile 并检查实际 backend。普通 `jvmTest` 排除 `real-source-account` tag，防止与已初始化普通 Preferences 的测试混用。测试所需的官方 APK/JAR 通过 `scripts/sb07-fetch-account-fixtures.py` 显式取得并逐个校验固定大小及 SHA-256，加载测试另用生产 authenticator 验证仓库签名；测试和应用启动都不隐式下载。既有本机 JAR 只允许显式指定的只读输入，按固定 hash 缓存；其去签名历史不能被 metadata 的指纹替代，也不能假定与当前官方 APK 是同一版本。真实源测试、受控 Android 平台对照和实际站点人工验收分别记录，不互相冒充。

Android 的原 APK 账户回调测试使用 `:app-desktop:prepareAndroidRealSourceAccountFixture` 显式准备输入，再用 `:app:testReleaseUnitTest -PsourceAccountFixtureOnly=true --tests "eu.kanade.tachiyomi.ui.browse.extension.details.AndroidRealSourceAccountContractTest"` 执行。前者只在显式调用时读取实际 Android test classpath 的类型层次，UTF-8 classpath 文件和派生 JAR 均在忽略目录；普通 Desktop 测试排除 preparation tag。后者按物理 class 筛选，默认 Android unit suite 排除此外部产物测试；显式运行时缺输入或 hash 不符硬失败，不以 skip 或隐式下载代替准备。SDK/依赖准备和 Gradle 协调规则仍按项目指南执行。

当前只固定花火1.6.7官方 APK：DEX→JVM 输入校验原 APK hash、派生输入 codeSource 和 Android Source/AndroidX/CookieManager 的父加载器身份，不把 Desktop stubs 加入 Android classpath。R8 DEX 允许的父构造内联不能直接作为 JVM 构造执行；该测试输入仅对原 DEX 双重取证的 j0、v、k0 三个已实际阻塞位置恢复精确分配类型，并增加逐参转发原父构造的桥。除每个桥对应的 NEW 类型、构造调用 owner 和新增桥外，原方法、常量和调用以反向 canonical 比较保持一致；帧按真实 Android 层次计算。它不是生产 APK 转换器、任意 APK 修复器或 ART 实机执行证明。原 APK/类型/位置与硬门限不符时必须失败并补新证据，不能静默扩展到其它方法或替换成官方 Desktop JAR。

共享账户夹具位于 `domain/src/commonTest/resources/source/sb07-account-change-contract.json`，两端使用相同凭据、旧 Cookie 值、过期目标和无关 Cookie 值。Desktop 验证实际 Jar 中目标名消失；Android Robolectric 测试以透明 record+callOriginal 验证原回调经生产 Fragment/AndroidCookieJar 发出空值及 `max-age=0`，旧令牌材料不可见且无关值保持。RoboCookieManager 4.16.1 不解析 Max-Age，不能据其空值残留修改生产 Jar，也不能把该 API 契约说成 WebView 已物理删名；实际 ART/WebView 存储效果仍需对应平台验收。

## 9. 默认开启的登录态同步：开关与界面

### 9.1 偏好与有效状态

拟在 SyncPreferences 增加 `sourceSessionSyncEnabled`，缺省 true；每源偏好也缺省 true，键绑定活动 space+generation 与稳定 source/owner，使用现有本机 app-state 偏好命名方式。总开关本机生效，对所有空间均有总闸；源级排除按空间隔离。开关不随远端会话同步、不被旧备份或另一设备覆盖。迁移已有显式 false 必须保留，新键缺失才取 true。

`effective = requestedGlobal && requestedSource && connected && passwordProtected && unlocked && trustedSource && adapterSupported && !scopeConflict && !repairPending`。UI 不仅展示 boolean，还显示 NotConnected/RequiresProtection/Locked/Unsupported/Conflict/Paused/Ready/Syncing/ReceivedNeedsLogin 等原因。

| 场景 | 规定 |
|---|---|
| 新同步配置 | 账号/仓库与保护设置步骤可见总开关，默认开启；开启时选择密码保护并完成现有密码确认，不静默选择 None |
| 用户明确选择无密码空间 | 显示“登录态同步需要密码保护空间”；可返回选择密码保护，或显式关闭登录态同步后继续；不上传明文秘密 |
| 升级已有 None 空间 | 开关保持默认 true，有效状态 RequiresProtection；书架/阅读同步继续；提供现有新建/切换空间入口或关闭开关，不假定已有原地加密升级功能 |
| 现有 Password 空间 | 解锁完成后默认参与；本机已知支持的会话进入有界初始同步，先执行身份/冲突与安全校验 |
| 关闭总开关或某源开关 | 停止该设备相应范围的上传与应用，不退出账号、不删除远端、不取消书架同步；推进 policy revision，清未发送的秘密快照，保留非秘密 dirty 标记 |
| 重新开启 | 先重新读取远端撤销和版本，再生成当前会话快照；不能重放关闭前旧 payload |
| 不支持的源或设备绑定材料 | 偏好仍可保持 true，显示不可迁移原因；禁止显示“已同步” |

关闭返回成功的同步点是 policy barrier 已提交；之后旧任务不得进入 publish/apply。已经发给服务器的请求无法回收，必须在 UI 保留“已有传输收尾中”，读取实际远端结果，不谎称撤回。若需要删除远端或让其他设备退出，使用单独确认动作。

### 9.2 UI 契约

| 页面 | 入口/状态所有者/返回/副作用 |
|---|---|
| Desktop 作品详情/图源页 | 有明确“应用内打开”，保留外部打开；沿用 Voyager Screen 和 prepared source identity；浏览器关闭返回原位置与触发器焦点 |
| 应用内网页 | 标题域名、后退/前进/刷新/返回应用/清除此站；加载、错误、保存中均保留容器；弹框先消费 Escape，提交中不重复关闭；网页焦点与宿主工具栏键盘路径可达 |
| 同步配置流程（Android/Desktop 共享） | SyncPanel setup 草稿包含总开关；取消不提交偏好或上传会话，提交后才初始化 auth 通道；密码输入不被开关重组清空 |
| 同步设置 | 总开关即时保存，保护/锁定原因就地显示；可以进入图源列表查看每源开关、上次同步和可用性；保留现有启动同步、周期设置及其他偏好 |
| 单源设置（包括非 ConfigurableSource） | 宿主会话区域置于插件设置区之外；提供该源开关、来源/接收状态、本机清除/跨端撤销动作；不能因插件无设置页面而失去开关 |
| 会话冲突/撤销 | 复用共享同步确认/待处理展示机制，使用专用 auth item 类型；只显示源名、设备别名、粗粒度时间、动作，不展示凭据；保留本机/使用收到的/取消均有明确效果 |

所有按钮、状态和说明进入 i18n base/zh-rCN；按既有主题、布局、焦点和无障碍约束做真实 Compose 交互。Android 复用当前 WebView页面，主要补同步开关/属性能力，不重新造网页 UI。

### 9.3 RS-01 策略入口与后续消费者边界

`SyncPreferences.sourceSessions` 管理本机总开关和按空间、generation、源 ID、包名及签名隔离的源开关。缺失键默认开启，旧 Boolean 的显式关闭保留；意图与随机 revision 存在同一个 app-state 值中，关闭再开启也不恢复旧 revision。`CommittedPreferenceStore` 只为此类准入屏障提供不修复原值的读取和耐久写入：Android 使用 `commit()`，Desktop 使用 `flush()`。损坏值、读取或提交失败进入固定的 repair 错误；同一 profile 的 canonical store 上共享失败锁存，不能从可能已改变的内存值重新授予准入。普通偏好的既有读写语义保持不变。

真实 `SyncRuntime` 在已验证的活动空间中调用 `SourceSessionExchangeStage`。None 空间在枚举候选前停止会话阶段，普通书架交换继续。Password 空间先评估可信归属、所有共享别名的偏好与可迁移材料，再执行 `reconcile`，最后以本次 lease 进入 `exchange`。候选枚举与 reconcile 只能处理元数据，不能捕获或应用秘密；明确允许拆分时，传给消费者的材料只包含获准的组成员。

lease 绑定空间描述、scope、策略 revision、catalog revision、材料、实际获准成员及 adapter 声明；每次 capture/publish/apply 边界及挂起返回后都必须重新核验。连接检查挂起完成后再读取偏好和材料策略，避免检查期间关闭开关却仍按旧值放行。调用方必须维护 catalog revision 的 ABA 失效语义；会话短时窗口使用 runtime 时钟复核，成员因到期减少也使原 lease 失效。旧 lease 在阶段返回、owner 取消或失效后不能继续使用。这个入口尚不提供秘密存储、远端 auth 文件、平台捕获或应用：生产默认端口仍是 `SourceSessionExchangePort.Unsupported`。RS-05 的正式消费者须接入真实平台和传输，并将准入检查与相应副作用正确协调，不能把一次 `canTransfer()` 的成功当成长久授权或传输完成证据。

### 9.4 从本机账号变更到首条跨端请求（待实现）

| 交接点 | 实现入口、提交时机与失败结果 | 验收观察 |
|---|---|---|
| RS-03D 插件身份 | 从 Android `SourcePreferencesFragment.populateScreen` 绑定的真实 Source、`sourcePreferences()` 和原 listener 追踪再漫画 1.6.2。使用已有产物 provenance 核验 APK。确认账号编辑被接受后使旧采集失效；按该插件实际 TOKEN 节点与受保护请求确认新身份。观察声明的材料，密码只交原插件。Cookie 观察返回 Unknown 时不可推断插件账号。 | 原 APK 在 ART 上由 A 改 B，旧尝试跨越编辑后返回仍失效；后续原请求完成重登并以 B 访问。取消编辑保留 A；提交编辑后登录失败保持未认证。重进设置读取原节点。 |
| RS-04A 本地记录 | 生产者交付包含 scope、账号证据、材料声明和本机代次的采集结果；在活动空间和策略仍有效时生成加密 outbox。接收端先验证 AAD、容量、generation 和因果位置，再持久保存 inbox；本地事务把消费水位与应用收据关联。平台 Prepared 日志处理原生写入中断。 | 杀进程后同一 head 可重新处理；原生提交与 inbox 确认之间中断时先对账，避免重复覆盖期间的新登录。错误密钥、篡改与损坏记录均无原生写入。 |
| RS-04B 远端发布 | 在 `GitHubSyncTransport` 的当前 tree 上写入加密 auth 文件，与普通书架文件共享 ref 竞争处理。只有成功更新 ref 或重读确认目标 head 已在远端，才确认 outbox。 | 两客户端并发写入时保留书架、auth 及未知文件；重试不会发布第二个逻辑操作。 |
| RS-05A 平台应用 | 正式 port 通过 DI 接入现有 stage。两端重新核对 lease、声明和本机操作代次。Android 在解锁、专用同步 HTTP 完成后、首次不安全原生访问前尝试有限 patch；Windows 使用现有持久 Cookie 事务。无准入窗口时保留密文及待处理原因，下次符合条件后重试。 | 两台隔离实例都能作为发送方和接收方。各自受保护请求先返回 401，交换后服务端确认预期身份并返回 200；保留 Android app data 的进程重启后重读 inbox。 |
| RS-05B / RS-06 实际可用 | 因果冲突、撤销和重放由真实消费者判定。设置读取 RS-01 的本机持久偏好，确认项操作整组会话；配置草稿只在确认时提交。首次面向用户开放默认交换须同时具备总开关、每源开关和撤销保护。 | 在配置和设置分别关闭，验证网络端无新发布且本机无新应用；书架仍可用。开关重启后保持，重开先取得远端撤销。 |

首条跨端样本用受控认证服务的单 host、host-only、非分区持久 Cookie。再漫画的插件 TOKEN 在 RS-03D 仅验证本机改账号语义，在 RS-07B 验证实际跨端迁移。取得首条双向 HTTP 成功后，再按 §5.1 的 profile 恢复条件扩至热接收，按 §10 的声明扩至特殊图源材料。

## 10. 可迁移材料与账号策略

历史桌面安装可能只保存仓库指纹，缺少安装时对产物签名的验证记录。扩展页会将原仓库、原签名身份、同一版本且兼容的目录条目列为可更新。用户执行已有更新操作后，由正式安装器重新下载、验签，并把签名身份与本机运行 JAR 摘要绑定。只有新验证结果可以授权跨设备会话。

Windows 与 Android 的 Cookie 同步按已核验的包、签名、源 ID、来源及键建立组。Komiic 1.6.11 使用其已声明的访问 Cookie。nHentai.net 的指定 1.4.62 和 1.6.1 制品共用四个语言入口，只转移有效、持久、Secure 的根路径 `access_token`，保留原有 host-only 或根域形态。不同域形态发生冲突时停止写入。原插件的刷新材料、API 密钥及站点人机验证保留本机。Android 读取这些声明键时跳过其他名字的分区 Cookie，只要同名键的属性或分区归属不明确，就保持原状态等待处理。

零搬运网签名版 1.6.2 的范围绑定到 `www.zerobyw33.com`。原插件内置的官网入口使用 HTTP。两端发布已识别的原插件时，将这个官网端点升级到 HTTPS，写入插件原有的自定义 URL 设置，使浏览器与插件请求都能使用 Secure Cookie。用户配置的其他域名保持原设置。网站的“自动登录”签发根路径的 host-only、Secure、HttpOnly 持久 Cookie `W6vj_2132_auth` 和 `W6vj_2132_saltkey`。须将完整的一对作为同一次账号变更处理。访客会预先收到 saltkey；只具有该键时可接收登录，事务仍核对访客原值以检测并发变更。注册后或未记住登录产生的会话型 auth 留在本机。网站切换域名、键或认证属性时需用专用账户重新验证。

拷贝漫画 1.6.87 的双端网页同步范围绑定签名、图源 ID、版本 87、插件详情链接实际选中的 `https://www.copy4000.com` 及 `token` 的 `.copy4000.com` 根路径。原站签发的持久 Domain Cookie 没有 Secure 或 HttpOnly，导入保留这些平台属性。兼容声明只适用于该站点的固定键。两端用该键向官网只读的 `GET /api/v2/web/user/info` 发送原站使用的 Authorization 格式，禁止 CookieJar、重定向、缓存或插件拦截器引入第二套认证。账户证明只保留服务端用户 ID 摘要。解析、网络或身份验证失败时保留本机前像，停止本次发布或导入。同名但不同位置的 Cookie 如果也能命中固定站点路径，停止应用并保留本机数据。

确认退出使用官网的 `POST /api/v1/logout`。响应必须由同一 HTTPS 端点返回 200，并证明传入的访问令牌对应的 `token` 在原 Domain 和路径被删除。适配器只变更此键，核对本机前像和提交代次，完成原生读回后才能为原 lineage 排队撤销。其他站点 Cookie、插件私有手填账号和热漫账号分别保留。离线设备在接收撤销后清除该网页会话。Android 只在无活跃默认浏览器写入、未跟踪 WebView 或站点独立 profile 路由时写入默认 Cookie authority。其恢复记录保留精确键，写入前重新核对同步许可，许可丢失时按事务前像恢复。

再漫画的 Android 和 Windows 适配分别核对 1.6.2、1.6.3 的已签名原制品和实际加载的提供者。两版本共用原加密会话组，按插件原有逻辑读写 TOKEN。Android 还核验原 APK 大小、摘要与当前版本的 DEX 字段布局。CCC 继续使用自己的浏览器存储适配。每个插件的本机网页 Cookie 能力与其跨设备可迁移材料分别验证。

| 材料 | 首版策略 |
|---|---|
| 第一方普通持久化 Cookie | 完整属性、合法 scope、可信源且无已知设备绑定时默认参与；导入结果仍需真实请求验证 |
| Session Cookie | 仅经明确声明支持的adapter做短时会话转交，保持session属性、不写接收端长期Cookie存储；无此能力的通用adapter为LocalOnly，细则见下文 |
| 访问令牌/localStorage | 站点 adapter 声明键和适用 origin、校验账户/expiry；只导出声明的登录材料。CCC accessToken 属此类，不能只完成 Cookie 桥便勾选 |
| 旋转 refresh token | 通用同步禁止导出；首版 adapter 仅在 access-only 可独立验证时导出访问会话，接收端到期提示重新登录，不自动消费远端 refresh token |
| 非旋转或明确多设备 refresh token | 必须有站点协议证据与独立 adapter/并发测试后才加入，不能凭 token 名猜测 |
| cf_clearance、设备私钥、设备绑定 token、分区未知 Cookie | 保留本机，跨设备排除；另一端重新验证 |
| 用户名密码、GitHub同步凭据、其他OAuth平台凭据 | 不在图源登录态通道内；不可通过泛读插件 Preferences 导出 |

通用 Cookie 不能可靠判断站点所有轮换语义；已知轮换/绑定的 cookie 组必须声明 NeedsAdapter/LocalOnly，未知站点导入失败只提示重新登录，不进行自动刷新争用、验证码绕过或无限重试。不同设备平台 UA 不强行改成相同；本机浏览器与该机图源请求需一致，跨设备站点拒绝属于明确能力边界。

Session Cookie转交记录绑定随机发送进程session ID、capturedAt及最多5分钟的receiveBy；未发送队列在发送进程结束/重启时作废，接收游标不得在接收进程重启后重放此类记录。接收端只在当前进程内存/非持久原生store应用，进程结束清除，持续使用不回写成有expiresAt的Cookie。Git异步传输不能证明发送进程仍活着：已发布记录在receiveBy前允许建立接收端独立会话，即使发送端刚结束；不承诺原端离线即撤销另一端。无法实现非持久存储或可靠时间边界的adapter标记LocalOnly；session材料与持久材料无法拆分为有效会话时整个组LocalOnly。首版协议测试覆盖时钟异常、进程崩溃/重启、延迟接收和历史重放，不用通用持久head无限保存可应用的session。

每个 scope 以完整、经过adapter定义的可迁移会话组发布，不逐 Cookie 跨账号拼接。同一账号更新且因果明确可自动应用；不同账号或 Unknown 覆盖现有会话进入用户确认。手动确认不得触发远端刷新令牌消费。

接收、冲突选择与恢复在采集后立即冻结整组本机前像和操作代次，再走适配器的 `applyGroup`。Cookie 与原始附加材料均参与平台写前比较。不能对外发布的本机值也可进入原始前像，例如已到期但尚未清理的访问令牌。前像只在内存中交给对应适配器，输出脱敏，仍沿用现有加密记录和收据。默认实现仅在目标和前像都无附加材料时调用原 Cookie 应用。混合适配器需要在同一平台写入边界校验整组前像与授权，任何变化都保留当前组。恢复时无法采集前像应等适配器可用。

Desktop 的 CCC 1.6.4 使用固定 JVM 兼容适配。加载器须有既有安装签名证明，并验证原 JAR 的整档摘要，或验证经过既有 Page ABI 适配的全部中央目录逻辑内容。后者禁止附加 manifest、签名元数据和重复条目。仅在固定读取方法中接入声明 origin 与 `accessToken` 的宿主读取，保持上游到期判断和读图算法。读取校验直接调用类、所属加载器、图源 ID 和声明键。每个已注册加载器只从所属配置的加密安全存储取得一次快照，查询与读图使用同一快照。凭据变更须替换加载器，关闭后旧实例的后续读取失败，已发出的请求仍由原请求代次管理。暂无浏览器归还写入时，缺少本机记录走插件原匿名行为。

## 11. auth 通道、加密与混版本兼容

不修改现有 SyncCategory/SyncObjectType 来塞入 Cookie；增加独立版本命名空间 `.mihon-sync/auth-v1/`，复用现有 transport、repository 身份校验、调度与非强推发布机制。不要在原 index/heads/batches 目录中放认证记录，旧客户端不能尝试按旧事件解析。

最小远端布局：一个有界加密 index 与每 scope 的少量当前加密 head blob；文件名用独立子密钥 HMAC 得到的 opaque scope ID，不暴露站点/账号/Cookie名。index 记录 heads、父因果引用、epoch、撤销水位与 adapter 版本，业务内容均加密。固定大小和总条目预算，禁止为每次 HTTP Set-Cookie 创建一个永久新文件。

复用 Password 空间的加密基础并以带版本/purpose 的标准 KDF 派生 auth 子密钥与命名子密钥；AEAD 的 AAD 绑定 space ID/generation/authVersion/opaqueScope/revision/recordKind。nonce 不重用，所有敏感字段连同元数据受认证。None/未解锁不能构建上传秘密明文，也不能通过“私有仓库”放宽。空间恢复复用既有流程并显式重建auth子密钥/水位；本轮未证实已有密钥轮换UX，不把它说成可直接复用。首版检测descriptor/密钥身份变化先停止auth，清旧待发并经明确恢复/重新绑定后继续，不隐式跨密钥复用游标。本任务不另造第二套账号/密码体系或 None→Password 原地迁移。

auth 使用独立解析结果与游标，损坏/不支持版本隔离此通道或 scope，普通书架事件仍可同步。Git ref 级授权失效/网络错误由现有 runtime 处理，不能吞掉共用传输故障。普通进度显示会话阶段/失败数，不能把 auth 停止掩盖为全部同步成功。

新发布必须基于实际最新 tree、保留普通及未知文件，并使用既有 fast-forward/CAS 竞争处理；书架与 auth 同时写主分支时统一由 transport 协调发布，不能各自强推或重写树。旧客户端读/写/备份/恢复与新 auth 文件共存须用旧协议真实解码+MockWebServer Git fixture 证明，不以路径字符串断言替代。

本地 SQL 只保存 scope 引用、版本、journal 阶段和加密 blob/安全引用；schema/migration 唯一在 `data/src/commonMain/sqldelight/`。大payload用原子落盘的AEAD密文文件或SQL密文blob，平台secure store只保存有界key/ref（既有单值64KiB限制），不直接把128KiB记录塞入secure store。提交前检查旧数据库升级、事务失败与恢复。源名/账号不进入远端路径；认证失败报告与同步诊断只输出类型、计数和脱敏标识。

建议首版硬上限：单 scope 明文 64 KiB、256 个 Cookie、单记录 128 KiB、每轮最多 32 个 scope/1 MiB、同 scope 最多 8 个冲突 head；超限提示并暂停该 scope，不截断成“成功”。auth 当前文件最多 2,000 个，并预留远端总树现有 20,000 文件限制；达到预算前压缩已确认因果分支并保留撤销水位，不删除未知记录或无声吞并冲突。具体参数在协议任务红测固定，后续改变需版本/兼容评估。

## 12. 双向冲突、退出与恢复

`SessionRecord` 包含 scope/adapterVersion/accountIdentity、随机 loginEpoch、actor/seq、parent refs、kind（Session/Revoke）、expiry policy 与加密 payload；墙钟时间只用于显示。接收顺序不能决定账号胜负。

- 同 epoch 的因果后继更新覆盖前驱；同 scope 并发不同账号/内容保留冲突 heads，停止自动应用，由用户决定整组会话。
- 显式本机/网页退出在同步有效时生成 Revoke，撤销观察过的会话 lineage；重放/离线旧 Session 不能恢复该 lineage。并发新登录不自动战胜撤销，进入确认。
- 显式“在同步设备退出此图源”确认后推进 scope 撤销水位、清除本机、发布 Revoke；在线设备应用后清除，离线设备下次同步生效，不承诺站点服务器或断网设备立即登出。
- 关闭某设备同步不等于撤销。关闭期间本机清除不自动传给其他设备；重新开启先取得撤销与 heads，旧会话存在与否不能当成自动新登录。
- 新登录只有真实本地用户认证/adapter确定会话重建才开新 epoch，后台旧 Cookie 恢复、401 和单纯刷新不能产生“全新登录”逃过撤销。
- 本机有更晚用户操作时拒绝迟到导入；平台应用失败走 journal 修复，不上报已应用，不重新上传远端材料，不抹去其他站点。
- auth 失密钥、恢复至新 generation 或换仓库先取消相关任务、丢弃旧 attempt 和加密待发数据，再从当前本机重新采集；旧空间数据不能转投新空间。

撤销持久化规则：每个scope保存已撤销的loginEpoch集合及actor因果水位；乱序到达的同epoch记录即使从未观察，也因epoch撤销而拒绝。Revoke引用已观察heads并撤销这些epoch；未知新epoch与Revoke并发时一律待确认，不按时间猜先后。压缩只删除已被因果后继替代的payload/head，不能删除其撤销epoch/水位；不得因“当前在线设备均确认”或按天数淘汰长期离线设备的防重放边界。撤销元数据达到预算则暂停此scope并提示通过现有新generation空间恢复路径重新建立边界，不无声删tombstone。协议任务要证明压缩后旧密文/旧设备恢复仍不能复活；需要撤销所有历史密钥持有者的能力不在本机tombstone承诺内。

Git 历史仍可能保留过去的加密版本；关闭开关或移除当前远端文件不等于历史秘密被擦除。需要使旧会话失效时引导站点端撤销/退出所有会话；本功能只管理应用间复制和本地消费，不承诺远端认证服务器撤销能力。

## 13. 性能与资源验收

既往“桥接增加约 1–10 MB、单网页额外约 100–300 MB内存”只是估算，不是本项目测量门槛。实现以相同源码快照、相同 JRE/架构的浏览器前后候选比较：压缩分发包、解包体积、Runtime独立安装占用、缓存分开报告。

按需加载 native library/engine，日常启动不预热、不启动网页；关闭后释放本实例 WebView controller、回调、环境和任务句柄，不能全局杀其他 WebView2/浏览器进程。若采用运行库共享辅助进程，记录可归属资源与退出后残留，不能凭进程名计算本应用全部开销。

固定场景：未打开网页冷启动/书架/阅读路径；一个本地静态登录页首次与二次打开；代表验证码页面人工登录；关闭后稳定期；连续开关 10 次。采集进程树 private bytes/working set、CPU/GPU活动、首帧/可输入时间、文件与句柄、缓存大小。浏览器不启用路径必须无本任务网页进程；重复关闭后不得单调积累 owner/handle，回归阈值根据同机基线和测量噪声在原生任务开始前固定，不实现后放宽。

Cookie revision/delta 事件触发同步，去重和有界 debounce；禁止每帧/每张图片上传。复用现有同步调度，常规会话变化合并到同 scope 的待发最新版；Revoke 不被普通快照合并覆盖。移动后台遵守现有 scheduler/系统限制，不增加常驻保活。

普通书架同步结束后，恢复入口仍可发现已授权的持久会话待发项。发现阶段只查已验证连接、当前 actor、图源目录、策略和本地 SQLDelight 元数据。普通会话须是当前 actor 尚未撤销的活动头，待发撤销单独判断。系统恢复开始时重新校验授权；停用或用户暂停时保留记录，等待重新授权或用户操作。

Windows 调度器和 Android 受网络约束的恢复 Worker 共用 `SyncRuntime` 的恢复期限。有待发会话时，普通同步结束也可安排一次恢复；恢复本身结束但待发项仍存在时，由下一次启动、前台或普通同步重新判断。整个同步报告网络失败时，仍使用已有持久重试期限。Worker 执行前重新读取期限和当前授权，提前唤醒可保留，撤销授权后的唤醒直接结束。

Windows 已确认的受管 HTTP Cookie 写入提供本机变更信号。信号仅包含声明范围、变更版本和事件发生时的本机连接、授权、策略及安装代次。缓存回放、相邻键和相同值与属性均无信号。共享运行时在连接锁内重新校验原代次，同范围保留最新版本，750 ms 内的连续更新共用一次调度。同步期间到达的新事件在当前交换释放连接锁后再进入下一批。首次读取 Git 快照失败且尚未入发件箱时，在进程内按范围保留变更，使用 10、30、120 秒的退避；再次本机修改可开启新一批。已持久入队的记录继续沿发件箱恢复路径。关闭授权、换连接或替换安装会使旧唤醒失效。

Windows 原生网页在打开时固定同一份授权版本。成功归还或完成当次归还的原生投影重试后，只有浏览器确实修改、并已出现在本机已确认快照中的持久声明键会触发同步。取消、失败或旧授权下打开的网页不触发发布。在浏览器打开期间独立写入的受管 HTTP 变化仍按各自的来源和提交时间处理。

Android 在受管 HTTP 发起原生写入或网页打开时固定本机授权版本。只有当前 profile 的已确认持久写入或实际网页归还可提供变更信号，原生回调不能把旧操作归到新授权。网页归还按实际访问 host 匹配声明，普通清除和远端应用走既有路径。WorkManager 按网络约束处理唯一恢复任务，当前任务运行时允许一个等待中的后继，由同一队列锁串行核对和入队。原生 HTTP 的同值写入可能重新触发检查，持久会话摘要与发件箱仍抑制重复发布。

自动会话发布、已排队的撤销重试和冲突中的保留本机操作，每次向 Git 提交写请求前都在账户网络门禁后重新验证租约。请求最终提交与用户授权设置共用同一策略锁。停用后，旧任务保留未确认的发件箱记录，等待当前授权重新准入。已经发出的请求可结束，后续请求逐个受门禁约束。用户明确确认的跨设备退出仍按独立的撤销操作处理。

### 主干集成

主干保留收藏日期与上传分组迁移 47–49，图源会话表和收件箱校验列使用迁移 50–51。应用通过统一的原子迁移入口识别先前预览库的图源会话表族。预览库升级时会补齐主干表，并保留已有密文和校验值。表族不完整或校验列不兼容时，升级事务回滚并保留原库供诊断。

作品详情沿用主干动作排序栏。支持网页的作品可从默认网页动作进入应用内浏览器，系统浏览器仍可从动作栏翻页访问和调整顺序。图源会话新增文案由单独的 i18n 资源模块生成，避免合并后的 JVM 字符串资源类超过方法大小限制。两端共享资源键及翻译。

## 14. 验证与失败处理

每个 roadmap 任务先写执行 production 行为的有效失败测试，再最小实现、同范围复验、按任务检查格式。同步安全、公共 Cookie 机制和协议在使用前完成未实施者独立审查。先用本地 HTTP/HTTPS/代理、两个隔离实例和虚构账号，原生引擎与公开站点人工验收分开。

覆盖矩阵：Cookie属性/局部快照/并发/删除；真实网页登录→请求；原查询代际；插件回调→偏好→HTTP；开关→调度→真实上传/应用；两平台导出/接收；加密None/锁定/错误key/篡改/旧版本；账号冲突/撤销/重启；原生窗口/代理/资源。导航、DI、HTTP均有相应接线测试。

HTTP 受影响行为至少验证成功、空/缺失数据、401/403/429/500、畸形响应；按该任务实际链路限定，不为每个小改动重跑全模块。发生失败保留首次证据，修复受影响范围，其他有效结果可复用。不以 roadmap 完成触发全量、finalParityAudit、正式构建；扩大验证仍按根规则说明具体风险并取得批准。

未知网页能力、Apple API 支持、平台机器和真实站点若阻塞，保持任务未勾选，报告具体边界；不得改必做验收为不适用。功能公共说明仅在用户明确验收后更新，本轮不写 README/website/changelog 的能力承诺。

## 15. 一手资料与计划状态

- [WebView2 CookieManager](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2cookiemanager?view=webview2-1.0.3537.50)、[线程模型](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/threading-model)、[Runtime 分发](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/distribution)、[性能指南](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/performance)。
- [WKHTTPCookieStore API](https://github.com/WebKit/WebKit/blob/main/Source/WebKit/UIProcess/API/Cocoa/WKHTTPCookieStore.h)：Cookie 获取/写入/删除；代理支持必须另做当前平台实验，不由 Cookie API 推导。
- [Android CookieManagerCompat](https://developer.android.com/reference/androidx/webkit/CookieManagerCompat)：按 URL 获取带属性 Cookie，须功能检测；不表示任意版本能全域枚举。
- [Cloudflare clearance](https://developers.cloudflare.com/cloudflare-challenges/concepts/clearance/)：设备绑定边界。

上述资料提供 API 能力；本项目后续原生子集的实际证据见 roadmap §6，不表示整体设计已通过。最初规划轮次的交付物仅为本文与 roadmap；不创建额外 manifest/生成器/状态服务，后续各任务证据集中追加到 roadmap，机器能力状态在既有 parity manifest 中按实际结果更新。
