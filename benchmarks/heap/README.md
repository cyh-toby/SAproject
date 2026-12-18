# 共享堆专项基准

16 个独立的 JDK 17 程序，均可通过标准 `main(String[] args)` 接收一个十进制 `int`。程序用同一把监视器保护冲突访问，或利用 `start()` 与 `join()` 建立先后关系。所有程序都没有循环。每个正例只有一个能形成死锁的整数输入，存在一个死锁调度即可判为有环。

前七个正例中，主线程持有 `gate` 并等待读线程退出。读线程先在另一个监视器保护下获取数据，随后尝试申请 `gate`。最后一组检查两把锁的获取顺序，等待环的两条边都是监视器申请。

| 正例 | 触发值 | 无环对照 | 判定依据 |
|---|---:|---|---|
| [AccountSignal](AccountSignal.java) | 73 | [DistinctAccounts](DistinctAccounts.java) | 余额初值 11，通过别名加上输入后等于 84。对照中另一账户的同名字段仍为 11。 |
| [SiblingPublication](SiblingPublication.java) | -9 | [PostJoinWrite](PostJoinWrite.java) | 读线程先启动，写线程仍可能先发布新对象。对照中写入必须在读线程退出后发生。 |
| [CapturedSlot](CapturedSlot.java) | 73 | [CapturedOverwrite](CapturedOverwrite.java) | 局部数组被线程捕获，符号下标命中第 1 号槽。对照在读前将该槽清零。 |
| [EmbeddedArray](EmbeddedArray.java) | 42 | [EmbeddedTwinArrays](EmbeddedTwinArrays.java) | 实例数组的初始元素 7 被更新为 49。对照中的读写分别发生在两个不同数组上。 |
| [SelectedMonitor](SelectedMonitor.java) | 17 | [SupersededMonitor](SupersededMonitor.java) | 共享字段决定监视器身份。对照在读前用新对象覆盖了该字段。 |
| [ClearedReference](ClearedReference.java) | 31 | [CopiedReference](CopiedReference.java) | 引用变为 `null` 时申请锁。对照保存了旧引用，后续改变原字段不会改变副本。 |
| [MonitorArray](MonitorArray.java) | 21 | [MonitorNeighbor](MonitorNeighbor.java) | 通过数组别名替换被申请的锁。对照中的 `slot` 与 `1 - slot` 永远不同。 |
| [DispatchSwitch](DispatchSwitch.java) | 42 | [DispatchOverride](DispatchOverride.java) | 静态接口字段指向反向取锁的实现。对照强制读到重写了父类方法的子类对象，两线程同序取锁。 |

[符号清单](cases.tsv) 覆盖 16 个入口，其中 8 个有环，8 个无环。[定值清单](fixed.tsv) 给每对程序各输入该正例的触发值和 0，共 32 次查询，其中 8 次有环，24 次无环。可以将每行的类名和输入原样交给 JPF。定值对照只检查选定的输入，符号查询遍历的输入域为整个 Java `int` 范围。

## 实测覆盖变化

[逐项结果](../results/heap.tsv)中的 `old` 是 [6912a96](https://github.com/cyh-toby/SAproject/commit/6912a9650c0840653f6beb5d8853130d3ce9083a) 的共享版。`cases` 行的输入列是预期见证，分析时不固定参数。`fixed` 行在分析时绑定该输入。

| 查询 | 旧共享版 | 轻量版 | 新共享版 |
|---|---|---|---|
| 16 个符号入口 | 16 未知 | 3 无环、13 未知 | 8 有环、8 无环 |
| 32 个定值输入 | 4 无环、28 未知 | 11 无环、21 未知 | 8 有环、24 无环 |

新共享版的 8 个符号见证均找到预期触发值并通过事件重放。定值输入的 [JPF 对照](../jpf/heap.tsv)全部与标签和新共享版一致。另见[外部原版程序复测](EXTERNAL.md)。

## 复测

在仓库根目录运行以下 PowerShell 命令。

```powershell
.\gradlew.bat :analyzer:test --tests deadlock.bench.SharedHeapBenchmarkTest
.\gradlew.bat :analyzer:installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/heap/DispatchSwitch.java --shared
& $cli analyze benchmarks/heap/DispatchSwitch.java --shared --input 0=0
& $cli analyze benchmarks/heap/DispatchOverride.java --shared
```

[测试驱动](../../analyzer/src/test/java/deadlock/bench/SharedHeapBenchmarkTest.java) 编译程序后分析字节码。对正例，除判定、输入和环长度外，还验证等待边种类，以及具体重放时确有其他线程的写入供给读取。直接在普通 JVM 上执行这些程序可能永久阻塞。

准备好 [JPF 的固定版本](../jpf/README.md)后，执行 `python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --heap` 可独立复核全部 32 组定值输入。
