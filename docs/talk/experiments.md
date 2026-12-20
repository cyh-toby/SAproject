# 实验结果与可支持的结论

**共享版在 146 个公开入口上多解决了 15 项，代价是要联合求解更多共享读写和调度约束。** 在 40 个有限并发程序上，扩大普通循环预算后，两版都与 JPF 一致。端到端耗时通常是 JPF 更短。下面按实验问题拆开给出证据。

![公开入口覆盖情况与 JPF 对照](figures/coverage.svg)

## 1　公开程序能分析多少

使用 [1929f9d](https://github.com/cyh-toby/SAproject/tree/1929f9d9f03be2d87255d98ac0d2de71342f7130) 的端到端实测。本轮没有改变求解器、分析语义或运行时入口。每项运行 30 秒上限，普通循环总预算 12，调用深度按程序取 4、8 或 10，最多 16 个线程，线程创建深度 3。默认展开界限的复查另列。见[逐项数据](../../benchmarks/results/cli-1929f9d/cases.csv)和[方法与源码版本](../../benchmarks/results/cli-1929f9d/README.md)。

| 公开来源 | 原始 main | 轻量版明确 | 共享版明确 | 共享版等待环 | 全局阻塞 | 界内未发现 | 未知 |
|---|---:|---:|---:|---:|---:|---:|---:|
| Java-Deadlocks | 54 | 35 | 36 | 26 | 1 | 9 | 18 |
| CalFuzzer tests | 54 | 38 | 44 | 9 | 0 | 35 | 10 |
| CalFuzzer src | 15 | 3 | 8 | 0 | 3 | 5 | 7 |
| UCLA Baseline | 13 | 8 | 10 | 3 | 1 | 6 | 3 |
| JPF examples | 10 | 3 | 4 | 1 | 1 | 2 | 6 |
| **合计** | **146** | **87** | **102** | **39** | **6** | **57** | **44** |

明确结论包括通过事件重放的阳性和支持范围内的界内阴性。轻量版为 39 环、48 项界内未发现、59 项未知。上述 87 项在共享版中保持一致。共享版把 6 项未知判为全局阻塞，把另 9 项判为界内未发现。明确结论占比从 59.6% 升至 69.9%，提高约 10.3 个百分点。

**覆盖率与准确率要分开报告。** 分母是可编译并纳入清单的主入口，含同一项目的变体，亦有假设之外的程序。143 个入口按零参数分析，其余 3 个带参数入口两版均未决。因此符号输入反推的证据主要来自第 5 节的定向测试。等待通知专项的 5 个样例仅按 SC 压力测试解释，详见[逐例分类](../../benchmarks/wait/EXTERNAL.md)。

## 2　在相同程序上与已有方法比较

预先选取的 **40 个有限并发入口** 是 146 个入口的子集，包含 Java-Deadlocks 26 项、CalFuzzer 11 项和 UCLA 3 项。JPF 默认搜索对 34 项报告死锁，对其余 6 项完成无约束截断的正常搜索。按入口是否存在死锁比较。

| 工具与配置 | 34 个阳性中检出 | 6 个阴性中未报 | 相对 JPF 不同 | 未知 |
|---|---:|---:|---:|---:|
| 两版各自使用默认循环预算 4 | 33 | 6 | 1 | 0 |
| 轻量版，预算 12 | 34 | 6 | 0 | 0 |
| 共享版，预算 12 | 34 | 6 | 0 | 0 |
| iGoodlock 的首轨迹候选 | 31 | 5 | 4 | 0 |

**界限为何重要。** [TestDeadlock6](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/test/benchmarks/testcases/TestDeadlock6.java#L97-L121) 在启动任何工作线程前先循环 2 次、再循环 5 次初始化锁数组。默认预算只能走到初始化中间。因此两版在默认界限下与 JPF 一致 39/40。额外将共享版预算从 6 调到 7，即可找到四线程环。40/40 只适用于扩大界限的测试。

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
| 轻量版 | 38 | 28 | 14 | 62 / 62 |
| 共享版 | 42 | 34 | 4 | 72 / 72 |

- **仅两版给出结论的 4 项**为 Philosophers3、SimpleWhile、PhilosophersStandalone 和 PhilosophersDynamic。分别重放出 3、12、10、10 个线程的环。JPF 默认搜索 3 次内存不足、1 次超时。以前针对环形结构定制搜索次序后，JPF 也能复现全部 4 个环。这个观察依赖搜索策略和资源预算。换回默认展开界限后，两版仅在第一项看到环。
- **仅 JPF 给出结论的 4 项**是两个 UCLA 反射入口、一个枚举初始化入口及 CalFuzzer Philo。共享版前三项缺少语义，Philo 在扩大界限后超时。JPF 对这 4 项均未报死锁。
- **等待通知子组**有 8 个入口。轻量版全部未知。共享版与 JPF 一致 7 项，剩下 Philo 未决。4 个新增阳性为 ThreadCrazyness、Infinite、NestedMonitor、BoundedBuffer。默认展开界限未发现 BoundedBuffer 的阻塞，不能只展示扩大界限下的数字。

## 4　相同机器上谁更快

Windows x64、Temurin 17.0.20.1+1，每 JVM 512 MiB 堆、C1 编译，`ActiveProcessorCount=2`。对核心 40 项及额外 8 个等待通知入口做独立串行复测，在各用例间轮换三种工具的次序。包含 JVM 启动、前端、求解、重放与退出。分析器用父进程监督工作 JVM。该轮只有一次测量，适合讲量级。[原始 144 条计时](../../benchmarks/results/cli-1929f9d/paired.tsv) · [分组统计](../../benchmarks/results/cli-1929f9d/timing.csv)

| 核心组耗时 | JPF 默认搜索 | 轻量版 | 共享版 |
|---|---:|---:|---:|
| 单例中位数 | 0.87 s | 1.39 s | 1.38 s |
| 40 项总计 | 48.81 s | 63.65 s | 61.83 s |
| TestDeadlock2 | 5.98 s | 1.68 s | 1.28 s |
| TestDeadlock2a | 7.28 s | 1.34 s | 1.34 s |

JPF 在 37/40 项上分别快于两版。两个有共同保护锁的阴性程序中，JPF 探索了 17,974 和 23,696 个新状态。共享版通过互斥和时序约束排除了不可行调度，单轮耗时分别约为 JPF 的 1/4.7 和 1/5.4。不能据此声称普遍加速，也不宜用约 0.01 秒的中位数差给两版排名。

## 5　怎样验证工具本身

本轮增加 **17 个原生 Java 程序、337 次分析查询**。期望来自手工推导或独立穷举。任一状态不符、输入不满足约束、等待边错误或预期可判定时出现未知，均会使测试失败。

| 新测试 | 版本 | 查询 | 等待环 | 全局阻塞 | 界内未见 |
|---|---|---:|---:|---:|---:|
| [8 个双参数成对用例](../../benchmarks/paired/README.md) | 两版各 66 次 | 132 | 32 | 0 | 100 |
| [8 个通知与共享状态用例](../../benchmarks/protocols/README.md) | 共享版 | 24 | 4 | 12 | 8 |
| [1 个版本化路由程序](../../benchmarks/routing/README.md) | 共享版 | 181 | 55 | 0 | 126 |
| **全部通过** | | **337** | **91** | **12** | **234** |

双参数测试覆盖完全符号、部分固定和具体输入。路由程序的 120 个有效输入全部穷举，24 个可以成环。另有 61 次保留至少一个符号参数，按完整解集投影验证。入口参数相符之外，还需验证 SMT 给出的临界区顺序确实能产生对应读值。

**独立 JPF 检查保留了一处分歧。** 自建测试中新增 188 次比较，187 次一致。复跑原来的 130 次，合计 318 次比较、292 个不同的程序和输入组合，317 次二元判定一致。[TwinWake(13)](../../benchmarks/protocols/TwinWake.java) 有两名等待者和连续两次通知。固定版 JPF 的[监听记录](../../benchmarks/jpf/notify-audit.txt)显示两次通知后等待集均未缩小。[Java 规范](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.2)和实际 JVM 的 500 轮观测都支持共享版的判定。输入 12 时两边均判阻塞，等待人数仍有差别。详见[独立复核过程](../../benchmarks/jpf/README.md)。此处不推断其他 JPF 版本也有相同问题。

**回归统计不能相加。** Gradle 的 `:analyzer:test` 运行 611 项 JUnit 测试，零失败、零跳过。其中包括新增的 162 项测试方法调用，内部共做 337 次分析。原生基准任务另核对 5,558 条查询，均符合预期。数目来自两版各 2,473 条原生 Java 回归、516 条共享标量查询和 96 条数组查询。JUnit、批量查询与 JPF 使用了部分相同的程序，不能把它们的数字相加后称为独立程序数。

## 复现

从仓库根目录执行。仅有仓库文件时，第一条命令就能核对公开表、计时和八组 JPF 对照记录。

```powershell
python -B docs/talk/check_results.py
.\gradlew.bat :analyzer:build :analyzer:benchmark :analyzer:sharedRegression :analyzer:sharedBenchmark
python -B docs/talk/check_results.py --build
```

按 [JPF 复测说明](../../benchmarks/jpf/README.md)跑完八组后，可用 `python -B docs/talk/check_results.py --build --jpf` 与已保存的表格逐行核对。协议组的严格差分命令仍会公开报告不一致，复核脚本只检查存档能否重现。
