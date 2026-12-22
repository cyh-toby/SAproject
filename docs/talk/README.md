# 从一组整数到一条死锁调度

主线程持有 `gate`，等待子线程退出。子线程读到 `ready == true` 才会申请 `gate`。**给定 Java 源码，怎样找出一组能让它们互相等待的输入？**

[逐步推导](architecture.md) · [实验与对照](experiments.md) · [项目报告](../../Report.md) · [现场演示](demo.py)

## 演讲顺序

| 时间 | 展示内容 | 要点 |
|---|---|---|
| 1 分钟 | [NumericArgs](../../analyzer/src/test/pku/NumericArgs.java) | 从 `x == 17` 和 `y == x + 1` 算出输入。找出锁和 `join` 构成的两条等待边 |
| 2 分钟 | [ReadyJoin](../../benchmarks/shared/ReadyJoin.java) 与下图 | 让观众分别想象工作线程在写入前、写入后读取 `ready`。同一组输入可以产生两种结果 |
| 2 分钟 | [符号执行与求解](architecture.md) | 先用符号表示读值，再把它和事件的先后次序一起求解。展示报告里 `READ` 的写入来源 |
| 1 分钟 | [ReadyAfterJoin](../../benchmarks/shared/ReadyAfterJoin.java) | 把写入移到 `join` 之后。工作线程退出前只能读到初值，等待环消失 |
| 1 分钟 | [MesaRetry](../../benchmarks/wait/MesaRetry.java) | 在通知与解锁之间又修改一次变量。被唤醒的线程重新拿锁、检查条件，再次进入等待 |
| 1 分钟 | [实验结果](experiments.md) | 分开回答能处理多少公开入口、已知预期的程序是否判对、和 JPF 的判断是否一致 |

![ReadyJoin 的写入来源和等待环](figures/ready-join.svg)

## 现场演示

在仓库根目录执行。需要 JDK 17、Python 3 和项目的求解器依赖。脚本让分析器读取 Java 源码，核对每份报告的结论、输入和重放结果。

```powershell
.\gradlew.bat :analyzer:fatJar
python -B docs/talk/demo.py
```

默认运行前四项。`python -B docs/talk/demo.py --all` 运行全部九项，完整报告保存在 `build/talk/demos/`。演讲时可直接打开报告，用 `H` 定位发生阻塞的时刻。

| 编号 | 程序 | 现场指出的证据 |
|---|---|---|
| 01 | NumericArgs | `Input values: 17 18`，两线程等待环 |
| 02 | ReadyJoin | `17 18`，工作线程的 `READ` 来自主线程的 `WRITE` |
| 03 | ReadyAfterJoin | `NO_DEADLOCK_WITHIN_BOUNDS` |
| 04 | MesaRetry | `73`，第二次等待没有通知，`GLOBAL_BLOCKED` |
| 05、06 | [RecursiveTriangle、RecursiveFold](../../benchmarks/paired/README.md) | 固定 `x = 23`，求得 `y = -9` 和三线程环。把最后一条边改成重入后，同一输入界内无环 |
| 07 | [ReacquireTrio](../../benchmarks/protocols/ReacquireTrio.java) | `56`，重新拿锁、`join` 和申请外锁构成三线程环 |
| 08、09 | [VersionedRoute](../../benchmarks/routing/README.md) | `0 6 1` 界内无环，`0 6 2` 有环。引用和版本号来自同一段可行的执行 |

只演示第二项时，可以直接使用课程入口。

```powershell
.\gradlew.bat run --args="-cp benchmarks/shared -m ReadyJoin -a deadlock=arg-count:2 --output build/ready.txt"
```

## 答辩提示

**输入相同，为什么在 JVM 里有时能运行完？** 报告给出一组输入和一种可行调度。若子线程先读到 `false`，它可以直接退出。`replay OK` 表示分析器已逐步重放报告中的调度。

**同一个方法调用两次，怎样知道谁在等谁？** 线程身份来自动态的 `start`，方法调用栈和循环次数区分同一行的多次执行。判断重入时看线程和锁对象。持有计数归零时，其他线程才能取得这把锁。

**如果时间到了怎么办？** 命令行默认限时 30 秒，可用 `--timeout-ms` 指定毫秒数。超时返回 `UNKNOWN`。循环、调用和线程展开的界限单独列在报告开头。

[流程图](figures/paths.svg) · [调度图](figures/ready-join.svg) · [覆盖图](figures/coverage.svg)
