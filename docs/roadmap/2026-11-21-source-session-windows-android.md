# Windows 与 Android 图源登录态剩余交付计划

从功能工作树 `D:/Codex/worktrees/mihon-source-session-20261115` 的 `2c7cfea948` 接续。Windows 本机 WebView2 登录、Android 原版网页及插件登录、CCC 本地候选归还已有验收。此次交付集中在 Windows ↔ Android，通过应用**现有同步功能**传递允许同步的登录态。上一轮的 Mac M1/M2 留在原计划。本轮从下列第一个可执行项继续。[架构](../architecture/source-session-delivery.md) · [原路线与各平台证据](2026-11-20-source-session-delivery.md) · [已有两端同仓往返](2026-11-19-source-session-followup.md)

## 启动条件与工作量

执行 B、C、D 时，已获授权为再漫画、Komiic 和 CCC 各尝试注册一个专用测试账号。逐源复用已有测试账号，首次使用时从该站官方登录或注册入口办理。注册成功后将测试凭据分别保存到当前 Windows 用户凭据管理器的 `Mihon-Test-Zaimanhua`、`Mihon-Test-Komiic`、`Mihon-Test-CCC`。使用原插件登录，验收记录仅保留脱敏账号一致性和结果。接收端从未登录状态开始，保持密码为空。用该账号有权访问的资源验证登录前后的差异。涉及购买内容时用夹具覆盖。[再漫画](https://zt.zaimanhua.com/) · [Komiic 官网](https://komiic.com/) · [CCC 登录与注册](https://www.creative-comic.tw/zh/login)

同步传输沿用应用现有配置、总开关、按源开关和加密通道。先用 B3 已通过的受密码保护的 Git API 夹具，在 Windows 和隔离 Android 配置中加入同一测试空间。生产同步入口接真实图源，远端服务由本地夹具提供，在当前用户下限制访问，用后清理本轮临时密钥和数据。可证明真实网站与两端应用的往返；报告注明远端形态。用户没有指定现有私人同步空间供验收写入，也无需另开托管账号、新建云仓或读取其日常同步凭据。

预计 A 为 0.5–1.5 小时，B 为 0.5–1 小时预研加 2–4 小时接线与验收；C、D 各预留约 0.5 小时尝试注册并核对现有证据。有真实材料时各预留 0.5–1.25 小时预研和 2–4 小时实施。估算按实际操作计，外部等待单列。原工作树中四处既有未提交改动按用户改动保护。

## 实施与验收

- [x] **A · Android CCC 进入隔离登录失败时保留原账号。** 从审查发现入手，在已识别固定 CCC、已有测试声明的条件下，让打开候选时的安全存储读取抛错。经实际网页入口确认是否误入普通 profile。复现后在识别出 CCC 的边界保留失败状态，提供退出或重试；核对默认网页未加载、原会话可继续请求、候选未发布。保留无线上声明时既有的普通网页和受限提示，以及其他图源的常规入口。覆盖对应原生用例及受影响的已有成功路径。若无法复现，记录触发条件和实测行为，不凭静态怀疑改代码。[网页入口](../../app/src/main/java/eu/kanade/presentation/webview/WebViewScreenContent.kt) · [既有原生测试](../../app/src/androidTest/java/eu/kanade/tachiyomi/data/sync/AndroidCreativeComicBrowserReturnInstrumentationTest.kt)
- [ ] **B · 再漫画 1.6.2，优先完成一个真实源。** 复用已固定签名的 JAR/APK、原插件设置回调和原偏好节点，用获准账号先取得本机登录和受保护章节的基线。再核对访问令牌的有效期、轮换及跨设备使用条件，仅为证据支持的材料接入按源导入/导出。以同一账号做两个独立方向：Windows 登录 → 空白 Android 接收 → 原插件读同账号保护资源；Android 经原回调产生新会话 → 空白 Windows 接收 → 再读保护资源。反向测试清除的是隔离接收配置，保留可识别的同步代次，排除缓存和沿用旧账号。密码留在本机；第二账号切换、过期、开关停用及退出撤销可复用对应夹具，明确实测层级。若本机可读而对端被拒，核对插件版本、令牌是否仍有效以及是否确由该次同步应用，再用一次受控对照判定设备绑定。证据不足时保留未判定，已证实绑定则交付本机支持边界。[现有插件和双端证据](2026-11-19-source-session-followup.md)
- [x] **C · Komiic 1.6.11。** 复用固定插件的成功读图、临期刷新、刷新 401 时零图片请求证据；对比当前两端的 Cookie 应用、退出与同名不同路径保留。只对具体缺口补一个定向失败场景。按上方入口自行注册，登录后确认线上最小 Cookie 组及期限，验证双向接收和重启后读图，随后启用经证实的生产声明。注册受阻时记录具体步骤，继续 D。
- [ ] **D · CCC 1.6.4。** 复用 A 与 S3b 的签名插件、原生 WebView 归还、原目录使用新实例和取消保留旧账号的证据。从 CCC 登录页进入注册，成功后核实线上令牌、伴随 Cookie 和刷新关系；证据充分后补生产声明，经同一同步空间分别向 Windows、Android 归还，原插件读取同账号目录及图片，再核对撤销和相邻域数据保留。夹具里的空认证 Cookie 组只用于本地测试。注册受阻时交付本地归还证据和具体断点。

## 无人值守时如何推进

| 遇到的情况 | 执行者自行处理 | 交付时保留的结论 |
|---|---|---|
| 任一图源尚无测试账号、登录过期或注册需要验证 | 首次自行注册；已有专用账号时用原登录或找回入口。若页面要求当前没有的手机号、邮箱验证或人工操作，记下实际步骤，继续尝试下一图源的注册与线上验收，同时完成受阻图源可独立验证的部分 | 区分注册受阻与同步失败，继续无人值守执行 |
| 无测试云仓或两端连不上本地传输夹具 | 复用 B3 的 Windows/Android 测试拓扑，先核对 Android 转发、两端空间身份与加密解锁，再从失败方向恢复 | 没有真实往返时分别记录单端结果；无需为此等用户开仓 |
| 源站临时异常或账号缺少作品权限 | 先校验同一账号本机访问，换该账号已有权限的资源，短暂故障再试一次；随后转下一个可做项 | 区分站点、作品权限、同步接收和插件读取 |
| 打包、原生环境或前台占用 | 复用未受提交影响的证据；用协调器处理实际编译任务。优先已有离屏 WebView2/API 36 入口。需前台的 Windows 场景排到其余工作之后 | 按实际候选、插件版本和测试空间记录；若触发用户输入保护，按原生验收规则归还桌面 |

每个新增生产行为先走对应真实路径的定向红绿测试。按图源记录两端、两个方向、保护资源判据、开关与退出的证据来源，认证材料和个人作品信息留在测试环境内。最终逐项报告“线上通过”“确认仅本机支持”“夹具通过、线上待验”或“已复现待修”。仅对满足整项验收的任务打勾；账号尚缺时，交付已验证成果和准确断点，无需值守等待。

## 2026-11-21 Windows 与 Android 验收记录

A 已修复。API 36 红测在固定签名 CCC 1.6.4 和测试声明就绪后，注入安全存储读取异常，复现打开普通 WebView。修复后经实际 Android 网页入口注入两处读取故障，网页均未创建，归还记录未变，原插件仍以旧账号完成保护请求。恢复存储后重试进入隔离 profile，另一个用例经系统返回回到原导航栈。正常归还、原目录换用新实例、取消、缺声明的普通网页与受限提示、普通来源合计五项也通过。定向 Kotlin 格式与两份 Debug APK 构建通过，实际安装摘要、签名与隔离模拟器退出均已核对。日志见 `.gradle-coordinator/ccc-a-entry-red-art/preparation-instrumentation.log`、`.gradle-coordinator/ccc-a-entry-green2-apks.log` 和 `.gradle-coordinator/ccc-a-entry-green-art/result.json`。

### 注册完成前的基线

初查时，当前 Windows 用户的凭据管理器尚无三个约定的测试账号条目，官方表单只核对了注册断点。以下夹具使用固定签名插件和合成认证材料。既有 B3 另用签名测试源、回环站点及同一个受密码保护的本地 Git API 夹具，通过 Windows → Android 冷恢复、Android → Windows 冲突选择、授权停用和跨端撤销。两端均保留同站主题 Cookie 和同名不同路径的本机 Cookie。证据见 `.gradle-coordinator/b3-windows-full-two.log` 与 `.gradle-coordinator/b3-e2e-full-two/result.json`。[B3 场景及结果](2026-11-19-source-session-followup.md#第一阶段--让首条受限双向链可信)

| 图源 | 已验证的本机行为 | 线上断点与剩余判据 |
|---|---|---|
| 再漫画 1.6.2 | Windows 固定 JAR 经原设置回调登录，验证过期或受保护章节 401 后重登并读到 200。Android 固定 APK 经原设置回调和合成 HTTPS 验证切换账号、错误凭据与重登。 | 官网首次加载超时，重试打开注册弹窗。弹窗要求用户名、密码、确认密码，以及同意服务协议与隐私策略。提交涉及浏览器当次确认，本轮停在提交前。实际令牌轮换、设备绑定和两个方向的保护章节仍待验。[官网注册入口](https://zt.zaimanhua.com/) |
| Komiic 1.6.11 | 两端原签名 APK 经各自 CookieJar 直接读图、临期刷新后读图，刷新 401 时零图片请求。刷新所需路径与图片路径的发送范围均有断言。精确清除、授权退出与同名不同路径保留沿用 B3 的测试源证据。 | 官网注册页要求邮箱、密码与昵称，并注明完成邮件验证后才能登录。本轮缺少专用收件地址。实际账号身份、最小 Cookie 组、期限、两个方向及重启后读图仍待验。[注册页](https://komiic.com/register) |
| CCC 1.6.4 | Windows 离屏 WebView2 验证同源捕获，生产配置用受控捕获端验证加密归还及实例替换，固定 JAR 的目录和读图使用回环 TLS 夹具。Android API 36 的 S3b 验证原生网页归还、原目录使用新实例读目录与图片，取消后保留原账号。 | 从官网登录页定位到注册表单。表单需要邮箱和两次密码输入，提交即同意条款，浏览器要求当次确认。本轮停在提交前。实际令牌与配套 Cookie 的关系、刷新及两个方向的接收仍待验。[注册页](https://www.creative-comic.tw/zh/signup) |

该阶段三源均为「夹具通过、线上待验」，两端可继续使用既有本机登录能力。后续各源的线上材料、双向验收和生产声明以本页下一节为准。[固定插件与本机证据](2026-11-19-source-session-followup.md#第三阶段--固定中文图源与-macos) · [最近复验与 Android S3b](2026-11-20-source-session-delivery.md)

### 专用账号注册与线上材料初查

再漫画官方网页报告注册成功。Komiic 已完成邮件链接验证，CCC 输入邮件验证码后显示已登录的会员菜单。两封验证邮件通过用户授权的 Gmail 专用别名接收。三个站点凭据已存入本计划指定的 Windows 凭据管理器条目。

再漫画独立 HTTPS 对照使用原插件的登录参数，`/v1/login/passwd` 与随后的令牌登录账号接口均返回 HTTP 200、业务码 0。收到的 JWT 有效期约 30 天。用两个独立客户端再次登录时签发了新旧两个令牌，两者当场都能返回同一账号。Windows 从固定签名 1.6.2 原设置回调登录得到目录，清空本机设置里的用户名及密码后原客户端仍用令牌读到同一账号。匿名账号请求返回 HTTP 200、业务码 99，账号数据为空。受控检查的榜单章节在两种状态下均可读，登录专属章节、实际设备绑定和同步双向仍待验。证据见 `.gradle-coordinator/zaimanhua-live-socks.log`。

Android API 36 也经固定签名 1.6.2 的原设置回调登录成功。清空本机账号与密码字段后，原插件仍通过访问令牌读取同一账号和目录。该用例使用全新隔离应用配置，结果见 `.gradle-coordinator/zaimanhua-live-android-art/`。双端该轮各自登录，只证明服务器能识别该账号和令牌。携带本轮同步代次在空白接收端打开源，以及保护章节差异，另行验收。

再漫画真实双向验收使用同一受密码保护的 Git API 夹具。Windows 原设置回调登录，空白 Android 接收原令牌并读取同一账号和原插件目录，重启复验后由 Android 原设置回调再次登录。新令牌通过同一空间到达另一套空白 Windows 配置，重新打开后仍能读同一账号和目录。两次接收的账号、令牌由随机 HMAC 对照，两次接收的用户名和密码字段均为空。最终构建结果见 `.gradle-coordinator/zaimanhua-final-pair-apks.log`、`.gradle-coordinator/zaimanhua-live-pair-2/` 和同名 Windows 日志。线上测试账号的样本没有发现登录专属章节，保护章节 401、切换账号和重登差异继续以原插件受控 HTTPS 夹具验证。

再漫画两端复用原插件偏好和请求入口，按源登记、原设置提交、请求排空与加密恢复日志一起验证，避免旧登录响应或中断的原生写入覆盖新账号。定向验证覆盖迟绑定源路由、停用同步时的冷启动恢复、正在恢复时访问未知版本、未结算的前像、过期拒绝、按源停用和撤销。生产设置及原版回调回归、Android API 36 原生适配器和待恢复标记、两端定向合同均通过。证据见 `.gradle-coordinator/zaimanhua-focused-final-green.log`、`.gradle-coordinator/zaimanhua-token-projection-green4.log` 和 `.gradle-coordinator/zaimanhua-token-native-final-v2-art/`。

Komiic 线上 HTTPS 探针中，匿名 `accountQuery` 返回 HTTP 200 且无账号，登录及复制到独立 HTTP 客户端后均读到同一账号。登录响应签发一枚持久 `komiic-access-token`，属性为 `Domain=komiic.com`、`Path=/`、`Secure`，`Max-Age=2592000`，同时发送两枚旧范围删除指令。`/auth/refresh` 返回 200 并更换该 Cookie，账号保持一致。`/auth/logout` 返回 200 并清除当前客户端的账号状态，独立客户端留存的副本仍返回同一账号。以原插件使用的阅读页 Referer 请求一个站点可访问图片，匿名和登录均为 200，因此图片字节需与账号查询共同验证。以上为独立 HTTP 探针。当前生产同步合同只接收 host-only Cookie，Komiic 实际域 Cookie 无法直接使用该合同。原插件及双端同步结果另验。

Windows 的固定 Komiic APK 线上基线发现真实目录排序抛出 `ClassCastException`。`komiic-directory-red` 用该签名 APK 和两章回环夹具复现，原 DEX 创建的比较器对象在 APK 转换后退化为普通 `Object`。修复只对原 APK 摘要完全匹配的转换恢复原本的比较器分配。旧转换经 `komiic-reconversion-red` 复现缺少重转换提示，现通过现有入口提示该固定版本重新转换。最终 `komiic-directory-final` 通过两项 Komiic 用例、44 项转换及元数据定向回归和格式检查。线上用例从真实登录和账号查询继续，经原插件读取目录、页列表和图片字节。此项证实 Windows 读图，跨端同步与冷启动后的读图证据仍待补。

CCC 在注册后同一隔离浏览器的独立标签页仍显示已登录。精确网站来源存在 JWT 访问令牌、不透明刷新令牌和账号 ID，本轮未观察到 `isTaskSign`。首页与登录页 URL 观察到六项网页统计 Cookie。`/member` 使用应用同款 `device: web_desktop` 请求头复验时，匿名返回 401，仅加访问令牌并禁用 Cookie 后返回 200，账号 ID 一致。该对照只支持账号证明的最小材料，令牌刷新、保护目录和图片是否依赖伴随材料，以及 Windows／Android 原生归还和跨端接收仍待验。

Komiic 精确域 Cookie 本地接线已验证。Windows 在生产签名安装和平台适配器上复现旧 host-only 声明拒绝站点域 Cookie，随后验证精确采集、替换、清除及同名异路径保留。Android API 36 用原生 Cookie 属性读回验证冷写入，后续独立进程验证冷删除，并回归原签名插件的读图与刷新。第二阶段首次在测试执行前遇到既有通知初始化崩溃，重启同一隔离配置、重装同一测试 APK 后两项通过。证据见 `.gradle-coordinator/komiic-exact-domain-red3.log`、`.gradle-coordinator/komiic-domain-android-green-apks.log`、`.gradle-coordinator/komiic-domain-android-green-native-apks-art/` 及同名 `-resume-install-test-art/`。当前仍需两端经同一同步空间交换真实站点会话。

Komiic 在全新 Android API 36 隔离配置用固定签名 APK 验证了匿名账号查询为空、真实网站登录后账号存在、原插件读取目录、页列表和实际图片字节。原生读取核对了域 Cookie 的作用域、Secure 属性和有效期。用例通过后清理了隔离应用数据，证据见 `.gradle-coordinator/komiic-online-android-art/`。

Komiic 用 Windows 与 Android 的生产声明经同一受密码保护的 Git API 夹具双向接收。空白 Android 重启后收到 Windows 发布的同一枚 Cookie，读取同一账号及原插件目录和图片。Android 在官网刷新出新 Cookie 后发布，另一套空白 Windows 配置核对了新 Cookie、本测试账号和原插件读图。重新打开接收配置后仍可读图。逐次材料和账号比对使用本轮随机 HMAC，记录仅保留测试结果。Windows 官网退出经生产确认链发布撤销，Android 应用撤销后回到匿名，两端均保留同名异路径 Cookie。早期 Android 复跑在测试夹具的双运行时接管同一同步任务时触发所有权检查。隔离夹具改为单运行时后通过，生产所有权检查继续生效。退出 HTTP 证据的八项定向测试、范围内格式检查、Android 两个 APK 构建和 Windows／Android 实际双向验收均通过。证据见 `.gradle-coordinator/komiic-production-and-logout-final.log`、`.gradle-coordinator/komiic-isolated-owner-apks.log` 与 `.gradle-coordinator/komiic-production-live-9/`。

CCC 官网网页脚本通过 `POST /token` 和 `refresh_token` 授权刷新，会把响应中的访问令牌与刷新令牌写回本地，并用 `GET /member` 读取账号。退出调用 `DELETE /token` 并清除网页会话键。后续重新打开隔离浏览器时官网跳到登录页，重新登录需要 CAPTCHA，尚无实际服务端刷新轮换、旧令牌失效、跨设备刷新与撤销证据。原生归还和相邻数据保留继续由 S3b 和本地清除夹具覆盖，线上 CCC 同步声明保持待验。[官网脚本](https://www.creative-comic.tw/js/app.3733dbea.js) · [S3b 原生归还与清除证据](2026-11-20-source-session-delivery.md)

CCC 专用账号通过官网登录验证码后，`/token` 和 `/member` 均返回 HTTP 200。带 `device: web_desktop`、禁用 Cookie 的刷新返回 200 和 7200 秒有效期，同时更换访问令牌和刷新令牌。旧访问令牌马上变为 401，再次提交旧刷新令牌得到 410。当轮新访问令牌继续返回 200，JWT 的账号标识与刷新前、网页存储和 `/member` 的账号标识一致。旋转刷新令牌留在本机。

独立 Windows HTTPS 客户端使用新访问令牌且禁用 Cookie，`/member` 验证同一账号，《台灣特有種》第 1 话的章节和图片密钥请求均为 HTTP 200、业务码 0。匿名账号请求返回 401，匿名章节和图片密钥请求均返回 HTTP 500、业务码 403。官网阅读器加载了该话的画布。该对照确认访问令牌可独立用于已验证的线上资源；固定签名插件、加密同步接收和撤销另验。[章节目录](https://www.creative-comic.tw/zh/book/137/content)

两端固定签名 CCC 1.6.4 将官网访问令牌置入各自既有的加密归还槽后，证明同一账号并经原插件读取第 1 话和图片。Windows 观测到原插件在精确 API 域的请求携带同一令牌，无 Cookie。原插件在匿名状态可取得同话 42 页和相同首图，会员接口仍返回 401。账号证明和原插件实际携带的令牌用于区分会话，首图字节与目录用于验证读取链路。Windows、Android 的生产目录红测均复现固定签名候选不支持同步。Windows 声明、原槽替换和提交后恢复三组定向测试通过。证据见 `.gradle-coordinator/ccc-d-production-catalog-red.log`、`.gradle-coordinator/ccc-d-catalog-1-art/`、`.gradle-coordinator/ccc-d-live-1-art/`，以及 `app-desktop/build/test-results/realSourceAccountTest/` 中具名测试结果。

双端原生浏览器均复现旧归还链拒绝六枚统计 Cookie，随后验证精确声明的六枚可随候选页面存在。归还只改变访问令牌。Windows 原 Cookie 值、路径和到期时间保持一致，Android 默认配置及相邻域数据保持一致。候选注入未知 Cookie 的负例继续被拒绝。Android 还用固定签名插件复验旧加密记录、显式空授权和重装后的匿名状态。证据见 `.gradle-coordinator/ccc-d-windows-native-green.log`、`.gradle-coordinator/ccc-d-android-statistics-3-art/` 和 `.gradle-coordinator/ccc-d-android-authority-2-art/`。

CCC 双向采用同一受密码保护的本机 Git API 测试空间。原生网页归还用受控候选页面复验。线上双向以官网签发的访问令牌作为既有归还槽的测试输入，使用生产同步传送。全新 Android 接收 Windows 发布的会话并重启复验。官网轮换后，Android 发送新令牌，全新 Windows 接收并重新打开。两端均核对了同账号、实际令牌 HMAC、签名原插件的新实例、目录和实际图片字节。Windows 经应用的按源撤销入口清除会话，Android 同步后以新原插件实例保持匿名，两端保留相邻路径数据。双向验收结束后，官网退出清空会话键，留存的访问令牌请求 `/member` 返回 401。证据见 `.gradle-coordinator/ccc-d-pair-windows-1.log` 和 `.gradle-coordinator/ccc-d-pair-live-1/android-art/result.json`。

首次识别账号导致同轮同步提前退出的问题已修复，定向测试验证一次有界重授权，停用再启用产生的新授权不能在旧运行中使用。Android 排空超时和取消、Windows 排空取消导致原实例无法继续请求的问题已修复，持有真实原插件响应的回归均通过。最终定向格式、共享合同、Windows 原生和生产接线、Android 两个 Debug APK 构建、Android API 36 排空和 S3b 原生归还复验均通过。证据见 `.gradle-coordinator/ccc-d-final-focused.log`、`.gradle-coordinator/ccc-d-android-drain-final-art/` 和 `.gradle-coordinator/ccc-d-final-s3b-art/`。

## 2026-11-22 剩余线上验收

**B 再漫画。** 已复核双向同步、重启及账号判据。专用账号无会员权益，匿名与登录查询账号的业务码分别为 99 与 0。此次从官网排行、最近更新选择四部原创作品，通过站点接口逐一比较；其目录分别含 127、10、1、1 个免费章节，各取最新一话，两种状态均允许读取，页数分别为 10、15、34、75。另两部候选在插件搜索中均无精确匹配。当前仍缺一话该账号可读且匿名被拒的站内样本；取得样本后可直接沿用已有双向接收用例验证。结果见工作树内 `.gradle-coordinator/zaimanhua-directed-catalog-probe-v2.log`。

**D CCC。** Windows 专用配置调用生产浏览器入口后，Compose/WebView2 已在官网显示登录表单。官网对此邮箱登录要求人机验证。前次官网测试结束时已经退出，本轮没有可恢复的已认证应用内会话。此次在窗口就绪后取消，未发布令牌，Android 未执行接收、重启读图。本轮仅验证了接收器准备及清理路径。原有真实令牌双向和受控网页归还证据继续有效。记录见工作树内的 `.gradle-coordinator/ccc-native-pair-windows-live3.log`、`.gradle-coordinator/ccc-native-pair-live3/android-art/result.json` 和 `.gradle-coordinator/ccc-native-pair-close-verified.log`。

**连续验收入口。** 复用上轮固定插件和隔离测试环境。在 Windows 发送端与 Android 接收脚本的环境中，将 `MIHON_CCC_NATIVE_EXCHANGE_DIR` 设为同一全新用户私有目录。Windows 经协调器运行以下定向测试；接收器使用已启动的专用空白 API 36 x86_64 模拟器。官网完成登录并点击返回后，测试自动检查原插件实例、账号与图片，发布会话，再等 Android 接收和重启后的验证结果。

```powershell
python scripts/gradle-coordinator.py run --key ccc-native-pair-<run> -- .\gradlew.bat :app-desktop:nativeWindowTest --tests 'mihon.desktop.sync.CreativeComicLiveSessionPairTest.native website login returns through production sync to empty Android' -PincludeSourceBrowserNative=true -PincludeSourceBrowserVisibleFixture=true --offline --no-parallel --max-workers=1 --console=plain --no-daemon
python scripts/ccc-native-pair-receive.py --serial <emulator-NNNN> --avd <专用AVD名> --host-apk <app-x86_64-debug.apk> --test-apk <app-debug-androidTest.apk> --ccc-apk <原版CCC-1.6.4.apk>
```

**B 再漫画补充选样。** 2026-11-22，通过账号接口确认专用账号已登录后，以匿名和登录两种状态分别请求固定插件使用的作品详情。《嗜癖者的玛丽亚》（87281）在官网和插件详情接口都返回空目录。另从官网最近更新选取六部日漫，逐一以官网作品编号核对；再核对已登录个人中心一页推荐的全部六项。两组的每一项在两种状态下均返回零章节，其中推荐页有三部标记需要登录。先前四部原创的受测章节则均可匿名读完页表。官网等级页显示测试账号为 Lv0，升一级的条件包含绑定手机号和积分达到 1；作品接口没有说明不可读与等级之间的关系。此次未取得登录后开放的章节，因此没有请求这些作品的图片，也没有重跑双端冷接收。脱敏记录位于工作树的 `.gradle-coordinator/` 下，包括 `zaimanhua-maria-website-control.log`、`zaimanhua-japanese-directed.log`、`zaimanhua-official-recommendations.log`、`zaimanhua-official-recommendations-rest.log` 和 `zaimanhua-official-level.log`。
