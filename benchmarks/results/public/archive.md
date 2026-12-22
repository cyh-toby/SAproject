# 早期分组实验存档

[当前的三方统一实验](README.md)覆盖全部公开入口和固定输入。以下保留早期的界限实验和分组计时。

[入口与源码](inputs.tsv) · [默认界限](cases.tsv) · [扩大界限](expanded.tsv) · [单项复查](checks.tsv) · [串行原始计时](serial.tsv) · [计时汇总](timing.tsv)

## 实验对象

[Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062) 提供 54 个 `main`，[CalFuzzer](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b) 提供 54 个测试入口和 15 个源码入口，[UCLA Baseline](https://github.com/ucla-pls/baseline/tree/9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91) 提供 13 个，[JPF examples](https://github.com/javapathfinder/jpf-core/tree/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/examples) 提供 10 个。146 个入口中有 143 个固定为零参数，另有 2 个接收一个符号整数，1 个接收两个符号整数。

各表以 `id` 关联。`inputs.tsv` 中的 `source_paths` 用 `|` 分隔一次编译所需的源码路径，`argc` 指定参数个数，`max_call_depth` 用于扩大界限的实验。`scope_wait` 保留等待通知专项的人工分类。`drf-candidate` 为无数据竞争候选，`conditional-drf` 依赖无中断和无虚假唤醒的假设，`no-notifier` 缺少通知者，`sc-only` 仅用于顺序一致性压力测试，`non-target` 为专项之外的入口。

## 判定与界限

每项单独运行 `analyze`，沿用默认的线程创建深度 3、总线程数上限 16、整次分析时限 30 秒。默认普通循环总预算为 7，调用深度为 4。扩大界限时将普通循环总预算设为 12，按清单将调用深度设为 4、8 或 10。纯等待循环单独按需加深。

`ring` 记录等待环长度，`blocked` 记录全局阻塞时的存活线程数。报告等待环或全局阻塞时，脚本均要求见证通过事件重放。`NO_DEADLOCK_WITHIN_BOUNDS` 指在给定模型和界限内未发现死锁。`UNKNOWN` 的原因见 `reason`，其中 `timeout=1` 标出分析超时。表中 `-` 为缺失或不适用。

| 默认界限 | 入口 | 等待环 | 全局阻塞 | 界内未发现 | 未知 |
|---|---:|---:|---:|---:|---:|
| Java-Deadlocks | 54 | 23 | 1 | 12 | 18 |
| CalFuzzer tests | 54 | 9 | 0 | 35 | 10 |
| CalFuzzer src | 15 | 0 | 3 | 5 | 7 |
| UCLA Baseline | 13 | 3 | 1 | 6 | 3 |
| JPF examples | 10 | 0 | 1 | 3 | 6 |
| **合计** | **146** | **35** | **6** | **61** | **44** |

默认界限下，102 个入口得到明确结论，41 个阳性全部通过重放。按报告给出的首个原因归类，44 个未知中有 15 项涉及库对象分配，14 项涉及库方法调用，7 项涉及线程启动或其他线程 API，7 项涉及浮点常量、类型转换或多维数组。剩下的 CalFuzzer `Philo` 达到 30 秒时限。

扩大界限后，同一批主入口检出 **39 个等待环、6 项全局阻塞**，57 项界内未发现，44 项未知。与默认界限相比，只有下表中的 4 项判定改变。为确定具体原因，单项复查将其余参数固定为默认值。

| 程序 | 足以检出等待环的调整 | 环长 |
|---|---|---:|
| SimpleWhile | 普通循环总预算 7 → 12 | 12 |
| DiningPhil | 普通循环总预算 7 → 12 | 6 |
| PhilosophersStandalone | 调用深度 4 → 10 | 10 |
| PhilosophersDynamic | 调用深度 4 → 10 | 10 |

另测 [ThreadCrazyness](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/ThreadCrazyness/src/deadlockExamples/Test.java) 的 4 个静态方法，记录在 `expanded.tsv` 末尾，与 146 个主入口分开统计。`m2` 和 `m3_1` 全局阻塞，`m3` 和 `m4` 在界限内未发现死锁，4 项都与 JPF 一致。

## 对照数据

[Java Pathfinder 记录](jpf.tsv)保留了 80 个零参数入口的默认搜索结果，另有 4 个附加静态方法。采用 [jpf-core java-17](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)，主入口的外部时限为 30 秒，附加方法用直接转调的 `main` 适配器，外部时限为 45 秒。明确结论要求搜索正常结束、没有截断、有新状态，且 `NotDeadlockedProperty` 明确报告死锁，或无错误且存在正常终态。`states` 记录新状态数，`custom_jpf_prior` 单列历史定制搜索的结果。`order` 与 `wall_ms` 保留存档测量顺序和进程耗时。比较只取双方都有明确结论的入口，等待环和全局阻塞均按阳性统计。

80 个主入口中，JPF 有 76 个明确结论、3 个内存不足和 1 个超时。默认界限下双方均有结论的 72 项逐项一致，其中核心 40 项包含 34 个等待环和 6 个界内未发现。

[iGoodlock 记录](igoodlock.tsv)来自核心 40 项的第一条 JPF 轨迹。用 [CalFuzzer GoodlockDS](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/javato/activetesting/igoodlock/GoodlockDS.java) 和重入过滤器处理监视器事件，忽略 `join`，环长不限。在 JPF 的 34 个阳性中有 31 项产生候选，6 个阴性中有 1 项产生候选。两组对照均沿用独立存档。

## 计时方法

使用 Windows x64 和 Temurin 17.0.20.1+1，每次启动独立 JVM，固定 `-Xmx512m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2`。本轮 JAR 的 SHA-256 为 `fdddec160b8efa6fdddf9b2cd8ed9bd5134a0da0bc1ef641c57c6253ef91e901`。

主表与扩大界限的实验各用两个并行进程。性能统计单独运行核心 40 项和等待通知 8 项。用种子 731 依次打乱各组顺序，先用第一项预热一次，再对每个入口串行测量一次。`wall_ms` 包含 JVM 启动、前端加载、分析和退出，`analysis_ms` 记录分析器内部耗时，`smt_ms` 为其中的求解耗时。汇总时只计入对应指标有记录的入口。

| 串行组别 | 端到端中位数 | 端到端合计 | 内部分析中位数 | SMT 中位数 |
|---|---:|---:|---:|---:|
| 核心 40 项 | 1.249 s | 51.178 s | 184.05 ms | 111.85 ms |
| 等待通知 8 项 | 1.237 s | 19.645 s | 189.25 ms | 118.40 ms |

48 项串行结果与 JPF 全部一致。等待通知组中 4 项全局阻塞、4 项界内未发现。与默认主表相比，只有 `Philo` 的结论发生变化。它在批量运行时超时，串行运行用时 9.553 秒，得到界内未发现。主表保留批量运行结果。

[单项复查](checks.tsv)中，CalFuzzer `BoundedBuffer` 在普通循环总预算 7 时检出全局阻塞。预算降至 4 后，首次运行超时，串行计时结束后用相同命令单独复跑，端到端耗时 9.740 秒，内部分析 8.618 秒，得到界内未发现。`TestDeadlock6` 在预算 6 时界内未发现，预算 7 时检出长度为 4 的环。

## 复现

准备 Python 3.10 和 JDK 17，确保 `java` 和 `javac` 在 `PATH` 中。将上面四个含指定提交的 Git 仓库放在 `build/upstream/`，从本仓库根目录执行下列命令。若已有相同字节码，可跳过 `prepare.py`。

```powershell
.\gradlew.bat :analyzer:fatJar
$bench = "benchmarks/results/public"
python -B "$bench/prepare.py" build/upstream/Java-Deadlocks build/upstream/calfuzzer build/upstream/baseline build/upstream/jpf-core
python -B "$bench/run.py" cases
python -B "$bench/run.py" expanded
python -B "$bench/run.py" checks
python -B "$bench/run.py" serial
python -B "$bench/summarize.py"
```

[prepare.py](prepare.py) 从指定提交导出源码和必要的编译依赖，用 `javac -proc:none -g --release 17 -encoding UTF-8` 编译到新目录 `build/public/inputs/`。本轮重建了 123 个类目录，523 个 class 文件与原存档逐个核对一致。[run.py](run.py) 仅向分析器传入字节码。结果表和每条命令的报告保存在 `build/public/`。指定其他路径时，`--classes` 接收类目录的共同根目录，`--jar` 接收分析器 JAR 路径，`--out` 指定输出目录。

仅核对仓库内的记录和计时统计时执行 `python -B benchmarks/results/public/summarize.py --out benchmarks/results/public --check`。
