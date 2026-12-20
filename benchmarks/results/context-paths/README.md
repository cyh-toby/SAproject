# 公开死锁入口复测

[全部 146 项](cases.tsv) · [48 对串行原始计时](paired.tsv) · [计时摘要](timing.tsv) · [原始入口、源码和 JPF 结果](../cli-1929f9d/cases.csv) · [上次默认界限](../default-7.tsv)

## 条件和结论

同一台 Windows x64 机器，Temurin 17.0.20.1+1，Python 3.10.11。每次调用启动独立 JVM，设置 `-Xmx512m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2`。传入原字节码、入口和 `--arg-count`，只给共享版加 `--shared`。两版均使用默认调用深度 4、普通循环总预算 7、线程深度 3、总线程上限 16 和整次分析时限 30 秒。超时返回 `UNKNOWN`。主表按版分别运行，版内最多两例并行。

| 版本 | 等待环 | 全局阻塞 | 界内未发现 | 未知 | 与 JPF 均有结论且一致 |
|---|---:|---:|---:|---:|---:|
| 轻量版 | 35 | 0 | 52 | 59 | 62 / 62 |
| 共享版 | 35 | 6 | 61 | 44 | 72 / 72 |

按入口比较，两版在 146 项上的判定、环长和全局阻塞人数均与上次默认预算一致。核心 40 项各检出 34 个等待环，6 项界内未发现，逐项与已归档的 JPF 结果相符。等待通知组的 8 项，轻量版全部未知，共享版发现 4 项全局阻塞、3 项界内未发现。剩余的 CalFuzzer Philo 是共享版唯一达到 30 秒时限的入口。

`cases.tsv` 按 `id` 与原清单连接，`ring` 为等待环的线程数，`shared_blocked` 为全局阻塞时的存活线程数。所有阳性都检查了重放结果。JPF 对照复用已有数据，只在二元比较时合并等待环和全局阻塞。143 项固定为零参数，另外三项使用各自既定的参数个数。整组主要检查回归，对符号输入的路径组合加速应另看[专项实验](../../paths/README.md)。

## 计时

将 40 个核心入口、8 个等待通知入口分组，以种子 731 依次打乱两组。先在第一项各运行一次预热，不纳入统计。每个入口串行运行两个版本，轮流由轻量版、共享版先执行。端到端 `wall_ms` 包括 JVM 启动、Tai-e 加载、分析与退出，`analysis_ms` 和 `smt_ms` 来自分析报告，缺失值不计入对应指标。主表的并行运行时间不参与比较。每个入口每版测一次，没有方差估计。

| 核心 40 项 | 轻量版 | 共享版 |
|---|---:|---:|
| 端到端单例中位数 | 1.353 s | 1.354 s |
| 端到端总计 | 57.36 s | 54.86 s |
| 内部分析中位数 | 194.15 ms | 200.45 ms |
| 内部分析总计 | 8.019 s | 8.157 s |

在 8 项等待通知程序上，轻量版 8 项均未知。共享版串行时得到 4 项全局阻塞、4 项界内未发现。其中 Philo 串行运行 18.724 秒后返回界内未发现，报告内部分析耗时 17.444 秒。这是串行与批量判定的唯一差异。主表保留批量超时结果。等待组两版得到的明确结论数不同，不用耗时差异评价相同任务的速度。

## 复现

用 [Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062)、[CalFuzzer](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b)、[UCLA baseline](https://github.com/ucla-pls/baseline/tree/9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91)、[JPF examples](https://github.com/javapathfinder/jpf-core/tree/c517709377c52fc91f04544fa8e3c2eaed9b3341) 的固定版本。从仓库根目录执行下列命令。将四个含指定提交的本地 Git 仓库依次放在 `build/upstream/` 下的 `Java-Deadlocks`、`calfuzzer`、`baseline`、`jpf-core` 目录。[prepare.py](prepare.py) 从指定提交导出源码和编译所需的库，保留工作树，调用 javac 17 编译到独立的输出位置。已有该批字节码时可跳过编译步骤。

```powershell
.\gradlew.bat :analyzer:fatJar
$bench = "benchmarks/results/context-paths"
python -B "$bench/prepare.py" build/upstream
$classes = "build/context-external/inputs/classes"
python -B "$bench/run.py" light --classes $classes
python -B "$bench/run.py" shared --classes $classes
python -B "$bench/run.py" paired --classes $classes
python -B "$bench/summarize.py"
```

独立进程的报告和结果表默认保存在 `build/context-external/`。只分析目标字节码，不执行被测程序。`run.py` 支持 `--jar` 指定快照。本次两版覆盖与计时均使用同一 JAR，SHA-256 为 `3bb0606a5b2ac3824d51d18a40454b20cbb477a604feb119deec1c081b367ba3`。复测使用 123 个存档类目录，按上游提交重建的 523 个 class 文件均与存档逐字节相同。
