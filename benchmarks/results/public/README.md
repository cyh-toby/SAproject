# Java 死锁工具的统一实验

[判定汇总](../comparison.tsv) · [复用 JVM 的计时汇总](../reused.tsv) · [运行环境与哈希](../comparison.json) · [146 个公开入口](unified.tsv) · [292 组固定输入](../../jpf/unified.tsv) · [源码清单](inputs.tsv)

每个工具都运行同样的两组测试。公开组比较覆盖范围，固定输入组用事先给定的答案比较精确率、召回率。判定实验保留全部超时和未完成的入口。

| 公开组 | 死锁或候选 | 未发现或无候选 | 未知 | 明确率或候选完成率 |
|---|---:|---:|---:|---:|
| 本工具 | 41 | 62 | 43 | 103/146（70.5%） |
| JPF | 49 | 65 | 32 | 114/146（78.1%） |
| iGoodlock 候选生成 | 36 | 86 | 24 | 122/146（83.6%） |

本工具与 JPF 都给出明确结论的 97 项里，40 项都报死锁，56 项都未发现死锁。唯一分歧为 `DiningPhil`。另有 6 项仅本工具得到结论，17 项仅 JPF 得到结论，26 项均未知。

| 固定输入组 | 正确报告 | 误报 | 漏报 | 精确率 | 召回率 |
|---|---:|---:|---:|---:|---:|
| 本工具 | 69 | 0 | 0 | 69/69（100%） | 69/69（100%） |
| JPF | 69 | 1 | 0 | 69/70（98.6%） | 69/69（100%） |
| iGoodlock 候选生成 | 13 | 3 | 56 | 13/16（81.3%） | 13/69（18.8%） |

三方均完成了全部 292 组固定输入，69 组存在死锁。JPF 的误报是 [TwinWake(13)](../../jpf/README.md)。iGoodlock 的漏报里有 24 组来自同一个程序 [VersionedRoute](../../routing/VersionedRoute.java)，它们的等待环包含 `join`。各组都按程序与输入的组合计数。

## 输入与计时

[Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062) 提供 54 个入口，[CalFuzzer](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b) 提供 54 个测试入口和 15 个源码入口，[UCLA Baseline](https://github.com/ucla-pls/baseline/tree/9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91) 提供 13 个，[JPF examples](https://github.com/javapathfinder/jpf-core/tree/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/examples) 提供 10 个。每行的 `id` 对应 [inputs.tsv](inputs.tsv) 中的源码、参数个数和编译目录。全部入口都参加对照，`group` 仅用于重现早期分组实验。

- 143 个入口无命令行参数。`jd-other43` 和 `jd-other44` 使用上游 Monte Carlo 的 `Data/hitData`，脚本在运行前核验 SHA-256。
- 两个电梯入口 `cal-TestDeadlock5` 和 `jd-other40` 都传入文件名 `1`。文件内容为 `3 2\n1 1 3\n2 3 1\n0\n`。三个工具分别使用内容相同的副本。`jd-other40` 的上游 `Controls` 构造函数未初始化楼层对象，JPF 在首次按键时报告空指针异常，该项记未知。
- `jd-other48` 传入 `1 2`，指定 1 轮迭代、2 个工作线程。
- [七组自建程序](../../jpf/README.md)以类名和实参组合去重，共 292 项。编译时逐项核对原始标签。对 `main(int, ...)`，JPF 和轨迹采集器通过转调入口解析整数，本工具直接分析原方法并绑定相同实参。

判定实验在 Windows、Temurin 17.0.20.1+1 下串行运行。用种子 731 打乱用例顺序，同一用例依次交给三方，每次将首个运行的工具向后轮换一位。各项采用独立进程和 30 秒外部时限，便于强制终止超时搜索。原始判定表中的 `*_ms` 字段保留了这批进程的测量记录。报告和演示文稿的用时均来自下面的复用实验。两项实验都使用 `-Xmx512m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2`。

[复用 JVM 的计时脚本](reuse.py)为每个工具、每个测试组分别启动一个 JVM。公开组选择本工具与 JPF 都有明确结论的 97 项，自建组使用全部 292 项。三方按同一顺序运行。iGoodlock 在公开组的 `jpf-example-oldclassic` 上返回未知，这次调用也计入耗时。整批运行设有外部时限。

[计时入口](TimedCalls.java)直接调用分析工作进程的入口、JPF 的 `main` 或 iGoodlock 适配器的 `main`。从入口调用到结果输出完毕，包含参数解析、前端加载、分析和报告输出。用种子 731 打乱顺序，完整预热一轮，再按该顺序及其逆序各测一轮。逐次核对判定、本工具的见证重放、JPF 新状态数及 iGoodlock 的轨迹和候选数。[两轮逐项记录](reused.tsv)以纳秒为单位，每项取两轮平均值，再对各项取中位数，得到[完整分析耗时](../reused.tsv)。

## 如何判定

- **本工具**使用普通循环总预算 7、调用深度 4、线程创建深度 3、线程数上限 16。报告等待环或全局阻塞时，计分脚本检查事件重放结果。界内未发现和未知分列。
- **[JPF](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)** 使用默认搜索。检查入口、参数、结束标记、新状态数和搜索截断。仅将 `NotDeadlockedProperty` 的死锁报告计为阳性。无错误且到达正常终态计为阴性。异常、内存不足、超时和未完成的搜索计为未知。
- **iGoodlock** 使用 CalFuzzer 的 [GoodlockDS](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/javato/activetesting/igoodlock/GoodlockDS.java) 和原版重入过滤器。[适配器](GoodlockTrace.java) 从第一条 JPF 轨迹采集应用程序的监视器操作、同步方法和终态阻塞的加锁请求。首条轨迹在正常结束或阻塞前发生回溯、重复状态或异常时记未知。候选搜索不限环长，时间包含轨迹采集。实验只运行候选生成阶段，不执行 CalFuzzer 的后续调度验证。单条轨迹无候选只表示这次没有发现锁序环。

`comparison.tsv` 中，`completion_pct` 对前两种工具表示明确率，对 iGoodlock 表示候选生成完成率。`positive` 统计报告阳性的用例数，每个用例只计一次。精确率为 `tp / (tp + fp)`，召回率为 `tp / labeled_positive`。后者的分母包括返回阴性的已知死锁和返回未知的已知死锁，分别记在 `negative_on_positive` 与 `unknown_on_positive`。

公开程序缺少统一的独立标签。只在 JPF 有结论的 114 项上计算相对指标，其中 49 项为死锁。本工具的精确率为 40/40，召回率为 40/49，iGoodlock 分别为 33/35 和 33/49。JPF 未判定的入口上，本工具报出的 `jd-three` 和 iGoodlock 报出的 `jd-simple` 各记一次 `unscored_positive`。JPF 自身在这组数据上的精确率与召回率留空。固定输入组使用每个用例的 `expected`，三方都按同一份答案评分。

## 复现

使用 Python 3.10 以上版本和 JDK 17，确认 `java` 和 `javac` 在 `PATH` 中。将上面四个仓库放在 `build/upstream/`，其中 `jpf-core` 需同时包含 examples 和 java-17 的指定提交。从仓库根目录执行以下命令。

```powershell
.\gradlew.bat :analyzer:fatJar
$b = "benchmarks/results/public"
$u = "build/upstream"
python -B "$b/prepare.py" "$u/Java-Deadlocks" "$u/calfuzzer" "$u/baseline" "$u/jpf-core"
python -B "$b/prepare_tools.py" "$u/jpf-core" "$u/calfuzzer" "$u/Java-Deadlocks"
python -B "$b/compare_all.py"
python -B "$b/compare_all.py" --fixed
python -B "$b/score_all.py"
python -B "$b/reuse.py"
```

前两步 Python 脚本分别新建 `build/public/inputs` 和 `build/public/references`。已有这两个目录时可复用原构建。每项的命令、退出状态、计时和原始报告保存在 `build/public/paired` 或 `build/public/fixed` 下。中断后以相同命令继续，脚本核验环境和命令后跳过已完成项。重新计时可分别指定新的 `--out` 目录，再给 `score_all.py` 传入对应的 `--public-dir` 和 `--fixed-dir`。

复用 JVM 的日志保存在 `build/public/reused/`，复测可用 `--work` 指定新目录。只核对已保存的数据时，运行 `python -B benchmarks/results/public/score_all.py --check` 和 `python -B benchmarks/results/public/reuse.py --check`。这一步无需 JDK 和上游仓库。

## 界限实验与旧记录

[早期分组实验](archive.md)保留符号参数测试、分组计时及当时的工具对照。默认配置的旧批次中 `Philo` 超时，这次串行测量在 12.44 秒内完成，得到界内未发现，其余 145 项判定相同。[单项复查](checks.tsv)显示，普通循环预算增至 12 后可检出 `SimpleWhile` 和 `DiningPhil`，调用深度增至 10 后可检出 `PhilosophersStandalone` 和 `PhilosophersDynamic`。这些复查单列，主表保留默认配置的结果。
