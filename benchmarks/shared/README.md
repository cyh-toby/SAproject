# 全局共享变量对照

每组程序只调整一处共享写入。所有用例均采用 Java 原生线程与监视器。表中的正例输入允许死锁，能否成环还取决于实际的读写顺序。每个对照在默认界限与顺序一致性假设下均应无环。

| 有环入口 | 触发输入 | 无环对照 | 判定依据 |
|---|---|---|---|
| [FlagOrder](FlagOrder.java) | `73 -31` | [FlagAfterLock](FlagAfterLock.java) | 一个线程持 A 写入 `x+y`，另一个持 B 时必须读到 42 且满足 `x==73` 才会申请 A。把写入移到取得 B 之后，等待 B 的线程就尚未执行该写入。 |
| [ReadyJoin](ReadyJoin.java) | `17 18` | [ReadyAfterJoin](ReadyAfterJoin.java) | 主线程持锁等待子线程。子线程读到 `ready` 为真且第二个参数为 18 时尝试取得该锁。若等子线程结束才设置 `ready`，子线程只能读到初始值。 |
| [ArrayJoin](ArrayJoin.java) | `42` | [ArrayOverwrite](ArrayOverwrite.java) | 写线程在释放 `guard` 后仍持有 `gate` 并等待子线程。若在释放 `guard` 前把同一数组元素覆盖为 0，子线程无法读到较早的 42。两个程序的全部读写都使用下标 1。 |

## 复查

在仓库根目录运行以下 PowerShell 命令。第一条分析使用课程式整数入口，第二条读取标准主方法的两个十进制参数。

```powershell
.\gradlew.bat run --args="-cp benchmarks/shared --input-classes FlagOrder -a deadlock --output build/shared-flag.txt"
.\gradlew.bat run --args="-cp benchmarks/shared -m ReadyJoin -a deadlock=arg-count:2 --output build/shared-ready.txt"
```

使用独立命令可固定一个参数，让求解器补出另一个参数，再固定一组破坏成环条件的输入。

```powershell
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/shared/ReadyJoin.java --arg-count 2 --input 0=17
& $cli analyze benchmarks/shared/ReadyJoin.java --arg-count 2 --input '0=17,1=19'
& $cli analyze benchmarks/shared/ArrayJoin.java
& $cli analyze benchmarks/shared/ArrayOverwrite.java
```

[入口测试](../../analyzer/src/test/java/pku/MemoryAnalysisTest.java) 核对六个程序的结论、正例的环长与触发输入，以及线程数上限。

## 如何复核分析结果

```powershell
.\gradlew.bat :analyzer:build :analyzer:memoryBenchmark
python -B benchmarks/summarize_memory.py
```

使用默认种子和规模时，以下各组的每个查询都通过了核对，均无 `UNKNOWN`。同一个类有多组输入，表中的查询数包含符号查询和定值查询。这些数字只描述本次测试覆盖的语义。

| 对照组 | Java 类 | 查询 | 有环 | 界内无环 |
|---|---:|---:|---:|---:|
| 静态标量与 SC 调度穷举 | 172 | 516 | 276 | 240 |
| 全局数组与 JVM 具体读写 | 32 | 96 | 50 | 46 |

1. [标量程序生成器](../../analyzer/src/test/java/deadlock/bench/SharedProgram.java) 生成 7 组程序。控制流只区分 `x == 73` 和其他整数。`entry` 查询对两组参考答案取存在量词，另外分别固定 0 和 73。[独立穷举器](../../analyzer/src/test/java/deadlock/bench/SharedOracle.java) 逐步枚举已启动线程可执行的读写、锁和等待，覆盖写入时机、两次采样、第三线程传值、丢失更新及循环依赖。阳性要求实际有一条参考调度符合见证的输入、操作、读值和等待环，允许补回被切掉的无关访问。
2. [数组对照](../../analyzer/src/test/java/deadlock/bench/SharedArrayOracleTest.java) 的程序只在输入 0、1 时进入并发区。参考侧枚举读取下标、读取元素与主线程各写入的相对次序，用独立类加载器执行真实的数组初始化和读写方法。没有运行会阻塞的目标主方法。覆盖同址覆盖、异址保留、引用别名、独立数组以及从全局字段或另一个数组取得下标。共检查 184 种具体交错。

逐项结果和耗时在 `analyzer/build/benchmarks/memory/` 下的 `memory.tsv` 和 `array.tsv` 中。`summary.tsv` 可与[分组实测记录](../results/memory.tsv)核对。常规 `test` 分别抽取 54 和 24 次查询。

[共享语义测试](../../analyzer/src/test/java/deadlock/SharedGlobalsTest.java)、[边界测试](../../analyzer/src/test/java/deadlock/SharedBoundariesTest.java)及[优化与重放测试](../../analyzer/src/test/java/deadlock/GraphOptimizationTest.java)另行覆盖并发改写、类初始化深度、兄弟线程启动先后、伪造见证、未知前沿和循环界限。三代线程的用例检查写入裁剪，要求保留有条件的覆盖写和主线程在启动后执行的并发写。24 个独立条件分支的例子保留不到 10 个事件，另一例移除 200 次无关读写，仍能追溯决定等待的跨字段赋值。

另用 [Java Pathfinder](../jpf/README.md) 在相同字节码上独立检查上方六个样例的 11 组定值输入。[逐项结果](../jpf/shared.tsv) 中 3 组有环、8 组无环。JPF 检查的是具体输入和全局阻塞，这里的示例均满足相应条件。
