# Desktop 图源网页登录与插件登录可行性研究

日期：2026-11-15。状态：研究结论与实施建议，**尚未实现内置浏览器，尚无功能验收包**。

## 结论

需要补齐的是图源认证能力，与 MyAnimeList、AniList 等第三方进度记录无关。当前 Desktop 确实缺少 Android 那种“打开作品网页 → 登录 → 图源 HTTP 请求沿用登录态”的完整链路。

建议采用“共享图源会话契约 + 平台浏览器 adapter + 统一 Cookie 接线”。Windows 首选验证 WebView2，macOS 单独接 WKWebView；直接 JCEF 是需要统一 Chromium 引擎时的备选。**架构方向可以确定，原生嵌入、代理一致性和真实站点登录仍须由小型运行实验决定最终引擎绑定，不把文档 API 能力说成已验证产品能力。**

插件自带登录也要单独补兼容：有输入框不代表插件的登录回调实际执行。不能只增加一个浏览器按钮便宣称所有需要登录的插件都可用。

## 调查基线与证据边界

- 工作区 HEAD：`600367f843e2db609a26247085368c711e52a856`，已有阅读器、同步、网站等其他未提交改动，均未纳入本次修改。
- 经实际 `git ls-remote origin refs/heads/main` 核对，远端 main 为 `ea157fd90e8821b39c0f12fbc59a1cf88e828268`，与本地 origin/main 相同。
- 比对 main 与工作区：本文涉及的浏览器 adapter、WebView/CookieManager 兼容层、偏好转换器、CookieJar 和共享登录会话实现相同；作品详情 Screen 的差异是阅读器点击采集，不改变打开外部浏览器的回调。
- 本轮运行了 3 个指定测试类，共 56 项通过；没有运行 Desktop UI、真实浏览器、真实站点登录、完整模块测试或发布构建。
- 未读取用户实际账号、浏览器 Cookie 数据库或日常配置，不能据此判断某个具体账号的状态。

## 已证实的当前行为

| 链路 | 代码事实 | 对登录的影响 |
|---|---|---|
| Android 网页入口 | `app/.../ui/webview/WebViewActivity.kt` 传入图源 headers，打开应用 WebView | 用户可在应用内访问原站登录页 |
| Android Cookie | `core/common/src/androidMain/.../AndroidCookieJar.kt` 直接读写 WebView CookieManager；NetworkHelper 将其注入 OkHttp | WebView 与受管图源请求共享 Cookie，无需手工复制 |
| Desktop 作品网页按钮 | `app-desktop/.../ui/library/MangaDetailScreen.kt` 的 `onOpenInBrowser` 调用 `externalUrlOpener` | 系统浏览器自己的登录态不会因此自动进入应用 |
| Desktop 登录恢复 | `DesktopBrowserLoginAdapter.kt` 默认 opener 只启动系统浏览器；UI 通过 `DesktopSourceLoginController.submitCookies()` 人工完成 ticket | 已有外部浏览器与手动 Cookie 导入，不是内置网页登录 |
| Desktop 网络 | `DesktopNetworkHelper` 的受管客户端共享 `DesktopCookieJar`，插件路由使用 `client.newBuilder()` | 已有可复用的 HTTP Cookie 与持久化基础 |
| Android WebView ABI | `app-desktop/.../android/webkit/WebViewCompat.kt` 明确抛出 `Desktop WebView engine unavailable` | 类能加载不等于存在网页渲染引擎 |
| Android CookieManager ABI | `app-desktop/.../android/webkit/CookieManager.kt` 使用独立的进程内 host/name map，未接生产 CookieJar，也未保留完整属性 | 使用此兼容接口的扩展自建 CookieJar 可能看不到宿主导入的会话 |
| 插件偏好点击 | `source-api/.../PreferenceScreen.kt` 对普通 Preference 返回 null，未保留 click/change listener | 以“登录”按钮或 change listener 发起认证的插件缺少执行链 |
| 插件文本偏好 | `SourcePreferencesScreen.EditTextRow` 确认时只写 prefStore；`DesktopAndroidPreferenceAdapter` 仅补输入校验器 | 保存账号/密码字段不能证明插件登录请求已执行 |

偏好存储亦存在条件性风险：Desktop 页面使用 `/mihon/source_$sourceId`；兼容 `Preference.getSharedPreferences()` 固定返回 `source_prefs`，映射为 `/mihon/source_prefs`。显式使用 `Context.getSharedPreferences("source_$id", ...)` 的插件可映射到相同节点。应按真实插件读取方式核对，不能概括为所有插件均写错位置，也不能盲目迁移全部设置。

## 引擎比较

| 候选 | 适用性 | 必须解决的问题 | 建议 |
|---|---|---|---|
| Windows WebView2 | Chromium 系引擎，原生 API 支持读写、删除 Cookie，含 HttpOnly 等属性；运行库可独立更新 | Compose/JVM 到 COM 的原生桥、STA/UI 消息循环、窗口嵌入、独立 profile、缺运行库反馈 | Windows 首选实验 |
| macOS WKWebView | 原生网页组件，提供 WKHTTPCookieStore | JVM/native 绑定、AppKit 主线程、Cookie/导航/代理和打包验收 | 与 Windows 共用业务契约，另做平台实验 |
| 直接 JCEF | 可返回 AWT Component，便于 SwingPanel 接入；同一 Chromium 系引擎可服务多个桌面平台 | 本机库及辅助进程分发、引擎升级、签名、JDK flags、profile 与代理隔离；具体 binding 不能默认完整暴露 CEF C++ API | 跨平台统一引擎备选 |
| 直接套用 KCEF 教程 | 有 Compose 接入范例 | 上游已归档且明确不推荐使用，维护与浏览器版本风险实际存在 | 不作为新依赖默认方案 |
| 系统浏览器 + 手工 Cookie | 已有 fallback | 无通用接口自动取得任意图源登录后的 Cookie；普通网站也没有宿主自有 OAuth 回调 | 保留辅助出口，不满足本需求的自动接线 |

Microsoft 明确要求生产 WebView2 使用 WebView2 Runtime，不能依赖已安装的 Edge Stable 浏览器充当运行库。不能因机器有 Edge 就认定原生浏览器组件可用。当前仓库中的 `compose-webview:0.33.6` 是 Android 单平台库，也不是已接好的 Desktop 引擎。

首选 WebView2 是基于本项目现有平台 adapter 边界、Cookie API 与运行库维护成本的工程判断；本轮没有下载引擎或执行原生嵌入，不提供虚假的兼容性通过结论。

## 建议实现

### 1. 用户入口与反馈

- 作品详情保留“在外部浏览器打开”，增加“在应用内打开”；图源浏览页提供同一个内置网页入口。进度记录按钮继续负责原有第三方平台功能。
- 内置网页显示站点域名、返回/前进、刷新、返回应用以及清除此站登录态。窗口或页面由 Mihon 管理，不借用用户日常浏览器 profile。
- 初次只提供完成登录所需的浏览能力，不扩展成通用多标签浏览器、密码管理器或浏览历史同步。
- 返回应用前完成 Cookie 读取与同步；读取失败允许重试并保留旧会话。关闭、取消、提交中的返回行为分别定义，沿用已有 ticket 的单次完成和过期回调拒绝机制，不让迟到回调修改新会话。
- 登录恢复路径只重试仍有效的原失败请求；普通详情网页返回不自动触发书架批量更新或下载。反馈“登录态已更新”与“请求已恢复”分开；存在 Cookie、页面加载完成都不能单独证明账号认证成功。
- 清除此站会话需要确认，影响浏览器及受管 HTTP Cookie，不能清全部站点。浏览器后续同步不得重新带回已清除的旧登录态。

### 2. 统一 Cookie 桥，保留现有生产链路

复用 `SourceLoginSession`、attempt/ticket 生命周期、`AuthenticatedSessionCommitter` 与 `DesktopCookieJar`，不另建第二套 HTTP 客户端或账号数据库。浏览器平台 adapter 负责网页和原生 Cookie API；共享核心负责 Cookie 身份、合法范围、合并、提交及失败状态。

关键接线：

```text
作品详情 / 图源浏览 / 认证失败恢复
  → 固定 source、扩展归属、目标网址、headers 与网络策略
  → 平台内置浏览器（Windows WebView2 / macOS adapter）
  ⇄ Cookie 桥（初始播种、更新、删除、过期、并发冲突）
  → 现有 DesktopCookieJar
  → 实际扩展请求 / 章节加载 / 阅读图片 / 下载请求
```

必须满足的边界：

1. **读取完整元数据**：使用原生 Cookie API，不能用 `document.cookie`。保留 name/value/domain/hostOnly/path/expiry/Secure/HttpOnly；浏览器仍保存自身所需的 SameSite 等属性。现有 AuthenticatedCookie/OkHttp Cookie 模型没有完整浏览器属性，不能把经 OkHttp 转换后的 Cookie 当成浏览器 profile 的无损备份。
2. **不能直接覆盖半份快照**：`commitAuthenticatedSession()` 当前会移除对目标 host 可发送的旧 Cookie。按某个 URL 读取的浏览器快照可能漏掉其他 path，不能直接替换整站。定义明确的域范围快照，或增加原子增量合并；普通网页登录优先使用按 `(name, domain, path)` 比对的增量。
3. **处理并发与删除**：打开时保存基线，返回时计算浏览器相对基线的变化；HTTP 期间未被浏览器修改的 Cookie 不能被旧快照覆盖。相同 Cookie 双方均修改时检测冲突并重新同步，不能盲目最后写入胜出。退出、Max-Age=0、过期和空快照应有明确语义。
4. **只交换图源可消费的会话**：按真实目标 host/domain/path 校验。SSO 可在网页中跳转，但不把身份提供方或无关站点的全部 Cookie 导入图源。API 使用另一 host 时显式定义并验证目标集合，不通过放宽公共后缀或全域导入解决。
5. **会话存活语义**：当前 CookieJar 只持久化有明确有效期的 Cookie。应保持 Android/共享契约，不把 session Cookie 擅自改成一年有效；原生 profile 与 HTTP Cookie 重启后的恢复也须按同一政策处理。
6. **统一清除与兼容层**：让受支持的 Android CookieManager ABI 使用同一个 Cookie port，保留 domain/path/expiry 等语义，避免宿主 jar、兼容 map、原生 profile 三份独立登录态。任意插件自建 CookieJar 不保证自动受管，必须如实标明并专项验证。
7. **实例隔离**：browser profile 从 `DesktopPlatformPaths` 的实际配置/恢复实例身份派生；主实例、preview/test、恢复实例不能共用日常浏览器目录。同一域名默认保持 Android 的域共享语义，不无故改成每作品独立账号。

### 3. 图源请求上下文与网络出口

现有 `DesktopBrowserOpener` 只有 URI 和 completion，不足以承载源身份、headers、User-Agent、代理及 profile。扩展桌面浏览器请求上下文，在进入引擎前固定真实 source 与当前扩展归属；沿用已有失败隔离边界获取元数据。

网页登录与插件 HTTP 不必共享同一个底层网络栈，但要使用一致的有效出口和必要的 UA/headers。WebView2 的环境参数、JCEF 的 context/进程配置都需要单独适配现有全局/插件网络规则，不能默认继承 OkHttp 的 ProxySelector、DoH 或插件自建客户端配置。

最小版本可以串行处理网页登录，避免不同插件策略互相覆盖；不要求所有普通 HTTP 请求停机。若当前引擎不能准确表达某个已配置策略，应明确反馈并保留外部出口，不能静默切直连。浏览器实际导航与插件 HTTP 的出口一致性必须用本地代理夹具验证，而不是以 TCP 连通代替。

### 4. 插件自带登录独立补齐

- 偏好描述保留必要的原始 action/change 回调或可执行 handle，传递原扩展对象，不能复制一份登录实现。
- 普通登录按钮可实际触发；文本确认先调用插件 change listener，尊重其返回值及自身持久化约定，不能一律先写入/重复写入。
- 核对 SharedPreferences 的真实命名空间、敏感输入类型、异步请求、成功/失败反馈和插件更新后的 handle 失效。
- 支持复用宿主 HTTP、CookieManager 的登录；涉及 Android Activity、任意 Dialog、后台 WebView 脚本或其他尚不支持 ABI 的插件，应逐项 adapter/明确失败。新增宿主内置浏览器不等于完整实现 Android WebView API，也不自动解决依赖 WebView 解析章节的扩展。

## 最小实施与验收顺序

以下为建议的工程任务边界，不是已完成 roadmap，也不授权完整模块测试或正式发布。

1. **原生引擎小型实验**：只用隔离 profile 和本地站点，Windows 验证真实 WebView2 嵌入、表单/302 登录、HttpOnly、子域与 path Cookie、返回、进程退出、代理一致性；失败才评估直接 JCEF。实验通过再锁定 binding 和分发方案。不要先搭建完整浏览器产品。
2. **会话桥红绿测试与实现**：先写真实 HTTP 401→登录→200 的失败测试，再接浏览器 Cookie 桥；增加并发 Set-Cookie、登出、过期、清除、写盘失败回滚和实例隔离。覆盖实际 HTTP 消费端，不能只断言内存里出现 Cookie。
3. **真实入口接线**：Compose 真实点击作品详情与图源入口，验证 Screen/DI、网页返回、焦点、必要 headers，以及原失败请求只重试一次。覆盖页面离开、源切换/插件替换后的旧回调。
4. **插件设置登录契约**：一个通过 change listener 认证的 fixture、一个点击登录 fixture，加代表性真实扩展；执行真实回调到网络再到持久化，不以“设置项可见”作为登录通过。
5. **代表站点与平台体验**：普通表单登录、SSO/验证码、插件自带登录分别验收。Windows 先出 preview；macOS 要有自己的原生与打包证据。无法验收的平台保留明确缺口，不直接宣布双端完成。

预计原生桥实验约 1–2 人日；Windows 的可用网页登录、Cookie 及入口接线约另需 3–5 人日；插件登录兼容按具体插件约另需 1–3 人日。macOS 适配和特殊图源另估。以上是根据当前代码的粗估，不是交期承诺；原生桥、代理或站点实验失败会改变方案和成本。

Cloudflare 等验证不保证对所有内嵌浏览器通过。其官方文档将自定义/内嵌浏览器列为有限支持，自动化浏览器不适合作为生产挑战通过证据。真实用户交互验收与本地 Cookie 自动化测试分别记录。

## 本轮实际验证

经 `scripts/gradle-coordinator.py` 在当前 worktree 串行运行，协调器 key 为 `source-login-research-focused-20261115`：

```powershell
python scripts/gradle-coordinator.py run --key source-login-research-focused-20261115 -- .\gradlew.bat :core:common:jvmTest --tests eu.kanade.tachiyomi.network.DesktopCookieJarTest --tests eu.kanade.tachiyomi.network.DesktopCookieJarPersistenceTest :domain:jvmTest --tests tachiyomi.domain.source.service.SourceLoginSessionTest --offline --no-parallel --max-workers=2 --console=plain
```

| 测试类 | 结果 | 可支持的结论 |
|---|---|---|
| DesktopCookieJarTest | 21 通过，0 失败/错误/跳过 | 现有 Cookie 属性匹配、原子提交及失败恢复等行为具备有效基线 |
| DesktopCookieJarPersistenceTest | 8 通过，0 失败/错误/跳过 | 现有持久化及 session/expiry 边界可复用 |
| SourceLoginSessionTest | 27 通过，0 失败/错误/跳过 | 现有会话校验、取消、超时与提交结果契约可复用 |

Gradle `BUILD SUCCESSFUL in 55s`，协调器 exitCode=0。结果来自本轮 XML，不从日志名称推断。日志位于忽略的 `.gradle-coordinator/source-login-research-focused-20261115.log`，不是产品交付物。

以上 **56 项没有执行真实 WebView2/JCEF/WKWebView**，也没有覆盖当前尚缺的插件登录回调或自动浏览器 Cookie 桥。本轮只新增研究文档，没有 production 修改，没有声称 bug 已修复。

## 一手资料

- [WebView2 CookieManager](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2cookiemanager?view=webview2-1.0.3537.50)、[Cookie 属性](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2cookie?view=webview2-1.0.3537.50)：原生 Cookie 获取、更新、删除与 HttpOnly/expiry 等属性。
- [WebView2 数据目录](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/user-data-folder)、[线程模型](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/threading-model)、[运行库分发](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/distribution)：profile、STA/UI 线程及独立 Runtime 要求。
- [WebKit WKHTTPCookieStore 头文件](https://github.com/WebKit/WebKit/blob/main/Source/WebKit/UIProcess/API/Cocoa/WKHTTPCookieStore.h)：原生 Cookie 获取/写入/删除接口。
- [JCEF CookieManager](https://github.com/chromiumembedded/java-cef/blob/master/java/org/cef/network/CefCookieManager.java)、[CefBrowser](https://github.com/chromiumembedded/java-cef/blob/master/java/org/cef/browser/CefBrowser.java)、[CefSettings](https://github.com/chromiumembedded/java-cef/blob/master/java/org/cef/CefSettings.java)：HttpOnly Cookie 枚举、AWT component、profile 与辅助进程配置。
- [jcefmaven](https://github.com/jcefmaven/jcefmaven)：分发与平台/JDK flags 限制；具体可用版本须在原生实验中固定。
- [KCEF 上游](https://github.com/DatL4g/KCEF)：已归档并明确不推荐使用；[Compose WebView 安装说明](https://kevinnzou.github.io/compose-webview-multiplatform/installation/)区分 Android 单平台库与多平台库。
- [Cloudflare 支持的浏览器](https://developers.cloudflare.com/cloudflare-challenges/reference/supported-browsers/)：嵌入式浏览器、自动化及真实环境的限制。
