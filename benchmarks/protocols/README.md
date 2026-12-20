# 多轮等待、共享数据与重新取锁

这组测试面向共享版。8 个独立的 JDK 17 程序通过 `main(String[] args)` 读取一个十进制整数。每个程序只有一个触发值。测试先让 SMT 从完整的 `int` 域中求出该值，再分别固定触发值与相邻的安全值。3 组查询作用于同一源码，使用默认展开界限。请用分析器检查这些程序，直接运行阳性输入可能导致进程永久等待。

## 预期如何确定

所有程序都在持有监视器时启动下一名需要该锁的参与者。下一名参与者只有在当前线程释放锁之后才能进入。共享字段和数组的访问由对应监视器保护。以下推理假定没有外部中断、定时唤醒和虚假唤醒。安全结论指不存在所查的死锁或全局阻塞，不涉及调度公平性。

| 程序 | 触发值 | 安全值 | 正例和对照的关键区别 |
|---|---:|---:|---|
| [TwinWake](TwinWake.java) | 12 | 13 | 发送者进入临界区时已有两名等待者。一次单播留下任意一人，两次单播必定选择不同的人。 |
| [BroadcastDebt](BroadcastDebt.java) | 23 | 24 | 连续两次广播发生在第一次等待期间，第二次广播时集合已空。对照改由下一轮启动的线程发出第二次广播。 |
| [SignalSwitch](SignalSwitch.java) | 34 | 35 | 通知者发出第一条通知后仍持有锁，改写共享引用。主线程拿回锁后读取新对象，在该对象上等待。后续通知仍发给旧对象。对照中两个对象相同。 |
| [GuardedSlots](GuardedSlots.java) | 45 | 46 | 写入者先置位数组元素 0，广播后再清除一个元素。清除元素 0 会使主线程复查后再次等待，清除元素 1 则可退出。 |
| [ReacquireTrio](ReacquireTrio.java) | 56 | 57 | 主线程等待重新获取内锁，通知者持内锁并等待第三个线程退出，第三个线程申请主线程保留的外锁，形成三线程环。对照中通知者直接释放内锁。 |
| [DelayedPickup](DelayedPickup.java) | 67 | 68 | 主线程已经被通知，通知者保留第一把锁并在第二把锁上等待。两人都不能前进，但只有后者还在等待集。对照增加一个能通知第二把锁的线程。 |
| [AckRound](AckRound.java) | 78 | 79 | 两名线程交替发送、等待和应答。缺少最后一条通知时，主线程的第二次等待无法返回。前两条通知已经分别用于一次等待。 |
| [BroadcastRing](BroadcastRing.java) | 89 | 90 | 广播唤醒两名等待者，其中只有主线程持有外锁。通知者还持有内锁，申请外锁后与主线程形成二人环。对照中通知者不申请外锁。 |

[符号清单](cases.tsv)和[定值清单](fixed.tsv)合计 24 次查询，预期 12 次 `GLOBAL_BLOCKED`、4 次 `DEADLOCK`、8 次 `NO_DEADLOCK_WITHIN_BOUNDS`。每个正例查两次，其中一次是符号查询。[测试代码](../../analyzer/src/test/java/deadlock/bench/ProtocolCorrectnessTest.java)还检查通知配对、等待次数、跨线程读值来源、重新取锁的阻塞位置和环上的边种类，允许单播在两个合格等待者之间任选其一。

## 复测

在仓库根目录执行以下命令。最后一条需要[已准备的 JPF 仓库](../jpf/README.md)。

```powershell
.\gradlew.bat :analyzer:test --tests deadlock.bench.ProtocolCorrectnessTest
.\gradlew.bat :analyzer:installDist
& .\analyzer\build\install\analyzer\bin\analyzer.bat analyze benchmarks/protocols/ReacquireTrio.java --shared
& .\analyzer\build\install\analyzer\bin\analyzer.bat analyze benchmarks/protocols/ReacquireTrio.java --shared --input 0=57
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --protocols
```

JPF 对照覆盖 16 个固定输入。按上表推理，预期 8 次全局停顿和 8 次正常结束。两个环形程序中的环外线程也会结束或阻塞，因此 JPF 在这里能观察到两类阳性。共享版仍需分开给出 6 个全局阻塞与 2 个等待环，并通过具体重放。

## 保留的差异

固定版本的 JPF 在 16 次定值对照中有 15 次与清单一致。`TwinWake(13)` 的 JPF 终态显示两名线程都处于 `WAITING`，而共享版和清单均判定为界内未发现死锁。脚本保留这个不一致，并以非零状态退出。

主线程持有 `gate` 并启动第二名线程，只有主线程登记等待并释放锁后，第二名线程才能进入。第二名线程同样持有 `gate` 再启动通知者。因此首次通知前有两名等待者。在题设下，[Java 语言规范 §17.2.2](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.2) 要求一次 `notify()` 从非空等待集中选出并移除一名线程。通知者两次单播之间一直持锁，第一次选中的线程无法重新进入等待集，第二次必定唤醒剩下的一名线程。

使用 Temurin 17.0.20.1+1 在独立守护线程组中反复调用原始 `main`，在记录结果后才中断残留等待者。输入 12 的 500 轮均只余一名等待者，输入 13 的 500 轮全部线程均结束。这些 JVM 观测用于辅助核对，不能代替上述顺序推理。

对 JPF 增加[只读监听器](../jpf/NotifyAudit.java)后，两个输入都显示通知后仍有两人等待。因此即使输入 12 的判定一致，JPF 和模型中的阻塞人数也不相同。[诊断说明及命令](../jpf/README.md) · [原始观测](../jpf/notify-audit.txt)
