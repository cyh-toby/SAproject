# 从一组整数到一条死锁调度

**建议用这个问题开场**　主线程拿着锁等待子线程结束，子线程只在特定条件下申请这把锁。能不能只给分析器 Java 源码，就让它找出会出问题的命令行参数，并告诉我们哪个线程先做了什么？

[两版架构与源码](architecture.md)　·　[实验数据与限制](experiments.md)　·　[公开基准明细](../../benchmarks/results/context-paths/README.md)　·　[演示脚本](demo.py)

## 建议的讲述顺序

| 段落 | 画面与操作 | 想让听众得到的结论 |
|---|---|---|
| 1　为什么看锁序不够 | 展示 [NumericArgs](../../analyzer/src/test/pku/NumericArgs.java)。遮住答案，请听众解 `x == 17` 和 `y == x + 1` | 只有一把普通锁也会死锁，因为 `join` 同样能让线程互等 |
| 2　先解释轻量版 | 运行示例 01。沿着报告的 `T0 → T1 → T0` 指出每一条边 | 用同一组输入选择程序路径，再由 SMT 判断这些线程能否同时卡住 |
| 3　制造一个轻量版答不了的问题 | 换成 [ReadyJoin](../../benchmarks/shared/ReadyJoin.java)，运行 02 与 03，强调两个命令只相差 `--shared` | 读到什么与谁先运行有关。轻量版保留未知，共享版一起求解值与次序 |
| 4　只移动一行代码 | 展示下图，再运行 04 [ReadyAfterJoin](../../benchmarks/shared/ReadyAfterJoin.java) | 把写入移到等待之后，读就无法读到它，锁环失去必要条件 |
| 5　通知与等待 | 运行 05 [MesaRetry](../../benchmarks/wait/MesaRetry.java)，指出 `WAIT → NOTIFY → REACQUIRE → WAIT` | 收到通知后仍得重新检查条件。只有一个存活线程也会全局阻塞 |
| 6　证据和局限 | 用[覆盖图](figures/coverage.svg)和[核心组对照](experiments.md)收尾 | 共享版增加覆盖，JPF 通常更快。展开界限、模型假设和未知项决定结论能说到哪一步 |

![ReadyJoin 的输入、写入来源和等待环](figures/ready-join.svg)

**这张图可以这样讲。** 输入 17 和 18 使主线程写入真值，但子线程也可能在写入前就读完了。这里给出的是一种会死锁的执行。图中两条红线表达不同的原因。主线程等待工作线程的生命周期结束，工作线程等待主线程持有的锁。这条因果链同时需要共享读值、线程生命周期和锁的持有关系。

## 现场演示与备份

在仓库根目录使用 JDK 17 和 Python 3。先打包一次。下面的脚本调用已打包的分析器，逐项检查判定和见证，不直接运行可能卡住的被分析程序。

```powershell
.\gradlew.bat :analyzer:fatJar
python -B docs/talk/demo.py
python -B docs/talk/demo.py --all
```

默认运行 01～05。附加 `--all` 运行全部 10 项。每项独立使用默认 30 秒时限，完整文本写到 `build/talk/demos/`，可以提前跑好，现场直接展示。编号、锁对象序号与耗时可能因构建环境变化，判断时看输入、事件顺序和等待边。

只想演示最关键的一步时，运行课程式入口即可。

```powershell
.\gradlew.bat run --args="-cp benchmarks/shared -m ReadyJoin -a deadlock-shared=arg-count:2 --output build/ready.txt"
```

| 编号 | 模式与输入 | 应看到的输出 |
|---|---|---|
| 01 | NumericArgs，轻量，全符号 | `17 18`，主线程持锁等待子线程，二人环 |
| 02 | ReadyJoin，轻量，全符号 | `UNKNOWN`，原因指向跨线程依赖的 `ready` |
| 03 | ReadyJoin，共享，全符号 | `17 18`，`READ` 的来源是 T0 的 `WRITE`，二人环 |
| 04 | ReadyAfterJoin，共享，全符号 | `NO_DEADLOCK_WITHIN_BOUNDS` |
| 05 | MesaRetry，共享，全符号 | `73`，第二次等待未收到通知，`GLOBAL_BLOCKED` |
| 06～07 | [RecursiveTriangle / RecursiveFold](../../benchmarks/paired/README.md)，轻量 | 先固定 `x = 23` 求得 `y = -9`，三线程环。最后一条边改成重入后，同一输入无环 |
| 08 | [ReacquireTrio](../../benchmarks/protocols/ReacquireTrio.java)，共享 | `56`，重新拿锁、`join`、申请外锁连成三线程环 |
| 09～10 | [VersionedRoute](../../benchmarks/routing/README.md)，共享 | `0 6 1` 界内无环，`0 6 2` 有环。引用与版本号必须来自同一段可行历史 |

## 答辩备忘

**找到一组输入就一定会死锁吗？** 不保证。我们问的是是否存在一组输入和一种合法调度。普通 JVM 重跑同一输入可能走另一种调度。报告里的 `replay OK` 说明具体事件序列已通过模型内重放。

**同一行重复取锁为什么不误报？** 动态事件区分线程与调用上下文，资源按对象身份区分。两次事件可以是同一线程对同一资源的重入。重入计数回到零才对外释放，`wait` 对当前监视器有单独的释放与恢复规则。

**多个线程能随意拼接路径吗？** 每个线程有独立的候选路径，但必须共享一组入口参数。子线程还要满足创建它的条件。跨路径组合可能带来此前没出现过的写入干扰，所以在合并后还要核对读写依赖。可用 [ContextGrid](../../benchmarks/paths/ContextGrid.java) 演示嵌套创建和私有对象写入。

**既然共享版更全面，为什么保留轻量版？** 轻量版的路径条件和锁轨迹便于解释，不必为每个相关读值引入跨线程写入选择。共享版能覆盖更多程序，但约束规模和分支合并代价也会变化。此次测量没有显示轻量版普遍更快。

**为什么不报告全体程序的准确率？** 公开主表没有覆盖全部入口的独立真值。可以报告共享版在 146 项中有 102 项得到明确结论、与 JPF 在共同确定的 72 项一致。核心组两版在[默认预算 7](../../benchmarks/results/context-paths/cases.tsv) 下均为 40/40 一致，旧预算 4 下均为 39/40。不能省略分母和界限。

**怎样避免用自己的编码验证自己？** 用算术推导触发输入，穷举小程序的临界区顺序，用 JPF 搜索相同字节码。发现 [TwinWake 的分歧](../../benchmarks/jpf/README.md)后，保留原始结果，再核对 Java 规范、JPF 监听记录和实际 JVM 观测。

**分析会一直跑吗？** 项目命令行默认 30 秒，超时终止工作进程并报告 `UNKNOWN`。只使用进程内 API 时无法强制终止卡住的原生调用。限制分析用时不代表支持目标程序的定时等待。

## 可直接插入幻灯片的矢量图

[两版架构](figures/paths.svg)　·　[ReadyJoin 调度](figures/ready-join.svg)　·　[覆盖与交叉对照](figures/coverage.svg)

演示时间紧时，可以保留 01～04 以及覆盖图，把条件等待、反例推导和详细实验留到问答。
