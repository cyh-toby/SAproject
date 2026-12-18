# Java 等待与通知基准

[分析设计与调研](DESIGN.md) · [外部基准](EXTERNAL.md) · [JPF 逐项结果](../jpf/wait.tsv)

16 个独立的标准 Java 程序都从 `main(String[] args)` 读取一个十进制整数。共享状态由同一把监视器保护，线程间先后关系由 `start`、`join` 或监视器建立。程序不依赖睡眠时间。分析假定没有外部中断、超时和虚假唤醒。`wait(0L)` 表示无限期等待。

## 判定与输入

[符号入口清单](cases.tsv)的 `inputs` 列给出预期触发值，分析时不固定参数。每个正例只有该整数能触发指定问题，每个对照在整个整数域内都应能排除该问题。[定值清单](fixed.tsv)对每个正例和对照各检查触发值与 0。给定触发值时只要求**存在**一种满足标签的执行顺序。

| 正例 | 触发值 | 对照 | 判定依据 |
|---|---:|---|---|
| [LostSignal](LostSignal.java) | 17 | [GuardedSignal](GuardedSignal.java) | 先等待通知线程退出，再登记等待。对照保存并检查就绪标志，先前的通知丢失也能继续。 |
| [OtherMonitor](OtherMonitor.java) | 42 | [MonitorAlias](MonitorAlias.java) | 通知和等待使用两个不同的对象。对照的两个数组元素指向同一对象。 |
| [OuterMonitor](OuterMonitor.java) | 31 | [OuterReleased](OuterReleased.java) | 主线程调用同步方法并等待，释放内层锁后仍持有通知者需要的外层锁。对照先退出外层临界区。 |
| [WrongWaiter](WrongWaiter.java) | 55 | [BroadcastSignal](BroadcastSignal.java) | 两个线程在同一监视器上等待不同条件。单次通知可能选择条件仍为假的线程。对照广播给所有当前等待者。 |
| [MesaRetry](MesaRetry.java) | 73 | [MesaRestored](MesaRestored.java) | 通知者释放锁前再次把计数降到 0。等待者拿回锁后重新检查并第二次等待。对照补充资源并再次通知。 |
| [ReacquireCycle](ReacquireCycle.java) | -7 | [NotifyThenUnlock](NotifyThenUnlock.java) | 等待者已收到通知并持有外层锁，通知者仍持有内层锁并申请外层锁。对照先释放内层锁。 |
| [JoinBeforeUnlock](JoinBeforeUnlock.java) | 19 | [JoinAfterUnlock](JoinAfterUnlock.java) | 两线程先后收到通知。主线程持锁等待工作线程退出，工作线程还需拿回该锁。对照在退出临界区后等待线程。 |
| [ReentrantJoin](ReentrantJoin.java) | 61 | [ReentrantRelease](ReentrantRelease.java) | 主线程重入两次后调用 `wait(0L)`，返回后退出一层仍然持锁。如果工作线程第二次申请锁时主线程已拿回锁并执行 `join`，形成环。对照先退出两层。 |

前五个正例应报告 `GLOBAL_BLOCKED`。每个活跃线程都阻塞，至少有一个线程仍在等待通知。最后三个正例应报告 `DEADLOCK`，给出两条等待边组成的环。清单的 `cycle` 只记录实际环长，全局阻塞填 0。

`WrongWaiter` 中的一个可行顺序是两个工作线程先后调用 `wait`，主线程写入 `go = true` 后只唤醒第二个线程，随后等待第一个线程退出。第二个线程拿回锁时发现 `done` 仍为假，重新等待。能令 `done` 成立的第一个线程仍在等待集合中。这个例子能检查只唤醒一个线程、唤醒目标的非确定选择以及 Mesa 式重新检查条件。

例如 `WrongWaiter` 需要两名线程合计等待三次才能看到上述阻塞。测试使用项目默认界限。共享版会自动增加纯等待循环的重试深度。带写入等业务逻辑的循环仍使用全局迭代预算。

## 复测

```powershell
.\gradlew.bat :analyzer:test --tests deadlock.bench.WaitBenchmarkTest
.\gradlew.bat :analyzer:installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/wait/MesaRetry.java --shared
& $cli analyze benchmarks/wait/MesaRetry.java --shared --input 0=0
& $cli analyze benchmarks/wait/ReacquireCycle.java --shared
```

[测试驱动](../../analyzer/src/test/java/deadlock/bench/WaitBenchmarkTest.java) 编译源文件后直接分析字节码。48 次查询中，预期 10 次全局阻塞、6 次环、32 次界内无环。阳性会核对输入、通知配对或等待边种类。直接在普通 JVM 中运行目标程序可能永久阻塞。

准备好 [JPF 固定版本](../jpf/README.md) 后，可独立复核全部 32 组定值输入。

```powershell
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --wait
```

结果写入 `analyzer/build/benchmarks/jpf-wait/results.tsv`。这些小程序的环外线程都能结束或阻塞，JPF 的 `NotDeadlockedProperty` 对全局停顿和锁环都报告死锁。对照要求 JPF 认出 8 次死锁和 24 次无环，同时要求分析器区分 5 次全局阻塞和 3 次局部环。JPF 的定值搜索不覆盖其他符号输入。
