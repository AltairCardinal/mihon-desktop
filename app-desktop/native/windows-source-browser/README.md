# Windows 图源浏览器原生 port（SB-01 部分实施）

此目录是由 `WindowsSourceBrowserHost` 经现有 JNA 消费的 Windows x64 C ABI，测试宿主已使用真实 WebView2。当前没有作品/图源页面入口、DI 或默认打包接线；不表示用户已经能够使用内置浏览器。SB-03 接线前必须完成 SB-01 剩余验收和 SB-02 Cookie reconcile，不能将 native profile 枚举结果直接当作任意图源的完整会话提交。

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

- `sb_abi`：`20064` 表示 ABI 2/x64；新增 `sb_cookie`，不兼容 ABI 1。初始化先核对全部必需导出及版本，再调用 runtime/profile API；ABI 不符或导出缺失返回 AbiMismatch 并卸载被拒绝的库，不将懒绑定 LinkageError 留到用户导航时。`sb_runtime` 只检测 Evergreen，不自动安装。JVM 从精确资源目录加载 DLL，拒绝不支持的平台和覆盖 profile/runtime/参数的 WebView2 环境变量。
- `sb_open`：配置实例的 `configDir/source-browser/webview2`，创建排他的 `.mihon-browser.lock`。启动到独立 STA 消息循环；验证 runtime 返回的真实数据目录与指定 profile 相同。应用拥有的 HWND 是候选形态，尚未完成与嵌入 pane 的原生比较。
- `sb_call`：导航、全 profile Cookie API 枚举、有限状态。所有 COM 访问和元数据复制在 STA。队列上限 256、枚举上限 4096、JVM输出上限 4 MiB；不完整、超时或超限明确失败，不截断。异步回调持有独立 owner/promise，不借用 JVM 输出 buffer；超时后的回调不会写已返回的内存。
- `sb_cookie`：通过原生 CreateCookie/AddOrUpdateCookie 写入 name/value/domain/path/expiry、Secure、HttpOnly、SameSite；expiry `-1` 表示 session。`navigate(url, initialCookies)` 先完整验证不可变输入，再持同一 host monitor 等待逐项 STA 写入，并通过异步 GetCookies 读回确认值、属性和过期删除，全部确认后才调用 Navigate；其他 navigate/close 不能插入批次中间。无效输入零写入，原生拒绝/不完整读回时零导航；已完成的部分写入仍留在隔离 profile，不是原子事务，不修改生产 jar。每次写入前、读回前和导航前检查取消；已经提交的写入/导航不承诺撤回。等待 host monitor 期间取消已做真实红绿验证，精确发生在写入/确认期间的竞态仍 NOT_RUN。
- `sb_close`：停止接收、收尾在途回调、解绑事件并在 STA 关闭 controller、释放 COM/HWND，等待对应 browser 进程退出后才释放 profile 锁。进程由实际 WebView 的 BrowserProcessId 取得，打开稳定句柄并检查 PID 和创建时间，不按进程名扫描或强杀。外部等待上限 30 秒；超时、进程句柄获取/身份验证/等待失败均保留 owner 与 profile 锁，调用者必须处理 cleanup pending；等待失败可凭保留的同一进程句柄重试，无法取得可信句柄时不能宣称已清理，须由应用关闭处理。初始化失败清理不成功返回 `CleanupPending(host)`，初始化取消清理不成功通过 `CleanupPendingException.host` 移交所有权，不能丢弃它。
- JVM 方法在 IO 执行，关闭使用不可取消的有限等待；正常关闭幂等。原始 Cookie 的值不进入 toString/日志。返回的是 native 属性，不承诺 partition 属性或浏览器 profile 无损迁移；通用完整性、删除和冲突语义属于 SB-02。

## 当前证据与限制

原生测试使用隔离 DesktopPlatformPaths 和本地 HTTP 表单 POST/302，执行原生 CookieManager 读取，再由受控 fixture 把它拥有的完整集合提交给既有 `DesktopAuthenticatedSessionCommitter`/`DesktopCookieJar`，验证同一个 OkHttp Request 从 401 到 200。这段 ticket 拼接仅是测试宿主，不是通用产品会话接线。

已覆盖 HttpOnly、hostOnly、不同 path、session/明确 expiry、Secure 和 SameSite 的原生写入读回，过期删除及首个 HTTP 导航等待播种；`.source.test` 仅验证父域 Cookie 的原生元数据，不代表真实父域网络导航。受控枚举结果还经生产 jar/实际 HTTP 验证。覆盖 DLL 缺失、旧 ABI/缺 ABI/当前 ABI 缺必需导出、无效 owner、profile busy、实例隔离、初始化取消、等待 host 锁时取消导航、重复关闭和重开。兼容 DLL 是小型静态测试源，产物在 `build/windows-source-browser/test-fixtures`，由测试专用参数生成，不进入应用资源。

HTTPS、真实父域网络导航、真实站点、网络策略/代理、返回提交 UI、中文输入、DPI、焦点、弹窗及 pane/owned-window 比较仍未覆盖；缺 Runtime 的真实环境尚未测。本机两张既有 localhost 开发证书在禁用下载/吊销网络的只读系统链检查中均为 UntrustedRoot，因此未访问私钥、导出证书或启动 HTTPS，也未改全局信任或生产 TLS 策略。Secure 元数据及生产 jar 的 URL 匹配测试不能替代真实 HTTPS 发送验收。

十次开关与完整资源指标验收为 NOT_RUN，未冻结最终宿主形态，不勾选 SB-01。后续资源测试须在开始前固定同机噪声/阈值，不能根据实测放宽。日志和累计证据见 roadmap §6。
