# 阅读器接缝回放与性能对照

对应[改进设计](../../docs/research/reader-pairing/2027-01-02-seam-matching.md)和[首轮明细](../../docs/evidence/reader-seams-2027-01-02/README.md)。日常回归只需要仓库中的[稀疏输入](../../domain/src/commonTest/resources/reader/seams/v1)。登录漫画源、原书、联网和 Android 设备均非 JVM 回放的前置条件。

## 素材边界与追溯

- [catalog.tsv](catalog.tsv) 按作品登记分组、分区、来源证据、中心切分原图、天然连接起页、独立分镜起页和人工依据。页号从 1 开始，指下载文件的阅读顺序。逐例方向、标签和两侧索引见 cases.tsv。join 为天然相邻跨页，separate 为天然相邻独立页，cut 为同一图按宽度折半取左右部分，mismatch 为不同场景的两半。切分可来自横图或竖图，验证跨线连续性，不能据此断言原出版物是双页。
- pages.tsv 每行是一个采样输入，id 包含作品、页号、左右半幅或全幅及处理。另含尺寸、原文件 SHA-256、两侧各 194 个 RGB 三元组的 Base64。严格按生产计划从左侧开始，每侧前三列各 48 点，最后书脊 50 点。v1 限制为方向正立、不含透明通道。另有平台真实 PNG、透明度、旋转及裁边测试。若坐标计划改变，即使点数不变也必须重新采集并升版本，旧观测不得套到新位置。
- mirror-order 是交换页序并改 LTR，同一条物理缝只记一次独立结果。另五种压力项只改第二页。shift 将取样行向下偏移图高 1%。skew 将 x 减去 0.009y 并将行下移图高 0.5%，模拟倾斜和偏移。trim 向内偏移页宽 0.8%，行映射为 0.012H + 0.978y。地址四舍五入并限制在原页范围。fade 对每通道做 32 + floor(3c/4)。jpeg 用质量 28 重编码整张原文件再取样。它们是受控扰动，不能冒充五批独立扫描。
- 每次扩充先看原图和前后页，以连续笔画、人物轮廓、框线及版面关系标注，不根据候选得分改标签。证据不足的相邻关系暂存本地，不计分。图源不确定但连接已确认时保留媒介不确定组。新增来源须记录卷话、期号、汉化证据、实际文件线索和反例。作品及同源派生物只能进入一个分区，接触过成绩的留出组后续转为历史回归，重新调参要另留新作品。优先补充有明确扫图署名的周刊与月刊、自然分开的电子连载、书沟残缺、左右翻印与相同装饰边。
- 只在本机忽略目录 `local-data/reader-seams/v1/` 留存授权原件、来源定位和哈希。文件按 `作品代号-三位页号.扩展名` 命名，每页唯一。不要提交原图、整卷、凭据、设备号或私人路径。原件不可用时仍能回放 v1，无法重做解码、改变取样点或重新目视标注。每次增加样本同时更新目录、测试中例数与强制回归项、来源证据和逐例对照。保留旧版输入与失败样本。

## 回放步骤

1. 依仓库验证指南，在相同工作目录串行执行。修改前复制 `domain/build/libs/domain-jvm.jar` 到本机忽略目录并保存 Git 基线。定向行为测试用 `python scripts/gradle-coordinator.py start --key reader-seams-test -- .\gradlew.bat :domain:jvmTest --tests '*ReaderSeamCorpusTest' :domain:jvmJar`。候选也单独保存，不能把旧文件覆盖。两端生产入口的定向范围见首轮报告。
2. 使用相同 Java、Kotlin stdlib 和 Python 3.11+。以下 PowerShell 示例中预先指定 `$stdlib` 为项目对应的 Kotlin 标准库 jar，四个目录均须新建。无平板时把 `$device` 设为 `@()`。如已按真机指南核验目标，指定 `$device = @('--serial', $serial, '--model', $model)`。Android 需已配置的 ANDROID_HOME、build-tools 37.0.0、平台 36、设备 API 31+。脚本只在设备临时目录运行独立 ART 进程并清理本轮文件，不安装应用。

```powershell
$dir = '.test-tmp/reader-seams'
$tool = 'scripts/reader-seams'
python "$tool/run.py" "$dir/base.jar" $stdlib "$dir/A1" @device
python "$tool/run.py" "$dir/candidate.jar" $stdlib "$dir/B1" @device
python "$tool/run.py" "$dir/candidate.jar" $stdlib "$dir/B2" @device
python "$tool/run.py" "$dir/base.jar" $stdlib "$dir/A2" @device
python "$tool/report.py" "$dir/comparison" "base=$dir/A1" "candidate=$dir/B1" "candidate=$dir/B2" "base=$dir/A2"
```

3. 只有扩充、重采或原图复验才需 Pillow。首次已使用 Python 3.14.4、Pillow 12.3.0。使用本轮 run.py 编译出的驱动和生产 jar，另建输出目录，先与历史哈希逐行对照，再决定新版本。跨系统用本机 classpath 分隔符。

```powershell
$cp = "$dir/B1/classes;$dir/candidate.jar;$stdlib"
python "$tool/capture.py" $cp 'local-data/reader-seams/v1' "$dir/recaptured"
```

4. 每个对照都审查 scores.csv 里的新误报、丢失的旧命中、方向对称及低置信样本。脚本会逐项打印由正确变为错误的用例。rawRgbMean 是按实际方向读取不透明 RGB 后的未截断平均色差，仅供诊断。v2 的 Agreement 按文档的距离编码还原，只有结构命中才有值。是否命中和排序距离均取自生产实现。quality.csv 分原始组、作品、媒介、分区、扰动，空分母用 NA。不要只报混合准确率。
5. 报告逐阶段中位数、尾部、CPU、分配、次数、运行环境及干扰。原始计时留在 timings.csv，构建和输入哈希留在 runs.json。输入、平台间得分、页侧、owner 或批次数不一致时停止比较。性能需在同一次评估内以相同参数复测旧版，跨机历史结果仅作参考。仅需归档无法配对的旧基线时可以用 `python "$tool/report.py" "$dir/baseline-only" "base=$dir/A1" --baseline-only`，不可将不同设备汇入一次对比。若修改页侧策略、解码或请求，需另做布局、I/O 和交互验收。

## 多页布局、白边与平板原图回放

[第二期实测](../../docs/evidence/reader-margins-2027-01-02/README.md)以 v2 为基线，v3 只改组页优先级。后续变更组页、原图认证或复用策略时，保留单条接缝回归，同时重放以下窗口。

实机验收 `al-incident` 时沿用[完整下载卷的对照记录](../../docs/evidence/reader-margins-2027-01-02/tablet/README.md)。除了直接续读 176，保留从 175 进入、前进至 178、回访 176/177、再退回 175 的连续操作。逐步核对左右槽位和空白占位。旧版直接续读可以暂时同屏，单次截图会漏检。分开统计触摸到实际画面、原图认证和错误布局出现的次数。

- [layouts.tsv](../../domain/src/commonTest/resources/reader/seams/v1/layouts.tsv) 一行一个 RTL 窗口。用 `id` 标识，`split` 沿用作品分区，`source` 区分自然页序和同图切分。按阅读顺序把 pages.tsv 中的 ID 填入 `pageIds`。第一项 W 是起始宽图边界，现场窗口对应 175，其他窗口用模拟宽图隔离前文。后续页为竖图。边号从 1 开始，编号 i 连接第 i 和 i+1 项。把必须同组和必须分开的边号分别写入 `mustJoin` 和 `mustSeparate`，用逗号分隔，空集写 `-`。边 1 必拆且不计分。每行 `reason` 写明目视依据、竞争关系与模拟部分。
- 没有连续画面的普通页也可以同屏，不能直接把 cases.tsv 的负例当成必拆。未标边记 NA，只查变更。以 `-ordinary` 结尾的窗口保存普通相邻页，以 `-alternating` 结尾的窗口检验白边相向的原书页侧，均纳入普通开销。首个竖页即发生冲突的受控切分用含 `veto` 的 ID，加上 `al-incident` 单独计时。中途冲突由全入口审计覆盖。新增类别时同步更新两个驱动的分组规则、例数断言和报告。
- 对每个竖页做一次从该处打开的审计。完整计划、有原图的局部认证、从空分析逐次补齐后获取的物理帧必须一致。页侧、接缝分数、布局判断分开审查。记录冷启动补齐的唯一页数、认证依赖、缓存命中和扫描步数。新增真实失败时先保留案发页及邻接竞争页，补标签和回归测试，确认旧版本的失败。保持同源分区，另留未见过的作品做泛化验证。

沿用上节的冻结 jar、`$tool`、`$dir`、`$stdlib` 和设备参数。另设 `$aar` 为项目实际使用的 image-decoder AAR 的路径。即使只跑 JVM，本驱动编译仍需要 AAR 和 Android SDK 36。只做离线窗口回放时设 `$native = @()`。核对设备和授权原件后，平板原图模式可设 `$native = @('--originals', 'local-data/reader-seams/v1')`，要求 al-176.jpg 到 al-178.jpg 与登记哈希一致。每次使用新目录，勿把同名旧输出混入结果。

```powershell
foreach ($order in 'ABBA','BAAB') {
    $warm = if ($order -eq 'ABBA') { 8 } else { 32 }
    $runs = @()
    for ($i = 0; $i -lt $order.Length; $i++) {
        $build = if ($order[$i] -eq 'A') { 'base' } else { 'candidate' }
        $out = "$dir/$order-$i"
        python "$tool/layout.py" "$dir/$build.jar" $stdlib $aar $out --warmup $warm --processes 2 --rounds 21 @device @native
        if ($LASTEXITCODE) { throw "回放失败 $out" }
        $runs += "$build=$out"
    }
    python "$tool/layout_report.py" "$dir/summary-$order" @runs
    if ($LASTEXITCODE) { throw "对照失败 $order" }
}
```

布局报告要求同一组内驱动、输入、设备、参数相同，各版本在 JVM、ART 和各次重复中的结果一致。白边优先级对照还要求页侧和原始分数不变。若有意修改评分或取样，先用第一节的独立评分工具核对变更，再按新版本记录预期差异，勿直接取消一致性检查。原图模式只核验该卷已知尾页，其他窗口使用稀疏观测。它测到已认证帧，无法推算触摸至屏幕显示延迟。清理失败时按真机指南核实本轮唯一临时目录和进程后收尾。
