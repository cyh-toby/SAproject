# 实验结果与答辩要点

**146 个公开 Java 主入口中，102 个得到明确结论，覆盖率 69.9%。** 其中 41 个给出了能重放的阻塞见证，61 个在指定界限内未发现死锁。另有 44 个返回 `UNKNOWN`。

![默认界限下的公开入口与 JPF 对照](figures/coverage.svg)

## 公开程序能处理多少？

[入口清单](../../benchmarks/results/public/inputs.tsv)按上游项目统计 `main`，每个入口计一次。默认调用深度为 4，所有线程合计最多进入普通循环体 7 次，线程创建深度为 3，最多 16 个线程。每次分析限时 30 秒。

| 来源 | 入口 | 等待环 | 全局阻塞 | 界内未发现 | 未知 |
|---|---:|---:|---:|---:|---:|
| Java-Deadlocks | 54 | 23 | 1 | 12 | 18 |
| CalFuzzer tests | 54 | 9 | 0 | 35 | 10 |
| CalFuzzer src | 15 | 0 | 3 | 5 | 7 |
| UCLA Baseline | 13 | 3 | 1 | 6 | 3 |
| JPF examples | 10 | 0 | 1 | 3 | 6 |
| **合计** | **146** | **35** | **6** | **61** | **44** |

按[默认结果表](../../benchmarks/results/public/cases.tsv)的 `reason` 分类，44 个未知项中有 15 项涉及库对象分配，14 项涉及库方法，7 项涉及线程启动或线程 API，7 项涉及浮点常量、类型转换或多维数组。`cal-src-Philo` 达到时限。

143 个入口按零参数分析，3 个带符号参数的入口都返回未知。检验输入反推能力主要用下文的定向测试。

## 和已有工具的判断一致吗？

[Java Pathfinder（JPF）存档](../../benchmarks/results/public/jpf.tsv)覆盖主表中的 80 个零参数入口。对照时把等待环和全局阻塞都算作阳性。JPF 报告系统无法继续推进。本工具还会报告部分线程之间的等待环。

| 默认配置下的对照 | 数量 | 结果 |
|---|---:|---|
| 双方均有结论 | 72 | 38 个阳性、34 个阴性，二元判断全部一致 |
| 仅本工具有结论 | 4 | Philosophers3 检出环，其余 3 项在默认界限内未发现环 |
| 仅 JPF 有结论 | 4 | 两个反射入口、一个枚举初始化入口和 Philo，JPF 均未报死锁 |

其中 **40 个核心并发程序** 的 JPF 判定为 34 个阳性和 6 个阴性。分析器在这 40 项上与 JPF 全部一致。这个子集参与过默认循环预算的选择。

[iGoodlock 的首条轨迹候选](../../benchmarks/results/public/igoodlock.tsv)在同一组 40 个程序上覆盖 31 个阳性，在 6 个阴性中对 1 个给出候选。这里用 JPF 提供第一条轨迹上的监视器事件，只比较候选生成阶段。4 处分歧体现了线程生命周期约束的作用。

- `ArrayOfThreadsAndJoins`、`LockJoin`、`JoinSelf` 的环依赖 `join` 边。分析器可以从报告中指出等待哪个线程退出。
- `MayNotHappenInParallel` 存在相反锁序。第一个线程已经退出，第二个线程才启动，两条锁序无法同时阻塞。

## 改变展开界限会怎样？

[扩大界限的实验](../../benchmarks/results/public/expanded.tsv)将普通循环总预算增至 12，按入口把调用深度设为 4、8 或 10。146 个主入口中，等待环由 35 个增至 39 个，界内未发现由 61 个降至 57 个。其他 142 项判定保持一致。另测 ThreadCrazyness 的 4 个附加方法，2 个全局阻塞，2 个界内未发现，均与 JPF 一致。

[单项复查](../../benchmarks/results/public/checks.tsv)说明哪一个界限影响了判定。

| 入口 | 可以重现的配置 | 等待环 |
|---|---|---:|
| SimpleWhile | `--max-iterations 12` | 12 线程 |
| DiningPhil | `--max-iterations 12` | 6 线程 |
| PhilosophersStandalone、PhilosophersDynamic | `--max-call-depth 10`，循环预算仍为 7 | 各 10 线程 |

**为什么默认循环预算定为 7？** 核心组的 TestDeadlock6 在启动工作线程前先后循环 2 次和 5 次初始化锁数组。预算为 6 时界内未发现死锁，增至 7 后能重放一个四线程环。

**时限也会影响统计。** Philo 在默认批次中超时，单项复查时用 28.548 秒得到界内未发现，串行计时中用 9.553 秒得到同一判定。公开主表保留第一次批量测量的结果。

## 时间花在哪里？

[串行计时](../../benchmarks/results/public/serial.tsv)单独启动进程，测量 40 个核心入口和 8 个等待通知入口。[时间汇总](../../benchmarks/results/public/timing.tsv)将进程耗时、报告中的分析时间和 SMT 时间分列。SMT 时间包含在分析时间中。端到端耗时还包括启动 JVM、载入类和构建 Tai-e 环境。

| 组别 | 与 JPF 一致 | 端到端中位数 | 内部分析中位数 | SMT 中位数 | 端到端总计 |
|---|---:|---:|---:|---:|---:|
| 核心并发 | 40 / 40 | 1,249.13 ms | 184.05 ms | 111.85 ms | 51.18 s |
| 等待通知 | 8 / 8 | 1,236.70 ms | 189.25 ms | 118.40 ms | 19.64 s |

核心并发组的 JPF 存档中位数为 872.2 ms，总计 48.81 秒。两次测量使用同一组入口，分属不同批次。

[路径压力测试](../../benchmarks/results/paths.tsv)让两个线程分别处理输入。`IndependentPaths` 中每个线程有 16 或 100 种选择。`ContextGrid` 中每个线程有 36 种选择，先读写私有对象字段，再按条件启动子线程。所有子线程都遵循相同锁序。每组运行三次，九次均在界内排除了等待环。

| 程序 | 路径组合 | 事件数 | 状态合并次数 | 内部分析中位数 | 端到端中位数 |
|---|---:|---:|---:|---:|---:|
| [IndependentPaths](../../benchmarks/paths/IndependentPaths.java) | 16 × 16 | 13 | 14 | 168.3 ms | 1,269.3 ms |
| IndependentPaths | 100 × 100 | 13 | 38 | 184.3 ms | 1,271.9 ms |
| [ContextGrid](../../benchmarks/paths/ContextGrid.java) | 36 × 36 | 19 | 20 | 183.6 ms | 1,304.2 ms |

在 IndependentPaths 中，两个线程的路径组合从 256 种增至 10,000 种，事件图仍只有 13 个事件。每个线程先将分支返回值合成条件表达式，再为后续同步操作添加守卫。

## 用已知答案检查正确性

[调度回归](../../benchmarks/results/java-schedules.tsv)包含手写程序、提取的 JaConTeBe 同步协议和生成程序。[读写回归](../../benchmarks/results/memory.tsv)用顺序一致性下的交错穷举检验共享字段和数组。每组同时检查判定和阳性见证。

| 基准 | 查询 | 等待环 | 界内未发现 | 符合预期 |
|---|---:|---:|---:|---:|
| Java 调度 | 2,473 | 639 | 1,834 | 2,473 |
| 共享字段 | 516 | 276 | 240 | 516 |
| 数组 | 96 | 50 | 46 | 96 |
| **合计** | **3,085** | **965** | **2,120** | **3,085** |

默认 JUnit 套件共 570 项，全部通过。其中三组定向测试对 17 个 Java 程序发起 271 次分析。

- [双参数与成对反例](../../benchmarks/paired/README.md)有 66 次查询。固定一个整数，检查求出的另一个整数。对触发输入修改一条等待边，检查原有的环是否消失。
- [多轮通知协议](../../benchmarks/protocols/README.md)有 24 次查询，包含 4 个等待环、12 次全局阻塞和 8 次界内未发现。
- [版本号与对象引用](../../benchmarks/routing/README.md)穷举 120 组有效输入，再保留部分符号参数做 61 次查询。每个见证都要符合一段允许该引用与版本号同时出现的执行。

[循环边界测试](../../benchmarks/results/java-loops.tsv)用 371 个模板、10 个输入、8 档预算核对 29,680 条轨迹。仅从字节码识别循环时，25,840 条与 JVM 轨迹相同，3,840 条因入体位置有歧义而返回未知。在编译副本中标记循环体入口后，全部 29,680 条吻合。[逐预算 SMT 查询](../../benchmarks/results/java-loops-all.tsv)在两种编译方式下各覆盖 29,680 个测试点。

[自建程序的独立 JPF 对照](../../benchmarks/results/jpf.tsv)固定具体整数，共 292 个程序与输入组合。分析器全部符合各自的预期，291 项与 JPF 一致。唯一分歧出现在 `TwinWake(13)`。通知者在持锁期间连续发送两次 `notify()`，被选中的第一名线程在解锁前无法重新等待，第二次通知应选中另一名等待者。JPF 报告仍有线程等待，分析器判定界内无环。[监听记录与 JVM 复核](../../benchmarks/jpf/README.md)保留了这处分歧。

上述回归、定向测试与 JPF 对照复用了部分程序。表中分别统计每组的查询次数。

## 复现与核对

只核对随仓库保存的表格时，在项目根目录执行 `python -B docs/talk/check_results.py`。要同时检查本地构建结果，先执行以下命令。

```powershell
.\gradlew.bat :analyzer:test :analyzer:benchmark :analyzer:memoryBenchmark
python -B docs/talk/check_results.py --build
```

[公开入口复测说明](../../benchmarks/results/public/README.md)列出上游提交、编译目录和四组测量命令。[JPF 复测说明](../../benchmarks/jpf/README.md)给出七组固定输入的运行方法。执行 `compare.py --all` 后，可用 `python -B docs/talk/check_results.py --jpf` 将新生成的逐项结果与存档核对。严格对照脚本会为 `TwinWake(13)` 返回非零退出码，表格校验脚本要求保留这处分歧。
