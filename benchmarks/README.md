# 原生 Java 死锁基准

[统一实验](results/public/README.md)对本工具、JPF 和 iGoodlock 使用相同的 146 个公开入口和 292 组自建固定输入。[正确性专项](../docs/talk/experiments.md)包括[双参数整数与成对反例](paired/README.md)、[等待通知协议](protocols/README.md)与[按版本选择对象的共享读写](routing/README.md)。这三组合计 17 个普通 Java 程序、271 次分析，另附 JPF 差异复核记录。

[等待与通知专项](wait/README.md)检查 16 个原生 Java 程序，包括通知丢失、单播选错等待者、广播、醒后复查、重入和重新取锁成环。另有 [JPF 对照](jpf/wait.tsv)与[外部程序实测](wait/EXTERNAL.md)。

[共享堆专项](heap/README.md)覆盖 16 个标准 Java 入口，检查实例字段、非静态数组、引用替换和动态分派。[全局共享变量专项](shared/README.md)包括手写正反例、标量读写的调度穷举、全局数组下标与别名的 JVM 对照，以及对读值来源的逐步重放。

日常基准直接编译普通 JDK 17 程序，使用 `Thread`、`synchronized`、`ReentrantLock` 和 `join`。入口可以是标准 `main(String[] args)`，也可以是课程式标量入口 `main(int x, int y)`。分析器求出一组输入和一段能形成循环等待的调度，然后用具体输入重放读写和同步事件。

## 先看一个递归例子

[RecursiveOrder.java](contexts/RecursiveOrder.java) 只有一行 `synchronized`。两个线程都调用 `enter(first, second)`，在持有第一把锁时递归调用 `enter(second, null)`。若 `reverse == 1`，两个线程分别按 A、B 和 B、A 的顺序加锁。

```powershell
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/contexts/RecursiveOrder.java
& $cli analyze benchmarks/contexts/RecursiveOrder.java --input 0=0
& $cli analyze benchmarks/contexts/RecursiveMonitor.java --input 0=0
& $cli analyze benchmarks/contexts/RecursiveMonitor.java --input 0=17
```

第一次求得 `reverse=1`。在本次编译下，外层的调用点序列为 `[2]`，递归后为 `[2, 2]`。T1 持有对象 2 并等待对象 3，T2 持有对象 3 并等待对象 2。固定 `reverse=0` 后，两线程顺序相同，界内无环。调用点编号可能随编译器版本改变。

[RecursiveMonitor](contexts/RecursiveMonitor.java) 和 [RecursiveLock](contexts/RecursiveLock.java) 让同一线程连续三次获得**同一个对象**的锁。不同调用帧共享该线程的持锁计数。内层返回两次后，外层仍持锁。模式 0 仅执行重入，模式 1 在外层解锁后等待子线程，两者都无环。模式 17 在外层持锁时等待需要这把锁的子线程，形成两线程环。

[RepeatedSite](contexts/RepeatedSite.java) 从两个调用点启动两个线程，每个线程既传递共享对象，也在循环中从同一分配语句创建新对象。[上下文测试](../analyzer/src/test/java/deadlock/bench/JavaContextTest.java) 校验线程编号、调用点序列、循环次数、事件编号、对象身份和每条等待边。

## 如何复测

在仓库根目录执行以下命令。第一次构建需要 Gradle 依赖，常规基准无需下载其他程序的源码。

```powershell
.\gradlew.bat check
.\gradlew.bat :analyzer:benchmark
python -B benchmarks/summarize.py
```

- `check` 包含手写用例、上下文与循环预算测试，以及一个缩小的生成集。
- `benchmark` 运行完整矩阵。可用 `-PbenchExtra=256 -PbenchSeed=12345` 改变随机后缀，汇总时传入相应的 `--extra 256`。
- [测试驱动](../analyzer/src/test/java/deadlock/bench/JavaBenchmarkTest.java) 逐项检查 Java 前端、判定、参数和环。若出现不一致或未知，任务失败。原始表在 `analyzer/build/benchmarks/java/{java,jacontebe,generated}.tsv`，其中 `entry` 表示不预先固定参数。每个生成类都可以从同目录的 `sources/` 单独取出分析。
- [汇总脚本](summarize.py) 校验标签、测试项数量、输入分区和见证，输出到 `analyzer/build/benchmarks/java-summary/`。

## 调度与输入结果

2026-12-21 在 Windows、JDK 17、课程版 Tai-e 和 Z3 上复测。调用深度 4、所有线程合计循环入体 7 次、线程深度 3、线程总数上限 16，调度查询每次限时 10 秒。下表按入口查询和额外固定输入查询分别统计。

| 来源 | 入口数 | 入口有环 | 入口无环 | 定值有环 | 定值无环 |
|---|---:|---:|---:|---:|---:|
| [手写正反例](java/README.md) | 28 | 14 | 14 | 9 | 36 |
| [JaConTeBe 锁协议提取及对照](jacontebe/README.md) | 8 | 4 | 4 | 4 | 12 |
| 生成的 Java 程序 | 1,582 | 531 | 1,051 | 77 | 717 |
| 合计 | 1,618 | 549 | 1,069 | 90 | 765 |

[分组结果](results/java-schedules.tsv)共 **2,473 次查询**，其中 639 次得到可重放的等待环，1,834 次界内无环，0 次未知，0 次与预期不符。输入分区会重复使用同一程序，多个程序也会共享锁序。该一致率仅描述这批有标签的查询。额外的 8 项上下文测试和 [21 项全局循环预算测试](../analyzer/src/test/java/deadlock/bench/JavaBudgetTest.java) 单列，未加入上表。

### 生成方法与独立判定

[生成器](../analyzer/src/test/java/deadlock/bench/JavaScenario.java) 包括以下几类输入。

- [52 个具名协议](catalog.tsv)各自生成一份固定锁关系的 Java 源码。协议来源包括 Java-Deadlocks、JPF、jcstress、CERT 和本项目对照。具体提取依据见[历史来源说明](LEGACY.md#筛选和改写依据)。
- [1,186 个系统枚举与 128 个随机程序](../analyzer/src/test/java/deadlock/bench/ScheduleCorpus.java) 覆盖锁序、嵌套创建、等待时机、句柄传递、重入、环外线程和非栈式解锁。随机种子为 `0x5a17`。其中 37 个入口让多个线程共享 `x - y <= 0`，每个入口另做两次定值检查。
- 216 个双参数程序分别组合锁序或持锁等待场景与三类条件。前两类使用 `x+y==42` 分别配合 `x==73` 或互斥的 `x+y!=42`。第三类同时检查异或条件和整数溢出。每个入口对所有可行的布尔分区各选一组定值，共 720 次复查。

能词法配对的临界区可使用监视器。交叉释放或退出时仍持有的锁使用显式锁。每条局部轨迹先按线程和资源统计重入深度，仅保留最外层获得与最后一次释放。[独立穷举器](../analyzer/src/test/java/deadlock/bench/ScheduleOracle.java) 从初始状态按广度优先搜索所有可行的下一步，在每个前缀查找等待环。有环时找到一例即可结束，无环时搜尽状态。所有生成程序各输入分区累计访问 325,047 个状态。对有环输入还逐步验证求解器给出的调度和环。线程退出后遗留的显式锁可能造成永久等待，只有等待关系成环时才计作死锁。

### 独立工具和上游程序

- [固定输入对照](jpf/README.md)覆盖 7 组自建基准。其中手写 Java 组有 55 个程序与输入组合，14 组有环、41 组无环，全部与 JPF 及预期一致。
- [未经修改的 15 个 Java 入口](JAVA.md)单独使用循环预算 12，11 个有环、4 个界内无环。
- [JaConTeBe 的 16 个原版资源死锁驱动](jacontebe/upstream.tsv)中，15 个静态入口均返回 `UNKNOWN`，另 1 个只有 JUnit 实例测试。原版驱动仍受库调用、类初始化和入口约定限制。表中的 8 个提取程序只保留相关锁协议。

## 线程路径组合

[专项测试与计时](paths/README.md)检查可选启动、创建顺序、嵌套线程、对象身份、带条件的共享读写以及跨线程的路径组合。两类压力用例分别覆盖 10,000 种独立路径组合和 1,296 种含分配、堆写入及嵌套启动的组合。另见[默认配置与扩大界限的对比](../docs/talk/experiments.md)。

## 循环边界实验

[循环驱动](loops/JavaLoopBenchmark.java)将 371 个模板分别代入 10 个整数、0 至 7 共 8 档预算。被测源码用真实的监视器和 `Thread.currentThread().join()` 检查能否到达自等待。另编译一份仅用于参考的程序，在 JVM 中记录入体、加锁、释放和到达等待点的顺序，不执行会挂起的自等待。只比较入体和同步事件，单独的调度实验负责验证交错。

```powershell
.\gradlew.bat :analyzer:loopBenchmark
.\gradlew.bat :analyzer:loopBenchmark -PmarkLoops=true
python -B benchmarks/summarize.py --loops raw marked
```

[实测结果](results/java-loops.tsv)中，两种模式都在全部 29,680 个点比较固定输入和符号路径的事件轨迹，默认仅在预算 7 的 3,710 个点调用 SMT。

| 方式 | 轨迹完全一致 | 轨迹未知 | SMT 有环 | SMT 无环 | SMT 未知 |
|---|---:|---:|---:|---:|---:|
| 纯字节码 | 25,840 | 3,840 | 2,996 | 234 | 480 |
| 源码循环标记 | 29,680 | 0 | 3,450 | 260 | 0 |

某些短路和嵌套循环会产生相同字节码。可选的 [MarkLoops](loops/MarkLoops.java) 在编译副本中标记入体位置，保留原始 Java 文件和同步操作。默认使用纯字节码。可选 `-PloopMode=none` 只比较轨迹，`-PloopMode=all` 对每个测试点求解。结果存放在 `analyzer/build/benchmarks/java-loops-<方式>-<模式>/`。

### 对每档预算都运行 SMT

[完整结果](results/java-loops-all.tsv)按预算 0 至 7 分组。每种编译方式各有 29,680 项，默认预算 7 的查询已包含在内。在给出明确结论的测试点上，判定与 JVM 参照全部一致。

| 编译方式 | SMT 有环 | SMT 无环 | SMT 未知 |
|---|---:|---:|---:|
| 纯字节码 | 17,825 | 8,015 | 3,840 |
| 标记循环入口 | 19,989 | 9,691 | 0 |

以下命令逐项比对 SMT、固定输入展开、符号展开和 JVM 参照。

```powershell
.\gradlew.bat :analyzer:loopBenchmark -PloopMode=all
.\gradlew.bat :analyzer:loopBenchmark -PloopMode=all -PmarkLoops=true
python -B benchmarks/summarize.py --loops raw marked --all-budgets
```

## 备份

早期不可重入的 `Sync` 基准和[历史数据](RESULTS.md)保留在 [legacyBenchmark 与 legacyLoopBenchmark](LEGACY.md) 中。两套基准使用不同的结果目录。
