# Windows 图源浏览器原生 port（验收状态见 roadmap）

此目录是由 `WindowsSourceBrowserHost` 经现有 JNA 消费的 Windows x64 C ABI，测试宿主已使用真实 WebView2。仓库已有页面入口/controller 的 production 接线，默认打包与完整用户验收仍按 roadmap 单独收口；本文不作发布可用性声明。宿主冻结、恢复机制和完整 Cookie 能力的实际状态统一见 roadmap，SB-03 接线须满足其前置，不能将 native profile 枚举结果直接当作任意图源的完整会话提交。

## 构建与来源

要求 Windows x64、VS Build Tools 的 C++ x64 工具、Windows SDK，以及独立安装的 WebView2 Evergreen Runtime。使用静态 MSVC CRT 和 WebView2 loader，不引入 .NET runtime，不借用 Edge 浏览器或其他软件的私有 runtime。

SDK 固定为 Microsoft.Web.WebView2 `1.0.3537.50`，官方 NuGet flatcontainer，nupkg SHA-256：`5ea526bbd728adda0da4d31219267e96460494a427e4894c4e09d9f320f4b9aa`。显式准备 SDK 后可离线构建：

```powershell
$env:PYTHONUTF8 = '1'
$env:PYTHONIOENCODING = 'utf-8'
$env:PYTHONDONTWRITEBYTECODE = '1'
# 联网前按本机网络规则设置代理；此开关仅下载固定 SDK，不安装 Runtime。
python scripts/build-windows-source-browser.py --fetch-sdk --output app-desktop/build/generated/source-browser/windows/mihon-source-browser.dll
python scripts/gradle-coordinator.py run --key source-browser-native -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserNativeTest -PincludeSourceBrowserNative=true --offline --no-parallel --max-workers=2 --console=plain
```

`buildWindowsSourceBrowser` 不隐式下载；缓存缺失或 hash 不匹配明确失败，不使用其他版本。缓存及编译产物均在忽略的 `app-desktop/build/`。DLL 同目录包含来源/ABI/架构/源码和产物摘要清单与微软许可证。当前此任务仅在显式 `-PincludeSourceBrowserNative=true` 时接入 nativeWindowTest 并设置单独的资源 property，不改变既有 native reader 测试、preview/正式包依赖。未来默认打包接线须将 DLL、清单、许可证加入统一资源目录，并为 CI/干净快照显式准备该 SDK；不可依赖本机测试目录作为交付地址。

## ABI 与所有权

- `sb_abi`：`80064` 表示 ABI 8/x64；新增固定网页历史命令与历史事件序号，保留 `sb_open_context`、Cookie CDP 命令和焦点意图票据；拒绝 ABI 1–7。初始化先核对全部必需导出及版本，再调用 runtime/profile API；ABI 不符或导出缺失返回 AbiMismatch 并卸载被拒绝的库，不将懒绑定 LinkageError 留到用户导航时。`sb_runtime` 只检测 Evergreen，不自动安装。JVM 从精确资源目录加载 DLL，拒绝不支持的平台和覆盖 profile/runtime/参数的 WebView2 环境变量。

`sb_open_context` 只接收有界 UA、最多 64 个 origin、最多 64 个头（UTF-8 合计 64 KiB）和固定路由 token，不接收任意 Chromium 参数。Direct 强制不使用代理；HTTP 代理固定包含 loopback 不绕过策略；低层 System token 保留 WebView2 系统代理语义，上层不能仅凭 selector 类型认定它与受管 HTTP 等价。Settings2 UA 同时作用于网络与脚本。所有资源类型通过 WebResourceRequested 按 exact scheme/host/port 授权来源头；跨 origin 只移除值仍与来源配置相等的继承头，保留其它独立 SSO 值。处理失败以本地 403 封闭，不记录头或 URL。原 `sb_open` 仍保留无配置的低层兼容路径。配置是本次 owner 的冻结快照；上层负责在来源或路由失效时停止该会话，不借 native 回调读取 JVM 可变配置。

### System 路由快照

`WindowsSystemProxySelector.browserSnapshot` 同时读取既有 HKCU 手动配置与当前连接的 IE 配置。后者使用 [WinHttpGetIEProxyConfigForCurrentUser](https://learn.microsoft.com/en-us/windows/win32/api/winhttp/nf-winhttp-winhttpgetieproxyconfigforcurrentuser)，其三个分配字符串在 finally 中逐个 GlobalFree。两来源必须同意代理端点与绕过规则。无协议 IPv4 回环或 `localhost` 复用受管 selector 的 SOCKS5 能力探测，单一显式 HTTP 保留原协议。规则限主机名、星号通配和 `<local>`，总长度不超过 4096。Native 将 HTTP/SOCKS5 端点和这些规则作为独立行读取并校验，在 Chromium 隐式规则之后应用用户配置。旧 DLL 仍支持原有 token，并会拒绝新增的 SOCKS5 token 和带规则后缀的 HTTP token。明确 Direct 继续要求 JDK 默认 selector 和无 JVM 显式代理 host，禁用手动代理时忽略其残留值。配置变化、读取失败或回环协议缓存失效会撤销原上下文。

`WindowsSourceBrowserProxyTlsNativeTest` 使用真实本地 HTTPS 和有界的 HTTP CONNECT、SOCKS5 隧道，检查受管 Helper 与 WebView2 的主文档、资源、XHR、重定向及绕过出口。测试只复用测试 DLL 的精确 origin/证书 pin，系统代理、注册表、hosts 和系统证书信任保持原样。System 用例通过 production selector 消费注入的配置，实际机器配置的结果另行验收。

JVM `navigate` 的有限 `isCurrent` 准入回调在实际 IO/Host monitor 内、首航 Cookie 播种确认完成后且提交 Navigate 前执行，不进入 STA 或 EDT；拒绝时不提交导航。已经通过最终准入并进入原生的导航不承诺撤回，后续失效由会话 owner 停止并清理。

请求修改前先取得实际 WebResourceRequested deferral。头 API 失败时，只有成功创建并安装本地 403 才正常完成 deferral；无法安装拒绝响应时，先发布 `State.policyFailed`，把实际请求 URI 写为固定无网络的 `about:blank` 并读回确认，在请求与 controller 仍有效时 Complete，随后才排队关闭 controller。固定 URI 的读回本身不作为阻断证明，测试同时要求真实 HTTP 零请求。无法中和或 Complete 失败的请求继续持有，不因 close 重试而完成或释放；STA/registry/profile 所有权保持为 explicit cleanup-pending，不保证该异常能靠重试恢复。不能以 Close 返回成功推断请求已取消。最终关闭仍核对实际 browser 进程及 profile 锁。取得 deferral 本身失败时立即标记失败并请求关闭，不宣称 COM 整体失联时仍有跨 API 原子保证。上层识别该终态，不向失效引擎继续导入，也不因关闭原生窗口解除已提交主 Jar 的 Pending 屏障。

`network-fault` 仅测试 DLL 通过真实 COM 委托与已注册 handler 注入 SetHeader 失败，同时分别注入 CreateWebResourceResponse/put_Response 失败。测试观察真实本地 HTTP、deferral 调用、失败状态、Session 反馈和同 profile 重开；故障导出不进入 production DLL，未开放任意协议入口。
- `sb_open`：配置实例的 `configDir/source-browser/webview2`，创建排他的 `.mihon-browser.lock`。启动到独立 STA 消息循环；验证 runtime 返回的真实数据目录与指定 profile 相同。此 HWND 在组合宿主中作为隐藏 STA/lifecycle anchor；pane/独立窗口比较与形态冻结结论统一见 roadmap §6。
- `sb_call`：导航、全 profile Cookie API 枚举、有限状态，以及 operation 4 的单个 Cookie 精确删除。删除输入仅为 name、原始 native domain、path 三段，以换行分隔，上限分别 1024/255/4096 字符、总长 5377，不传 Cookie 值，不开放通配整站清理。通过公开 `DeleteCookiesWithDomainAndPath` 在 STA 执行；拒绝缺段、多段或非法长度。所有 COM 访问和元数据复制在 STA。队列上限 256、枚举上限 4096、JVM输出上限 4 MiB；不完整、超时或超限明确失败，不截断。异步回调持有独立 owner/promise，不借用 JVM 输出 buffer；超时后的回调不会写已返回的内存。
- `sb_cookie`：保留原 CreateCookie/AddOrUpdateCookie 的三种 SameSite 原始 ABI，不作为完整属性采集或 JVM 播种链路。JVM `navigate(url, initialCookies)` 先完整校验输入与明确未分区知识，再经固定 `Network.setCookies` 写入、`Storage.getCookies` 读回确认所有属性与过期删除，全部确认后才 Navigate；SameSite `-1` 通过省略协议字段保留未指定，0/1/2 分别为 None/Lax/Strict。hostOnly 以 url 且不传 domain 表达，父域 Cookie 明确传带点 domain。其他 navigate/close 不能插入同一 Host monitor 批次。无效或未知输入零写入；原生拒绝/读回不完整时零导航，已经完成的部分写入不承诺回滚，也不修改生产 jar。
- `sb_close`：停止接收、收尾在途回调、解绑事件并在 STA 关闭 controller、释放 COM/HWND，等待对应 browser 进程退出后才释放 profile 锁。进程由实际 WebView 的 BrowserProcessId 取得，打开稳定句柄并检查 PID 和创建时间，不按进程名扫描或强杀。外部等待上限 30 秒；超时、进程句柄获取/身份验证/等待失败均保留 owner 与 profile 锁，调用者必须处理 cleanup pending；等待失败可凭保留的同一进程句柄重试，无法取得可信句柄时不能宣称已清理，须由应用关闭处理。初始化失败清理不成功返回 `CleanupPending(host)`，初始化取消清理不成功通过 `CleanupPendingException.host` 移交所有权，不能丢弃它。
- JVM 方法在 IO 执行，关闭使用不可取消的有限等待；正常关闭幂等。原始 Cookie 的值不进入 toString/日志。原始 Cookie DTO 明确区分 Unknown/Unpartitioned/Partitioned/Opaque，默认 Unknown；不承诺整个浏览器 profile 可迁移，分区 Cookie 不导入生产 Jar。

完整属性仅经固定 `sb_call` operation 5=`Storage.getCookies`、6=`Network.setCookies`、7=`Network.deleteCookies`，没有任意 method、远程调试端口或网页 host object。原生输入限 4 Mi 个 UTF-16 码元，UTF-8 输出限 4 MiB，枚举限 4096；异步 COM 沿用 Host pending、shared-owner promise 和 30 秒等待，不借用 JVM buffer。operation 2 的旧 CookieManager 枚举保留为低层兼容接口，不能据此声明完整属性。

每个 Host 首次使用前，以随机 nonce 在保留的 `mihon-cookie-probe.invalid` 域创建三个 session-only 身份，无网络导航：验证省略 SameSite 的未指定值、显式 Strict 和完整 `partitionKey`（topLevelSite/hasCrossSiteAncestor）。finally 按精确 name/domain/path 清理所有 nonce，并对分区身份携带精确 partitionKey 删除，读回确认没有残留；清理或能力验证不明则返回 NeedsAdapter；探针结果按 Host 缓存，失败的 Host 保持能力不足直到重新打开，只有成功才可声明完整属性。该验证只作用于新随机身份，不改用户 Cookie；不硬钉 Evergreen 版本，也不把旧 Runtime 缺字段猜成未分区。每次枚举继续校验 schema/预算。协议行为参考 [CDP Network](https://chromedevtools.github.io/devtools-protocol/tot/Network/) 与 [Storage.getCookies](https://chromedevtools.github.io/devtools-protocol/tot/Storage/#method-getCookies)；未指定 SameSite 的省略语义见 [Chromium Network handler](https://chromium.googlesource.com/chromium/src/+/refs/heads/main/content/browser/devtools/protocol/network_handler.cc)。

`captureCookies(base)` 仅在能力已证实且该 scope 所有记录明确未分区时返回 Complete；保留 baseline revision/epoch，声明精确 Cookie domain 的全 path coverage。scope 内存在 partitioned/opaque、未知 schema/属性、超限或读取失败时整体 NeedsAdapter，不过滤分区记录后伪造完整空组。`cookies()` 的原始 DTO 保留分区键知识，不可自行降级成可导入的 SessionCookie。

`replaceCookies(scope, cookies)` 先通过共享规则完整验证不可变目标，再在同一 Host monitor 内枚举、删除该 scope 的所有 path、写入并读回核验属性和精确 key 集合；其他站点及 hostOnly 父域记录保留。重复执行同一目标幂等，但逐项 WebView2 调用不是原生原子事务；失败可能留下部分原生组，调用者必须先持久登记待应用状态，并在重试/重启恢复前保留请求屏障。monitor 只保护此 Host 操作，不持 Jar/文件锁等待 COM。

`WindowsCookieProjectionPort` 只绑定已打开的 Host，其 opaque ID 来自 canonical native profile 路径摘要，不记录原路径。仅接受明确未分区且 SameSite 已知的组；UNSPECIFIED 通过 CDP 省略字段保留，UNKNOWN、Partitioned/Opaque 返回 Unrepresentable 并保留待应用状态。实际 scope 含分区记录时在任何用户删除前拒绝，不能把未分区目标覆盖为同 key 的分区组；这不等于任意浏览器会话可迁移。profile 的唯一 `DesktopSourceSessionApplier` 显式登记/撤销 port；读取 ID、创建 service 和应用普通启动不会初始化 WebView2。

每次登记产生独立 lease，即使重用同一个 port 对象，旧 lease 的重复 close 也不能撤销新登记。`DesktopCookieProjectionPort.withLease` 把准入谓词传到真正的 native 执行点：在 IO/Host monitor 排队后、首次读写前复核，并在能力验证和枚举结束、首次用户 Cookie mutation 前再次复核，不能只在协程调度前或 COM 返回后检查。谓词只读 Atomic/volatile 状态，不取工作流、Jar 或文件锁，不调用 COM。该检查后已准入的有限批次可继续完成；同一 Host 后续批次由 monitor 排序。关闭/替换登记后尚未准入的旧批次零写入，投影完成后仍复核 resolver identity，旧结果不能解除新 owner 的屏障。

`sb_storage_abi() = 1` 是可选的 CCC 站点存储读取能力。操作 9 取得已提交的顶层文档代次和有界框架元数据，操作 10 只接受来源、顶层框架 ID 和代次，执行固定的 `accessToken` 读取。正式 DLL 仅接受 `https://www.creative-comic.tw`，回环来源由测试 DLL 单独启用。原生等待对应隔离世界的唯一 Runtime 上下文 ID，并在异步前后复核文档、来源和上下文是否仍有效。脚本限制返回长度，Kotlin 再检查类型和 UTF-8 大小。明确的 JSON null 表示缺少键，失效、异常及超限均表示不可用。旧 DLL 继续提供原有 Cookie 和导航能力。该接口目前供 CCC 接线使用，整组归还、原生应用补偿与同步仍待实现。 [Chromium Runtime.evaluate 协议](https://chromedevtools.github.io/devtools-protocol/tot/Runtime/#method-evaluate)

## 网页历史与返回

固定 `sb_call` 操作 8 不接收 URL 或脚本；在同一 STA 动作中查询 CanGoBack，存在历史时调用实际 GoBack，并返回该动作前的 HistoryChanged/文档导航基线。Host 的 `goBack` 返回 false 仅表示实际没有网页历史，不关闭引擎；Session 此时进入原有返回链，执行 capture/apply 或 Prepared 提交并等待结果，再关闭 native。历史操作失败不会伪装成历史为空并导入。

原生 Alt+Left 消费标准 KEY_DOWN/SYSTEM_KEY_DOWN 的 Alt context bit，仅接受没有 Ctrl/Shift/Windows 附加修饰键的组合；新物理按键才递增 `backRequestedSerial`，WasKeyDown repeats 不再发请求；更高层默认脚本弹窗存在时不退回应用。Session 与工具栏均使用 `backOrReturn`，公开 `historyNavigating` 反映有限异步操作。完成依据真实 HistoryChanged 序号或文档完成计数，不能要求 fragment/pushState 一定产生 NavigationCompleted；focus 元数据通过 StateFlow CAS 合并，避免覆盖并发历史状态。Escape 继续沿原分层返回语义。事件注册/解绑遵循原 STA/弱 owner 所有权，不引入系统键盘 hook。

`WindowsSourceBrowserHistoryNativeTest` 使用真实本地网页、pageshow/popstate、实际 native GoBack 与真实 capture/apply，证明有历史先回网页、无历史才提交返回，并验证同文档历史能及时完成。test-only `history_fixture.cpp` 把标准 Alt+Left COM args 送入已注册 production handler，并用固定带 userGesture 的 Runtime.evaluate 建立 pushState 前置；没有任意脚本参数，也不产生桌面键盘输入。该前置避免把 Chromium 对无用户激活自动历史的跳过策略当作产品 GoBack 故障。隐藏测试不替代可见 Alt+Left 实机验收。API 边界见 [Microsoft navigation events](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/navigation-events) 与 [Chromium history intervention](https://chromium.googlesource.com/chromium/src/+/refs/heads/lkgr/docs/history_manipulation_intervention.md)。

## 组合宿主的原生契约

`WindowsSourceBrowserSession`/`DesktopSourceBrowserWindow` 使用真实 ComposeWindow 与 SwingPanel Canvas 消费此 port；页面入口经单 profile controller 对接捕获/提交，整体进度及验收边界见 roadmap。组合 owner **必须以 `open(visible=false)` 创建 host**，原生 HWND 只作隐藏 STA/lifecycle anchor；`attachTo` 不自动隐藏既有可见 owned-window。宿主形态与实际输入验收状态统一见 roadmap §6，隐藏集成测试不能代替真实键源验收。

`attachTo(parent: Pointer)` 在 IO 的同一 host monitor 内，等待 STA 校验现存同 PID HWND，再同步实际 GetClientRect、controller ParentWindow/Bounds/IsVisible 与 NotifyParentWindowPositionChanged。调用者负责提供真实 AWT peer 并保有它；同 parent 只同步，不重复 reparent。controller 可见性跟随 parent 的实际可见性及顶层未最小化状态，不强制隐藏页面预渲染。挂接后 anchor 的 WM_SIZE 不再覆盖 Canvas bounds。失败可能已完成部分 COM 更新，调用者须保留 owner 并执行 close/retry，不能先移除 Canvas。

`requestFocus(FocusReason)` 的 PROGRAMMATIC/NEXT/PREVIOUS 对应原生 0/1/2。排队动作在 STA **执行当时**检查实际 parent 可见、enabled、顶层为当前 foreground、未最小化，且 parent 或其真实后代已有系统焦点；不满足返回 false。它不激活窗口、不调用 SetFocus/AttachThreadInput、不忙等。无效或关闭的 host 明确失败。Canvas 的 focusGained 才请求进入引擎，尺寸同步不会主动抢焦点；所有异步原生等待均不占 EDT。

Windows AWT 的 Canvas 逻辑焦点可能对应顶层 Frame 的系统代理焦点，不能要求 Canvas HWND 已持有 Win32 焦点后才首次进入 WebView。ABI 4 的 `sb_focus_intent(id,parent,active)` 仅在短 native 数据锁内授予或撤销票据，不进入 STA 队列、不碰 COM、不持 JVM operation monitor；授予只接受已成功 attach 的 parent，返回每次更新不同的非零 generation。`active=0` 撤销同 parent 当前票据。实际 parent 变更先清票并取消绑定，完整 attach 成功后重新发布绑定；失败清票，部分 attach 失败保持未绑定。`sb_close` 一进入便永久禁止新授予并清票，不等排队关闭动作。

`sb_focus_with_intent(id,parent,token,reason)` 仍在 IO/STA 执行。先检查当前票据和 parent 绑定，失效（包括 token=0）返回 `2`，随后才检查原有 Win32 安全条件；有效票据仅额外允许系统焦点恰好为该 parent 的 root HWND，不扩展到任意同根兄弟窗口。OS 条件拒绝返回 `0`，真实 MoveFocus 成功返回 `1`，无效 host/原生错误为负数；旧 `sb_focus` 仍严格要求 Canvas/后代焦点。紧贴 COM 前再次检查票据，撤销在线性化的最终准入检查之前完成时保证拒绝；检查完成后已提交的交接及已进入 COM 的调用不承诺撤回。短锁不跨 COM/队列等待，因此没有“逻辑焦点+Win32 焦点”跨线程原子事务。

组合宿主只在 EDT 确认真实 Canvas 当前持有逻辑焦点、窗口 active 且会话 Ready 后授予；实际失焦、窗口失活/失焦、隐藏、peer 卸载及返回立即撤票。异步任务携带捕获的 parent/token，不能在执行前替旧请求重新授予。`WindowsSourceBrowserFocusIntentNativeTest` 使用真实隐藏 AWT peers、production JNA grant/revoke、实际 STA 队列屏障与真实 controller observer，验证排队后撤票返回 `2`、零 MoveFocus、generation/parent/close 边界及隐藏保护仍返回 `0`。测试专用 handle/barrier/pending 导出不进入 production DLL；这些测试不冒充可见 root-proxy 正向焦点验收。诊断夹具分次取得 native、session 与 EDT 快照，过渡帧非原子，须核对 parent/Canvas 身份和稳定读数后解释。

实际 controller 的 MoveFocusRequested 仅在 attached parent 存在且不是 anchor、未 stopping、reason 为 NEXT/PREVIOUS 时标记 Handled，并递增 `State.focusExitSerial`、记录 `focusExitDirection`（1/2）；owned-window、未知原因保留默认处理。弱 owner 回调不调用 Java/EDT，close 先解绑 token、释放 handler、关闭 controller，再由组合 owner dispose AWT/Compose peer。UI 轮询序号，在自身窗口仍 active 时把焦点交回 Compose；serial 是观测事件，不改变旧 returnRequested 的 sticky 语义。

`WindowsSourceBrowserAttachmentNativeTest` 通过真实隐藏 AWT Canvas 和 COM metadata 验证 parent/三次 bounds 同步、anchor WM_SIZE 隔离、同 parent 零 reparent、隐藏 focus 零 MoveFocus 及 close 不销毁 AWT peer。Tab 退出测试把标准 COM args 送入已注册到真实 controller 的 production handler，只证明 Handled/State/解绑契约，**不代表引擎真实键盘 Tab 越界**。可见焦点成功、双向 Tab、中文输入和跨 DPI 仍必须另记实际观察。

ready 必须同时具有 CookieManager 且初始化 HRESULT 成功，必需事件注册失败不能误报 ready。`test/initialization_fixture.cpp` 仅编入独立测试 DLL：同一 production 源码真实引擎 ready 后，在返回 production JVM factory 前受控注入 E_FAIL；用实际 State/factory 验证 InitializationFailed 及 profile 锁释放。它证明失败契约，不声称 WebView2 自然拒绝注册，也不进入 production DLL 或应用资源。

组合 owner 的受管会话在实际 navigation 完成后进入 Ready。Windows 独立浏览会话可在当前顶层 HTTP(S) 文档发出 `DOMContentLoaded` 后进入 Ready，图片等剩余资源继续加载。原生用 navigation ID 核对当前文档，排除引擎生成的网络错误页。首航超过等待期限会进入 Failed 并保留重试，外部取消仍单独传播。后台状态读取失败不覆盖正常 Returning/Closed。原生 sticky 返回请求每个会话仅响应一次，`onReturn` 失败保留页面且不自动重复保存；用户可通过 Material 返回按钮明确重试。成功返回后先等待 native close，再移除 ComposeWindow/Canvas。`closeAndJoin` 失败通过携带 session 的 pending 异常移交所有权，调用者不得丢弃它；外部强拆 AWT peer 仍违反 close-before-unmount 契约。隐藏 Compose 集成用例通过真实 WM_CLOSE、挂起/失败 owner 回调和实际 Material 按钮语义验证这些路径，不代表可见键盘输入已验收。

Windows 的 HTTP 4xx/5xx 主文档也计为导航完成，使站点的拒绝访问或验证页面保持可交互。`navigationHttpStatus` 可由响应事件提前记录当前顶层文档的 HTTP 状态。仅接受与当前导航 URI 匹配且浏览器标为 document 的响应，跳转中间响应与子资源不计入。导航完成时以 WebView2 的导航结果为准。无 HTTP 响应的传输失败通过 `navigationFailed` 接入共享 owner 的失败状态。新导航清除这些临时状态，Cookie 存储上下文仍只在 WebView2 原有成功条件成立时提交。`WindowsSourceBrowserNavigationFailureNativeTest` 验证主文档 403、连接拒绝和重试，`WindowsIsolatedSourceBrowseTest` 用真实页面与延迟图片验证独立浏览的就绪时点，以及主文档超时后的重试。

## 当前证据与限制

原生测试使用隔离 DesktopPlatformPaths 和本地 HTTP 表单 POST/302，执行原生 CookieManager 读取，再由受控 fixture 把它拥有的完整集合提交给既有 `DesktopAuthenticatedSessionCommitter`/`DesktopCookieJar`，验证同一个 OkHttp Request 从 401 到 200。这段 ticket 拼接仅是测试宿主，不是通用产品会话接线。

已覆盖 HttpOnly、hostOnly、不同 path、session/明确 expiry、Secure 和 SameSite 的原生写入读回，过期删除及首个 HTTP 导航等待播种；`.source.test` 仅验证父域 Cookie 的原生元数据，不代表真实父域网络导航。受控枚举结果还经生产 jar/实际 HTTP 验证。覆盖 DLL 缺失、旧 ABI/缺 ABI/当前 ABI 缺必需导出、无效 owner、profile busy、实例隔离、初始化取消、等待 host 锁时取消导航、重复关闭和重开。兼容 DLL 是小型静态测试源，产物在 `build/windows-source-browser/test-fixtures`，由测试专用参数生成，不进入应用资源。

真实本地 HTTPS 和父域跨 host 导航已通过下述隔离 TLS 夹具验证。冻结网络上下文与通用返回提交已有 production 接线及本地 focused 证据；真实站点和完整路由对照仍以 roadmap 缺口为准；中文 Unicode 键入、本机 DPI/缩放、焦点、默认弹窗及宿主比较的分层证据统一见 roadmap §6，不扩大为实体 IME 或不同 DPI 显示器热迁移已验收；缺 Runtime 的真实环境尚未测。此前只读检查的两张既有 localhost 开发证书均为 UntrustedRoot，未访问其私钥或修改信任；后续测试改用全新 build 目录临时证书，不改变生产 TLS 策略。

最小十次开关检查已通过，完整资源指标验收仍为 NOT_RUN；宿主冻结与 SB-01 完成状态以 roadmap 为准。`WindowsSourceBrowserResourceNativeTest` 在测量前固定：2 次暖机；10 次测量；每次关闭后稳定 250ms，3 次间隔 50ms 的 JVM HANDLE 中位数；每次不超过基线+16，末次不超过基线+8，拒绝全程非递减且至少 8 次严格增长。每次本次 browser/捕获子进程须 5 秒内退出、当前 JVM 浏览器 HWND 数为 0、profile 锁可独占打开。不强制 GC、不自适应放宽阈值。这里只检查此 host 的所有权/句柄收尾，不代表内存、CPU/GPU、缓存、包体或完整 SB-16 基准。日志和累计证据见 roadmap §6。

## 可见中性夹具（仅显式启动）

`WindowsSourceBrowserVisibleFixtureTest` 复用同一 JUnit native runner 和一个本地 HttpServer，不是独立控制服务。默认被 tag 排除；以下命令只供原生操作者准备好后启动，**不因编译或资源测试自动启动**：

```powershell
python scripts/gradle-coordinator.py start --key sb01-visible-20261115-a -- .\gradlew.bat :app-desktop:nativeWindowTest --tests mihon.desktop.network.WindowsSourceBrowserVisibleFixtureTest -PincludeSourceBrowserNative=true -PincludeSourceBrowserVisibleFixture=true -PsourceBrowserFixtureId=sb01-cua-20261115-a --offline --no-parallel --max-workers=2 --console=plain
```

每次须换全新的 id，固定在 `app-desktop/build/source-browser-visible/<id>/Mihon/source-browser/webview2`；已有 profile 会拒绝启动。窗口标题固定 `Mihon — 图源网页`，页面标题为 `SB-01 中性输入夹具`，只含中文输入、记录按钮、缩放元数据和返回按钮，不接触账号。开始时日志立即输出 `SB01_VISIBLE_READY`，包含实际 test JVM PID、实际 java 路径、profile、动态 HTTP 端口/页面 URL、固定窗口标题和本次 `/close` URL；之后输出实际 browser PID。操作者结合这些元数据选择当前 CUA 返回的窗口对象，不能猜句柄或沿用旧 PID/端口。

可靠非 UI 关停：对本次日志中的 `close=` URL 发一次 `POST`（只绑定 127.0.0.1），例如 `Invoke-WebRequest -Method Post -Uri '<本次close URL>' -NoProxy`。同一个夹具主流程随后调用实际 `host.close()`，等待其 HWND/浏览器/profile 收尾，再停止 HttpServer 并输出 `SB01_VISIBLE_CLOSED`。页面返回按钮、Escape、WM_CLOSE 也走该收尾；中性交互等待最多 180 秒，原生调用/关闭仍遵循 bridge 的超时与 cleanup-pending 失败契约，不强杀任何同名进程。测试完成只表示夹具生命周期结果，中文、缩放、焦点等人工观察须独立记录，不能凭 JUnit PASS 声称验收通过。

2026-11-15 首次可见尝试已核对实际进程/profile，CUA 可访问性树有内容，但两次截图均为空白；未派发输入，交互保持未验收。一次本地 POST 正常关停且本实例进程退出。不能由此断定捕获工具或产品哪方故障；续验前保留此缺口，不凭夹具 JUnit PASS 宣称中文/焦点/缩放通过。详见 roadmap §6。

## 隔离 HTTPS 测试边界

`test/browser_fixture.cpp` 直接包含同一 production `source_browser.cpp`，额外导出仅编入 `build/windows-source-browser/test-fixtures/browser/mihon-source-browser.dll`；生产 DLL 不包含 `sb_test_*` 导出或 TLS override。`keytool` 在忽略的 build 目录创建两天有效、只含 `sb01.localhost` 与 `api.sb01.localhost` SAN 的临时 PKCS12；按 UTC 日刷新，不安装系统证书、不改 hosts/系统安全设置，也不加载用户证书私钥。

测试 DLL 仅对本次指定的两个 HTTPS origin（含端口）、精确叶证书 PEM pin、预期 certificate-invalid 错误允许继续；证书决定可能跨端口缓存，因此另用 WebResourceRequested allowlist 拦截其它 origin。结束前解绑测试 handler/filter 并关闭该 host。OkHttp 保留默认 hostname 校验，只信同一临时证书，测试 DNS 仅映射两个固定 localhost 名称且显式 NO_PROXY。该逻辑只服务本地夹具，不能当通用生产信任策略。

`WindowsSourceBrowserHttpsNativeTest` 四项真实测试已通过：TLS 表单 POST/302 跨 host 后原生父域 Secure/HttpOnly/path/expiry Cookie 进入受管生产 jar，使同一原 HTTPS Request 从 401 到 200；Secure Cookie 不发送给普通 HTTP；错误证书 pin 零 HTTP 请求；已批准证书也不能向另一端口发送请求；并检查生产 DLL 不含测试 TLS/presentation 导出。fixture 只提交它拥有的完整会话，不引入 SB-02 reconcile。

## 内部呈现诊断与可见元数据

`test/presentation_fixture.cpp` 也仅进入测试 DLL。它在同一 STA/registry 上读取 controller 可见性、bounds、zoom/rasterization 和 Win32 窗口/DPI/父子/affinity 元数据；CapturePreview 使用内存 IStream、shared owner/promise、在途 pending 计数、8 MiB 上限与 30 秒等待，不读取桌面像素。超时回调不会写已返回的 JVM buffer。

隐藏父 HWND 的受控观察中，controllerVisible=0，首次 CapturePreview 等待超时；随后测试专用 probe 仅调用 controller.put_IsVisible(TRUE)，父 HWND 仍隐藏，controllerVisible=1，内部 PNG 得到正确四色像素。其余元数据为 bounds/client 938×664、DPI 144、per-monitor awareness、rasterization 1.5、zoom 1、affinityKnown=1/affinity=0。此对照只证实该隐藏条件下的引擎呈现，不能判定上次可见空白的原因，也不触发 production 修改。原始元数据、状态和 PNG 留在 `build/diagnostics/source-browser/presentation-<timestamp>/`。

后续可见夹具可显式加 `-PsourceBrowserVisibleDiagnostics=true`：仅此选项改用测试 DLL 创建同一 production host，**不安装 TLS handler、不自动修改可见性、不调用 CapturePreview、不激活或输入**。导航就绪后只打印一次 `SB01_VISIBLE_PRESENTATION_METADATA`，供操作者核对实际 visible=true 的状态；默认选项仍加载生产 DLL。可用 fresh id `sb01-cua-20261115-b`，其余启动和 POST `/close` 方法与上文相同。内部 PNG 与只读元数据均不能替代外部视觉、输入或跨 DPI 验收。

## 焦点事件与 bridge 模块生命周期

网页默认脚本弹窗保留 WebView2 的 `AreDefaultScriptDialogsEnabled=true`。`ScriptDialogOpening` 只在关闭默认弹窗时触发，不能用它无侵入观察默认 UI；本实现通过受支持的 WebView2 CDP receiver 只读观察 `Page.javascriptDialogOpening/Closed`，适用于 alert/confirm/prompt/beforeunload。两个 receiver 均先注册，再异步 `Page.enable`，完成成功才允许公开 JVM factory 返回 ready；失败走既有初始化失败/cleanup-pending 所有权。原始 C ABI 调用者也必须先等 ready，C ABI 的 Navigate 本身没有新增屏障。观察器不读取、记录 message、prompt、userInput、URL 等 payload，不打开远程调试端口、不向网页/JVM 暴露任意协议入口，也不重做默认弹窗。

同步 AcceleratorKeyPressed 回调只读取本 STA 的已观测状态，不等待协议/脚本。默认弹窗 active 时 Escape 留给引擎，并将同一物理按键的 WasKeyDown repeats 保持在该弹窗层，即使 Closed 已到达也不把长按重复解释为返回；keyup 清除抑制，新的物理 keydown 也可清除缺失 keyup 后的旧状态。无更高层弹窗时新的 Escape 仍请求返回应用。close 解绑 receiver tokens、释放观察器，Page.enable 完成回调按既有 pending/shared-owner 规则收尾。

`WindowsSourceBrowserDialogNativeTest` 用真实默认四种弹窗、默认设置与 hasBrowserHandler=true 验证 opening→registered production accelerator→closed；alert/confirm/prompt 还以 HTTP 确认关闭后脚本继续，beforeunload 验证真实离页提示与取消。固定触发/关闭命令仅在 test DLL，无 production 导出。它不生成桌面键盘，标准 COM key args 只证明 handler 契约。WebView2/CDP 文档没有保证 dialog 事件与同步 accelerator 的跨 IPC 顺序，因此真实单次 Escape 仍须末尾实机复验；不得把隐藏测试的顺序推为所有原生键源保证。测试不输出 dialog payload。

production HWND 获得 `WM_SETFOCUS` 后在所属 STA 将 PROGRAMMATIC 焦点请求交给实际 controller，宿主收到 Tab/Shift+Tab 时分别转入 NEXT/PREVIOUS。缺 controller 或已经 stopping 时不转发；普通按键、关闭请求及后续独立用户焦点事件不做全局去重，不在激活/每帧主动抢焦点。语义沿用 [Microsoft 的 MoveFocus API](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2controller) 与 [Win32 sample](https://github.com/MicrosoftEdge/WebView2Samples/blob/main/SampleApps/WebView2APISample/ControlComponent.cpp)。隐藏事件测试通过真实 windowProc、薄 COM 观察代理和实际 controller 委托确认缺接线红绿；本线程 Shift 状态在 probe 后恢复。这不证明可见 DOM/系统焦点或中文输入已验收，也不解释先前 geometry unavailable。直接校准 COM 引发另一窗口通知曾记录两次调用，隔离校准后真正 production 事件均一次，因此没有无证据增加实例去重门禁。

窗口类按实际 bridge DLL 的 HINSTANCE 注册/创建。同模块多 host 复用类时，只有 ERROR_CLASS_ALREADY_EXISTS 且 GetClassInfoEx 返回的 HINSTANCE、原始 class WNDPROC 都匹配才接受；其它注册失败退出初始化，不借用 java.exe 或另一同名 DLL 的类。

JNA 包装对象可被释放，而 WNDPROC 和分离 STA 尾部仍需要 DLL 代码。`sb_open` 在 profile 排他锁成功后、发布 registry/thread/callback 前，以本编译单元静态地址 FROM_ADDRESS 一次性 PIN 实际 bridge 模块到进程结束；每个模块的初始化是线程安全且仅一次。仅 ABI/runtime probe 或 profile busy 尚未进入该阶段时不 PIN；PIN 失败先释放锁并停止。进入初始化后，即使后续创建失败，该模块仍固定到进程结束。PIN 不延长 controller、COM、HWND、browser 进程或 profile 锁，原有 close 仍完整释放这些资源；它也不固定 Evergreen Runtime/browser。原生映像不能在进程内卸载或覆盖替换，更新需要新进程；显式关闭过的 JNA wrapper 不可复用，新 wrapper 只能重新访问同一已加载映像，不能热换代码。

该边界由真实混合回归曾产生的 `mihon-source-browser.dll_unloaded`/0xc000041d 与隔离子 JVM 的错误类归属红测推动修复。`WindowsSourceBrowserModuleLifecycleNativeTest` 使用当前 JDK 的无控制台 javaw、测试专用 UTF-8 ClasspathFile/argfile，在独立进程精确检查 GCLP_HMODULE 和模块文件路径；释放自己公开创建的两种 JNA wrapper 后，用不增引用的 OS 查询确认映像仍在，再混合 reopen。它不反射生产私有字段、不让主测试 worker 承担致命回调，也不构建新的控制服务。17 项指定原生回归已覆盖焦点、混合模块、Cookie/HTTPS、资源、RuntimeMissing 及两种隐藏 AWT 宿主；完整模块/发布测试与可见交互不在这组结果中。

后续可见诊断实际读到 window/controller 均可见（1/1），DPI144、rasterization1.5。纯可访问性输入尝试中，click 返回 coordinate input geometry is unavailable，单次 Tab 后焦点仍在外层窗口；没有键入文字或进行直接赋值替代，中文/焦点/缩放/Escape 仍未验收。实例已通过一次本地 POST 正常关停；不能据此归因于工具或宿主，原始记录见 roadmap §6。
