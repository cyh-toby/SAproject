# 实验结果与可支持的结论

**共享版在 146 个公开入口上多解决了 15 项，代价是要联合求解更多共享读写和调度约束。** 在 40 个有限并发程序上，两版按照当前默认界限均与 JPF 一致。端到端耗时通常是 JPF 更短。下面按实验问题拆开给出证据。

![公开入口覆盖情况与 JPF 对照](figures/coverage.svg)

## 1　公开程序能分析多少

上图和下表使用[本轮默认配置的逐项结果](../../benchmarks/results/context-paths/cases.tsv)。两版分别重跑 146 个入口，使用[相同的上游版本和入口参数个数](../../benchmarks/results/cli-1929f9d/cases.csv)。命令行未指定展开界限和时限，默认普通循环总预算 7、调用深度 4、线程创建深度 3、最多 16 个线程、每项 30 秒。与 JPF 和 iGoodlock 的比较复用[已归档的对照结果](../../benchmarks/results/cli-1929f9d/README.md)。

| 公开来源 | 原始 main | 轻量版明确 | 共享版明确 | 共享版等待环 | 全局阻塞 | 界内未发现 | 未知 |
|---|---:|---:|---:|---:|---:|---:|---:|
| Java-Deadlocks | 54 | 35 | 36 | 23 | 1 | 12 | 18 |
| CalFuzzer tests | 54 | 38 | 44 | 9 | 0 | 35 | 10 |
| CalFuzzer src | 15 | 3 | 8 | 0 | 3 | 5 | 7 |
| UCLA Baseline | 13 | 8 | 10 | 3 | 1 | 6 | 3 |
| JPF examples | 10 | 3 | 4 | 0 | 1 | 3 | 6 |
| **合计** | **146** | **87** | **102** | **35** | **6** | **61** | **44** |

明确结论包括通过事件重放的阳性和支持范围内的界内阴性。轻量版为 35 环、52 项界内未发现、59 项未知。上述 87 项在共享版中保持一致。共享版把 6 项未知判为全局阻塞，把另 9 项判为界内未发现。明确结论占比从 59.6% 升至 69.9%，提高约 10.3 个百分点。

**改变界限后哪些结果会变？** 本轮还[重跑了扩大界限的配置](../../benchmarks/results/context-expanded.tsv)，使用循环预算 12、调用深度 4 至 10。与当前默认配置相比，两版各多找到 4 个环，其他 142 项判定相同。此前在这 4 项上[分别调整循环预算和调用深度](../../benchmarks/results/default-7-checks.tsv)，两版的结果相同。

| 程序 | 默认配置下的限制 | 只调整一项即可重放 | 等待环 |
|---|---|---|---:|
| SimpleWhile | 循环预算 | `--max-iterations 12` | 12 线程 |
| DiningPhil | 循环预算 | `--max-iterations 12` | 6 线程 |
| PhilosophersStandalone、PhilosophersDynamic | 递归调用深度 | `--max-call-depth 10`，循环预算仍为 7 | 各 10 线程 |

后两项只将循环预算调到 12 时仍未发现环。表中给出已验证可行的配置，未对每项搜索最小值。

**覆盖率与准确率要分开报告。** 分母是可编译并纳入清单的主入口，含同一项目的变体，亦有假设之外的程序。143 个入口按零参数分析，其余 3 个带参数入口两版均未决。因此符号输入反推的证据主要来自第 5 节的定向测试。等待通知专项的 5 个样例仅按 SC 压力测试解释，详见[逐例分类](../../benchmarks/wait/EXTERNAL.md)。

## 2　在相同程序上与已有方法比较

预先选取的 **40 个有限并发入口** 是 146 个入口的子集，包含 Java-Deadlocks 26 项、CalFuzzer 11 项和 UCLA 3 项。JPF 默认搜索对 34 项报告死锁，对其余 6 项完成无约束截断的正常搜索。按入口是否存在死锁比较。

| 工具与配置 | 34 个阳性中检出 | 6 个阴性中未报 | 相对 JPF 不同 | 未知 |
|---|---:|---:|---:|---:|
| 两版各自使用旧默认预算 4 | 33 | 6 | 1 | 0 |
| 两版各自使用当前默认预算 7 | 34 | 6 | 0 | 0 |
| 轻量版，预算 12 | 34 | 6 | 0 | 0 |
| 共享版，预算 12 | 34 | 6 | 0 | 0 |
| iGoodlock 的首轨迹候选 | 31 | 5 | 4 | 0 |

**界限为何重要。** [TestDeadlock6](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/test/benchmarks/testcases/TestDeadlock6.java#L97-L121) 在启动任何工作线程前先循环 2 次、再循环 5 次初始化锁数组。两版在预算 6 下均未走完初始化，预算 7 即可找到并重放四线程环。项目据此把默认值从 4 调到 7，这组 40 项参与了参数选择。

**为什么有 4 个候选分歧。** 复用 [CalFuzzer 的 iGoodlock 引擎](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/javato/activetesting/igoodlock/GoodlockDS.java)和重入过滤器，由本项目的 JPF 监听器提供首条轨迹。该适配仅采集监视器操作。其余 31 个纯监视器阳性都得到候选。此处没有运行 [DeadlockFuzzer 论文](https://people.eecs.berkeley.edu/~ksen/papers/deadlock.pdf)的主动调度确认阶段，不能将下面结果写成完整工具的误报率或漏报率。

| 用例 | 观察到的差别 |
|---|---|
| ArrayOfThreadsAndJoins、LockJoin、JoinSelf | 依赖环中有 `join` 边，首条监视器轨迹没有产生候选。两版均给出可重放的环 |
| MayNotHappenInParallel | 锁序相反，但第一名工作线程已被 `join`，第二名才启动。iGoodlock 产生候选，两版都排除了这个环 |

## 3　扩大到 80 个 JPF 对照入口

这 80 项包含上面的 40 项。使用 [JPF 6964d9b](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5) 默认深度优先搜索、同一份字节码和同一组零参数输入。JPF 判断全局无法推进，分析器还可以报告环外线程能够运行的局部等待环。只在二元对照时合并 `DEADLOCK` 和 `GLOBAL_BLOCKED`。

| 方法 | 阳性 | 阴性 | 未决 | 与 JPF 均有结论的项目中一致 |
|---|---:|---:|---:|---:|
| JPF 默认搜索 | 38 | 38 | 4 | 参照 |
| 轻量版，当前默认 | 35 | 31 | 14 | 62 / 62 |
| 共享版，当前默认 | 39 | 37 | 4 | 72 / 72 |
| 轻量版，预算 12 | 38 | 28 | 14 | 62 / 62 |
| 共享版，预算 12 | 42 | 34 | 4 | 72 / 72 |

- **JPF 默认搜索未决的 4 项**为 Philosophers3、SimpleWhile、PhilosophersStandalone 和 PhilosophersDynamic。扩大界限后两版分别重放出 3、12、10、10 个线程的环。JPF 默认搜索 3 次内存不足、1 次超时。以前针对环形结构定制搜索次序后，JPF 也能复现全部 4 个环。这个观察依赖搜索策略和资源预算。换回默认展开界限后，两版仅在第一项看到环。
- **仅 JPF 给出结论的 4 项**是两个 UCLA 反射入口、一个枚举初始化入口及 CalFuzzer Philo。共享版前三项缺少语义，Philo 在批量复测中超时。JPF 对这 4 项均未报死锁。
- **等待通知子组**有 8 个入口。轻量版全部未知。共享版与 JPF 一致 7 项，剩下 Philo 未决。4 个新增阳性为 ThreadCrazyness、Infinite、NestedMonitor、BoundedBuffer。旧默认预算 4 未发现 BoundedBuffer 的阻塞，当前默认预算 7 已能重放该阻塞。Philo 在旧预算下界内未发现，在当前默认预算的批量测试中达到 30 秒时限。本轮串行复测用时 18.724 秒，内部分析 17.444 秒，界内未发现。主表保留批量运行的未知结果。

## 4　相同机器上谁更快

### 当前默认配置的两版对照

对 40 个核心入口和 8 个等待通知入口做[独立进程串行复测](../../benchmarks/results/context-paths/paired.tsv)。每个入口每版一次，轮换先后顺序。端到端计时包含 JVM 启动、前端加载和退出，内部分析计时从前端载入后开始，含展开、SMT 和见证重放。[分组统计](../../benchmarks/results/context-paths/timing.tsv)

| 核心组 | 轻量版 | 共享版 |
|---|---:|---:|
| 单项端到端中位数 | 1.353 s | 1.354 s |
| 端到端总计 | 57.36 s | 54.86 s |
| 内部分析中位数 | 194.15 ms | 200.45 ms |
| 内部分析总计 | 8.019 s | 8.157 s |

轻量版在 29 个入口的内部分析用时更短，端到端用时更短的有 16 个。两版的端到端中位数接近，一轮测量不足以给出普遍的快慢排序。等待组中轻量版全部未知，串行复测的共享版得到 4 项全局阻塞和 4 项界内未发现，故不将该组用时纳入同等覆盖下的速度比较。

### 历史三工具计时

下表沿用预算 12 的历史串行测量。Windows x64、Temurin 17.0.20.1+1，每 JVM 512 MiB 堆、C1 编译，`ActiveProcessorCount=2`。对核心 40 项及额外 8 个等待通知入口做独立串行复测，在各用例间轮换三种工具的次序。包含 JVM 启动、前端、求解、重放与退出。分析器用父进程监督工作 JVM。该轮只有一次测量，适合讲量级。[原始 144 条计时](../../benchmarks/results/cli-1929f9d/paired.tsv) · [分组统计](../../benchmarks/results/cli-1929f9d/timing.csv)

| 核心组耗时 | JPF 默认搜索 | 轻量版 | 共享版 |
|---|---:|---:|---:|
| 单例中位数 | 0.87 s | 1.39 s | 1.38 s |
| 40 项总计 | 48.81 s | 63.65 s | 61.83 s |
| TestDeadlock2 | 5.98 s | 1.68 s | 1.28 s |
| TestDeadlock2a | 7.28 s | 1.34 s | 1.34 s |

JPF 在 37/40 项上分别快于两版。两个有共同保护锁的阴性程序中，JPF 探索了 17,974 和 23,696 个新状态。共享版通过互斥和时序约束排除了不可行调度，单轮耗时分别约为 JPF 的 1/4.7 和 1/5.4。不能据此声称普遍加速，也不宜用约 0.01 秒的中位数差给两版排名。

### 轻量版合并路径的效果

[专项对照](../../benchmarks/paths/README.md)以已有局部路径缓存的 101d6d8 为基线。新增的 [ContextGrid](../../benchmarks/paths/ContextGrid.java) 包含新分配、实例字段写入和可选的嵌套启动，两个父线程各有 36 条路径，共 1,296 种组合。旧版三次均在 30 秒超时，新版每次用 **38 个种子**完成，界内未发现死锁。内部分析中位数 315.9 ms，端到端中位数 **1.403 s**。所有子线程遵循同一锁序，手工可判无环。

[同轮计时](../../benchmarks/paths/context-timings.tsv)也覆盖原有独立路径组。16 × 16 的端到端中位数从 1.352 秒变为 1.321 秒，100 × 100 从 1.790 秒变为 1.706 秒。这两组在上版已能合并，变化较小。

本轮默认界限下，两版的判定和环长与[上一次默认配置](../../benchmarks/results/default-7.tsv)逐项一致。143 个入口的参数个数固定为零，公开组主要用于检查兼容性。

## 5　怎样验证工具本身

### 本轮新增的线程路径检查

[ContextPathTest](../../analyzer/src/test/java/deadlock/ContextPathTest.java) 包含 12 个原生 Java 入口，每个入口检查 7 组符号、部分固定或完整输入，覆盖重排创建、嵌套启动、循环分配、类对象、字符串、显式锁与监视器、数组别名和跨线程写入。使用手工标签、关闭缓存的联合枚举和具体事件重放交叉验证。

| 检查对象 | 查询 | 等待环 | 界内未发现 | 预期未知 |
|---|---:|---:|---:|---:|
| 轻量版 | 84 | 28 | 48 | 8 |
| 关闭路径合并的轻量版 | 84 | 28 | 48 | 8 |
| 共享版 | 84 | 32 | 52 | 0 |
| 轻量版的额外数组下标与压力用例 | 2 | 0 | 2 | 0 |

254 次查询均符合预期。轻量版的 8 次未知来自另一个线程能改变决策读值的场景。其中 4 次共享版给出可重放的环，另外 4 次排除了界内死锁。[LocalPathTest](../../analyzer/src/test/java/deadlock/LocalPathTest.java) 另检查两个单独安全的种子合并后能否发现新的干扰和死锁，以及组合超出线程上限时是否保留未知。

### 输入、共享堆与通知协议

本次先核对下列 **17 个原生 Java 程序、337 次分析查询**。期望来自手工推导或独立穷举。任一状态不符、输入不满足约束、等待边错误或预期可判定时出现未知，均会使测试失败。

| 新测试 | 版本 | 查询 | 等待环 | 全局阻塞 | 界内未见 |
|---|---|---:|---:|---:|---:|
| [8 个双参数成对用例](../../benchmarks/paired/README.md) | 两版各 66 次 | 132 | 32 | 0 | 100 |
| [8 个通知与共享状态用例](../../benchmarks/protocols/README.md) | 共享版 | 24 | 4 | 12 | 8 |
| [1 个版本化路由程序](../../benchmarks/routing/README.md) | 共享版 | 181 | 55 | 0 | 126 |
| **全部通过** | | **337** | **91** | **12** | **234** |

双参数测试覆盖完全符号、部分固定和具体输入。路由程序的 120 个有效输入全部穷举，24 个可以成环。另有 61 次保留至少一个符号参数，按完整解集投影验证。入口参数相符之外，还需验证 SMT 给出的临界区顺序确实能产生对应读值。

**独立 JPF 检查保留了一处分歧。** 本轮重新编译并运行[八组对照](../../benchmarks/results/context-jpf.tsv)。共 318 次比较、292 个不同的程序和输入组合，分析器全部符合手工或穷举预期，317 次与 JPF 的二元判定一致。JPF 的逐例状态数和判定均与存档相同。[TwinWake(13)](../../benchmarks/protocols/TwinWake.java) 有两名等待者和连续两次通知。固定版 JPF 的[监听记录](../../benchmarks/jpf/notify-audit.txt)显示两次通知后等待集均未缩小。[Java 规范](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.2)和实际 JVM 的 500 轮观测都支持共享版的判定。输入 12 时两边均判阻塞，等待人数仍有差别。详见[独立复核过程](../../benchmarks/jpf/README.md)。此处不推断其他 JPF 版本也有相同问题。

### 回归与兼容性

| 范围 | 本轮结果 |
|---|---|
| [原生 Java 回归](../../benchmarks/README.md) | 两版各 2,473 次，均为 639 环、1,834 次界内未见 |
| [共享标量与数组](../../benchmarks/shared/README.md) | 516 次标量查询检出 276 环，96 次数组查询检出 50 环，判定和见证均符合预期 |
| [循环边界](../../benchmarks/results/java-loops.tsv) | 两种输入各 29,680 条轨迹。纯字节码有 3,840 条未知，源码标记全部一致。预算 7 下各求解 3,710 次，分别有 480、0 次未知 |
| [定向源码](../../benchmarks/JAVA.md) | 两版各 15 项，11 环、4 项界内无环，使用循环预算 12 |
| [JaConTeBe 原始驱动](../../benchmarks/jacontebe/upstream.tsv) | 两版各 15 个入口均未知，另 1 项只有实例测试。提取的锁协议已另计入原生回归 |
| [保留的 Sync 调度模型](../../benchmarks/LEGACY.md) | 58 次具名、1,314 次生成及 74 次额外固定输入查询均通过。与原生 Java 结果分开统计 |

**回归统计不能相加。** Gradle 的 `:analyzer:test` 运行 645 项 JUnit 测试，零失败、零跳过。其中 14 项上下文测试完成 254 次查询，另有 162 项测试完成 337 次分析。原生基准任务另核对 5,558 条查询，均符合预期。数目来自两版各 2,473 条原生 Java 回归、516 条共享标量查询和 96 条数组查询。JUnit、批量查询与 JPF 使用了部分相同的程序，不能把它们的数字相加后称为独立程序数。

## 复现

从仓库根目录执行。仅有仓库文件时，第一条命令就能核对公开表、计时和八组 JPF 对照记录。

```powershell
python -B docs/talk/check_results.py
.\gradlew.bat :analyzer:build :analyzer:benchmark :analyzer:sharedRegression :analyzer:sharedBenchmark :analyzer:legacyBenchmark
.\gradlew.bat :analyzer:loopBenchmark
.\gradlew.bat :analyzer:loopBenchmark -PmarkLoops=true
python -B benchmarks/summarize.py --loops raw marked
python -B benchmarks/summarize_shared.py
python -B docs/talk/check_results.py --build
```

公开程序复测使用[固定的字节码和 JVM 参数](../../benchmarks/results/context-paths/README.md)，用 `id` 关联原表的 `entry`、`argc` 和源码路径。每个入口独立启动进程，覆盖测量最多并发 2 项。用 `:analyzer:fatJar` 打包后运行下列命令，轻量版去掉末尾的 `--shared`。本次 JAR 的 SHA-256 为 `3bb0606a5b2ac3824d51d18a40454b20cbb477a604feb119deec1c081b367ba3`。

```text
java -Xmx512m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -Duser.language=en -Dfile.encoding=UTF-8 -Djava.library.path=analyzer/build/smt-native -jar analyzer/build/tai-e-deadlock.jar analyze <字节码目录> <entry> --arg-count <argc> --shared
```

扩大界限的[300 条记录](../../benchmarks/results/context-expanded.tsv)使用同一批编译目录，在进程内调用 `TaiEFrontend.load` / `loadShared` 和 `Analyzer.analyze` / `analyzeShared`。保留原表的参数个数和调用深度，普通循环总预算 12，求解与重放共用 30 秒。除 146 个主入口外另测 ThreadCrazyness 的 `m2`、`m3`、`m3_1`、`m4`，4 个附加方法均与原判定一致。该组只比较结论。自建程序的 JPF 复核重新执行 JPF，分析器按组复用工作 JVM，未用于计时。

默认结果表中的 `ring` 和 `blocked` 分别记录环长和全局阻塞时的存活线程数。`timeout` 标出超时的版本。界限复查表的 `analysis_ms` 是报告中的内部分析时长，未用于第 4 节的端到端速度比较。

按 [JPF 复测说明](../../benchmarks/jpf/README.md)跑完八组后，可用 `python -B docs/talk/check_results.py --build --jpf` 与已保存的表格逐行核对。协议组的严格差分命令仍会公开报告不一致，复核脚本只检查存档能否重现。
