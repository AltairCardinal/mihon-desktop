# Desktop 扩展制品策略

## 目的

Mihon Desktop 优先消费扩展仓库发布的 JVM JAR，避免把 Android DEX 反向转换为 JVM
字节码。APK→JAR 只用于没有 JVM 制品的旧仓库或手动旧制品，不再作为 Keiyoushi 的
默认兼容路径。

Android consumer 的扩展安装仍使用 APK；本策略只约束 Desktop 平台 adapter，不改变
原版 Mihon 的 Android PackageManager、签名和安装流程。

## 选择顺序

1. Desktop 先读取仓库 `repo.json`。
2. 仓库声明 `index_v2` 时，读取 gzip-compressed protobuf 目录。
3. 每个 v2 条目优先选择 `resources.jarUrl`。
4. 只有条目没有 JAR 时，才以 `resources.apkUrl` 进入 APK→JAR Legacy 路径。
5. 未声明 `index_v2` 的旧仓库继续读取 `index.min.json` 和 APK，不影响既有安装。

Keiyoushi 当前同时发布 APK 与签名 JAR；Desktop 的全量兼容调查必须直接测试官方 JAR，
不得再以 Dex2Jar 调查结果代表当前 Keiyoushi 支持率。

## 信任边界

- 已保存的 repository fingerprint 是本地信任根。
- `repo.json` 的 fingerprint 和 v2 index 的 `signingKey` 必须分别与本地信任根一致；
  任一不一致都按 malformed/untrusted catalog 失败关闭。
- 原生 JAR 的每个 payload entry 必须由同一 repository certificate 签名；未签名、部分
  签名或混用签名的 JAR 必须拒绝。
- 原生 JAR 若包含 `AndroidManifest.xml`，认证原始包后再读取其中的 package 与
  `tachiyomi.extension.class`。此新身份路径仅支持明文 XML；解析禁用 DTD、外部实体、外部
  schema 和 XInclude，manifest 上限 1 MiB。存在但畸形、缺身份或 package 不匹配时失败关闭，
  不允许退回类扫描。包含二进制 AXML manifest 的原生 JAR 明确拒绝安装，不复用旧 APK 的
  宽松 AXML 提取器作为新身份认证依据。目录必须提供非空 source ID 集合，运行时集合必须
  与其完全相同；既有 APK 安装及已安装转换 JAR 加载保持原行为。
- manifest 声明的入口可以位于包名之外，SourceFactory 的产品也可以混淆；身份来自已认证的
  manifest，不来自 Java 类名前缀。每个声明入口必须实际存在于候选 JAR、由该扩展 classloader
  定义并成功产出 Source，产品也必须来自该 classloader。任一入口失败即整体拒绝。
  sidecar 的 `strictProvider=true` 使安装校验与后续 reload 都只使用此入口，禁止
  ServiceLoader/扫描兜底。旧 sidecar 默认 false；没有 manifest 的旧 JVM JAR 继续沿用
  package-prefix 校验与原有发现流程，APK Legacy 安装边界保持不变。
- Komiic 1.6.11 的固定签名 APK 可走 Legacy 安装路径。仅已核对的完整 APK SHA-256 与
  单个 `keiyoushi.source.Generated` 同时匹配时，允许该共享入口。先通过仓库签名验证，
  再核对二进制清单包名和非空目录图源 ID，转换后以 `strictProvider` 校验实际入口、
  类加载器归属和图源 ID 集合。其他 APK 继续使用原包名前缀。JVM JAR 的选择优先级不变。
- 签名验证必须先在下载的原始 JAR 上完成。若 Desktop 为平台 ABI 兼容而生成本地运行时
  派生 JAR，只允许执行文档化的窄范围字节码适配，并移除已经失效的原始签名元数据；
  派生 JAR 不得被当作仓库签名制品再次传播或建立新信任。
- APK Legacy 路径继续使用 APK signer 验证。声明 SHA-256 只能提供完整性，不能代替制品
  签名。
- 不允许为了兼容第三方仓库而关闭或弱化上述验证；第三方若只提供未签名 JAR，应先修复
  发布协议。

## 兼容范围与失败处理

- 共享 catalog 当前接受 extension-lib 1.4–1.6；更旧或更新的 ABI 仍显示为不兼容。
- JAR 下载、签名、package、source discovery 或 runtime reload 任一失败时，现有事务必须
  回滚到旧 JAR、sidecar 和 runtime snapshot。
- APK→JAR 保留为 Legacy capability，但不承诺任意历史 APK 都能无损转换；不得继续为
  Keiyoushi 当前 JAR 已解决的问题增加 DEX 类型猜测或扩展特例。
- 重算 JVM 栈帧时优先使用待转换归档内的父类链，允许分支合并到宿主类路径看不到的
  归档父类。缺少已知共同父类时沿用宿主查找和原有回退。转换器只使用归档中的类头，
  不推断中间类型，也不修改已安装 JAR。
- APK→JAR 的失败必须保留“检查输入、准备工作区、DEX 转换、字节码重写、复制资源、发布
  输出、清理”阶段以及原始异常。仅文件被临时占用等可恢复的文件系统失败重试一次；确定性
  的格式、DEX 或字节码失败不得重试。转换失败与随后发生的 source discovery/runtime 加载
  失败必须分别报告，不能统一伪装成“仓库应提供 JAR”。
- APK→JAR 会通过 `FileSystems.newFileSystem` 修改转换后的 JAR；Compose Desktop 的 jlink
  运行时必须显式包含 `jdk.zipfs`。系统 JDK 中测试通过不能证明发布运行时具备该 provider。
- APK 中的 JVM library resource 位于 classpath 根目录，不一定在 `assets/` 下。转换必须同时
  保留安全的根目录/嵌套 classpath resource 和 `assets/`，但不得复制 DEX、`.class`、
  `AndroidManifest.xml`、`resources.arsc`、`META-INF/`、`res/` 或 `lib/`，也不得覆盖 DEX
  转换已经生成的 JAR entry。缺失这类资源可能在 HTTP 响应成功后才表现为 parser 异常；排查时
  必须根据 production 路由记录和异常阶段区分网络失败与扩展运行时资源缺失。
- 已安装的转换 JAR 是安装事务的最终制品，不保留原始 APK；转换规则升级不会凭空修补旧 JAR。
  受资源保留问题影响的既有扩展需重新安装一次，后续安装和更新才使用新转换规则。
- sidecar 记录 `apkConversionVersion`。版本缺失或落后的 `CONVERTED_APK` 产物会停止源请求，并在插件可用页作为同版本更新展示；用户确认更新后，仍通过正常的仓库信任、下载、校验和安装事务重新生成 JAR。
- 部分 Android 扩展在源构造阶段读取 JVM `http.agent` 并假定它非空。Desktop 统一网络层
  初始化时只在该属性缺失时提供 `Mihon Desktop/1.0`，显式 JVM 配置保持不变。此属性只用于
  Android ABI 与请求头兼容，不创建旁路 HTTP 客户端，也不改变代理选择；扩展请求仍必须通过
  production `NetworkHelper` 与按源分派的统一出口。
- 全量网络调查只在显式启用 integration、live-network 和 network-survey 标签时运行，并
  持久化逐制品报告以便附着恢复。

## 验证

- v2 catalog 集成测试必须从真实 protobuf wire shape 经过 production HTTP 和 decoder，
  证明 Desktop 选择 `jarUrl`，并能在 production mapping 损坏时失败。
- Legacy catalog 测试继续证明没有 `index_v2` 时仍选择 APK。
- artifact authenticity 测试分别覆盖错误 APK signer、未签名 JAR、正确签名 JAR 和摘要
  失败顺序。
- Legacy 安装事务测试必须至少用一个可再分发的真实 APK 覆盖 prepare、验证、转换、source
  discovery、commit 与 reload；无再分发许可证的制品只允许由显式集成测试从不可变地址获取，
  并在使用前核对大小和 SHA-256，不得提交进仓库。
- Windows 发布构建必须在发布 artifacts 之前启动刚生成的真实 EXE，以隔离的 loopback HTTP
  制品服务器和临时 profile 执行 production DI、下载、摘要、APK signer、安装事务、DEX 转换、
  source discovery 与 reload，并同时核对内置版本和非空 source 列表。该验收仅允许在
  `--test-mode --headless` 下触发，不依赖窗口标题或 Windows UI 自动化；失败时构建必须终止并
  保留结构化根因。仓库内固定使用有再分发证据的 ManHuaGui APK，CopyManga 等无再分发许可
  制品只在显式本地/在线验收中使用其不可变 SHA-256。
- Keiyoushi Windows survey 对当前 v2 index 中每个 JAR 执行 repository signer 验证和
  production loader 加载，不执行 APK→JAR。
- `SignedManifestExtensionInstallTest` 使用固定签名 WNACG 1.6.0 JAR 验证完整 manager
  安装和 reload，以及目录身份、签名、畸形/二进制 manifest、外部实体声明、
  宿主/缺失/部分入口拒绝。
  修改 manifest 的负例移除已失效签名元数据、仅旁路签名 gate 以单独测试身份边界；
  正常安装和签名负例均使用真实认证。

## WNACG 图片签名链接故障边界

旧 WNACG 1.4.23 扩展解析图片 URL 时丢失 query，真实源请求会收到 HTTP 403“链接已失效”。
上游 WNACG 1.6.0 已保留签名 query，但其混淆 Source 与公共 factory 不在目录 package 下，
此前 Desktop 用 Java 类名前缀代替包身份，导致正常安装被拒绝。本项目修复的是新版安装身份
校验，不修改第三方 parser、代理或阅读器。既有旧扩展需要通过正常更新/安装入口升级；只有
新版正式 EXE 的 production manager 安装成功，并以全新图片缓存取得和解码签名图片，才算
运行时故障验收，绕过安装验证的诊断性加载不能替代该验收。
