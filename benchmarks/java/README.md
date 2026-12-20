# 手写 Java 并发基准

每组有两个可单独编译的源文件。左侧程序存在一种输入和调度使线程循环等待，右侧程序改变锁序、等待时机或输入约束来消除该环。各类只使用 JDK 的线程和锁。空的临界区保留加锁和释放的动作。

[入口预期](cases.tsv) 共 28 行。前 5 组使用无命令行输入的标准主方法，第 6 组使用两个十进制命令行参数，后 8 组使用分析器支持的标量 `main(int ...)` 入口。这里的省略号表示多个独立的 `int` 形参。含参数的 9 组都给出了正例唯一的触发输入，求解时保持参数自由。无输入或无解时 `inputs` 列填 `-`。[定值对照](fixed.tsv) 另外给出 45 次固定所有参数的查询，包括每个正例的触发值、两组破坏成环条件的输入，以及对应反例的两组输入。

| 可成环 | 对照 | 环长 | 判定依据 |
|---|---|---:|---|
| [ClassInstanceInversion](ClassInstanceInversion.java) | [ClassThenInstance](ClassThenInstance.java) | 2 | 静态同步方法锁住类对象，实例同步方法锁住接收者。对照统一先取类锁 |
| [NestedJoins](NestedJoins.java) | [NestedRelease](NestedRelease.java) | 3 | 主线程等协调线程，协调线程等新建的写线程。对照在等待前释放写线程所需的锁 |
| [RelayJoin](RelayJoin.java) | [RelayRelease](RelayRelease.java) | 4 | 三个工作线程由主线程依次启动。发布等索引，索引等写入，写入等主线程的锁。对照在等待发布前解锁 |
| [DiningRing](DiningRing.java) | [OrderedForks](OrderedForks.java) | 3 | 循环中启动的三个线程可分别拿到左叉。对照按编号递增取叉 |
| [CounterReentry](CounterReentry.java) | [CounterRelease](CounterRelease.java) | 2 | 从同步方法返回后调用者仍持外层监视器。对照退出两层后才等待 |
| [CliCrossing](CliCrossing.java) | [CliExclusive](CliExclusive.java) | 2 | `x+y=29` 与 `x=37` 要求 `y=-8`，对照排除了这个值 |
| [MixedInversion](MixedInversion.java) | [MixedOrdered](MixedOrdered.java) | 2 | 同一个 `ReentrantLock` 的监视器和显式锁可以构成反向锁序。对照统一先取监视器 |
| [RetainedLock](RetainedLock.java) | [SeparateMonitor](SeparateMonitor.java) | 2 | 显式锁重入后只解锁一次，外层持有仍有效。对照外层只持对象监视器 |
| [AliasedSlots](AliasedSlots.java) | [DisjointSlots](DisjointSlots.java) | 2 | 写线程要求 `ticket=shard+17`。当 `shard=3` 时两边都选中第 3 号桶。对照总是错开一桶 |
| [TransferInversion](TransferInversion.java) | [RankedTransfer](RankedTransfer.java) | 2 | 两次转账反向锁住账户。对照统一按账户编号加锁 |
| [ThreeWayCycle](ThreeWayCycle.java) | [ThreeWayGuarded](ThreeWayGuarded.java) | 3 | 三条边分别要求 `x-y=50`、`y+z=41`、`z=38`。对照以静态同步方法串行化三次移动 |
| [LoopRing](LoopRing.java) | [LoopSerial](LoopSerial.java) | 4 | 四个客户全部启动且命令为 419 时才能闭环。对照逐个启动并等待 |
| [OverflowJoin](OverflowJoin.java) | [OverflowFiltered](OverflowFiltered.java) | 2 | `Integer.MAX_VALUE + 1` 回绕至 `Integer.MIN_VALUE`。对照还要求序号为负，两个条件互斥 |
| [MutualJoin](MutualJoin.java) | [ExclusiveJoin](ExclusiveJoin.java) | 2 | 两个线程可以互相等待结束。对照在相同输入下最多执行一个方向的等待 |

## 单例复查

在仓库根目录运行以下 PowerShell 命令。默认循环预算 7 足以覆盖上述所有案例。各案例按无外部中断、正常返回分析。

```powershell
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/java/ThreeWayCycle.java
& $cli analyze benchmarks/java/ThreeWayCycle.java --input '0=53,1=3,2=39'
& $cli analyze benchmarks/java/ThreeWayGuarded.java
& $cli analyze benchmarks/java/CliCrossing.java --arg-count 2
```

首条分析应求得 `53,3,38` 与三线程环。把最后一个参数改为 39 或增加外层类锁，结果均为界内无环。最后一条分析求得 `37,-8`。这些输入允许死锁，能否在一次真实执行中观察到还取决于调度。
