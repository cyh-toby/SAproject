# Java 死锁基准

**现在可直接用 `-a deadlock` 分析普通 Java 源码。** 见[原版运行记录](JAVA.md)。下面的脚本模型用于额外的带标签回归与交错穷举。

**推荐用 [Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062) 挑小案例，用本目录的 `Sync` 版本做回归。** JPF 补充六线程环和多次等待，jcstress 和 CERT 提供无环对照。直接编译上游样例得到的兼容性记录与改写后的正确性数据分开保存。参见[本次结果](RESULTS.md)和[项目语义](../架构.md)。

## 快速运行

仓库根目录，JDK 17，以下为 PowerShell 命令。其他系统可用 `./gradlew`。常规任务无需克隆上游仓库。

```powershell
.\gradlew.bat check
.\gradlew.bat :analyzer:benchmark
.\gradlew.bat :analyzer:installDist :analyzer:compileSubjectsJava
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
$classes = 'analyzer\build\classes\java\subjects'
& $cli analyze $classes '<PublishedPatterns: void phases(int)>' --input 0=3
& $cli analyze $classes '<PublishedPatterns: void phases(int)>' --input 0=2
& $cli analyze $classes '<ProtocolModels: void relay(int)>'
```

`phases` 是很好的演示。所有工人都依次嵌套申请 AB、BC、CA，每组释放后才进入下一阶段。三个工人可以分别停在三个阶段，各持一把锁并等待下一把，两个工人无法构成环。`relay` 用三次 `join` 和一次锁等待组成四线程环，输入非正时先释放锁，环消失。

- `check` 覆盖完整具名目录和一小组生成样例，还包含单独的边界、重放和跨线程预算回归。
- `:analyzer:benchmark` 每次重新生成并求解完整调度集。源码、逐例结果和具名结果在 `analyzer/build/benchmarks/schedules/{Schedules.java,schedules.tsv,catalog.tsv}`。例如加 `-PbenchExtra=256 -PbenchSeed=12345` 可换随机后缀，系统枚举部分不变。种子默认 `0x5a17`，额外生成 128 例。
- `Sync` 的原生方法是分析标记。只分析所编译的字节码，不直接运行这些方法。

## 筛选和改写依据

要求静态入口、局部整数或布尔计算、不可重入互斥锁、创建及等待线程。锁身份和控制流不能依赖共享可变数据，也不模拟中断、计时、异常退出或调度公平性。保留正常路径的锁身份、先后关系、创建位置和等待目标。对象按别名关系编号，固定数组和分配可展开为整数。能影响同步的共享状态不能随意删掉。Java 的对象监视器[允许同一线程重入](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.1)，只有选定路径没有重入时才可这样投影。

### 可复用的模式

[PublishedPatterns.java](../analyzer/src/subjects/java/PublishedPatterns.java) 独立实现 16 个协议模型。部分源程序故意有相同的锁序，考查的是调用、创建和锁身份的不同表达。下表中数字是预期环长，0 表示界内无环。[原版探测记录](results/upstream.tsv)给出 12 个 Java-Deadlocks 模式、JPF DiningPhil 和另外两个排除用例的原始路径、版本与散列。JPF JoinTest 和 jcstress 只核对了固定版本的源码。

| 来源和入口 | 模型及环长 | 保留的关键性质和缩减 |
|---|---|---|
| Java-Deadlocks 的 ClassicDeadlock、ChordSimpleDeadlockExample | `classic` 2、`chord` 2 | 反向双锁。后者持外锁跨调用申请内锁 |
| ArrayOfThreadsAndJoins、ArrayOfThreadsAndLoops | `arrayJoin` 2、`arrayLoop` 2 | 前者先启动再持锁等待。后者用循环启动两个反向取锁的线程，无等待线程结束的操作 |
| [BuildNetwork](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/BuildNetwork/src/deadlockExamples/BuildNetwork.java) | `network(1)` 2 | 新结点分配互异锁号，首尾同一把锁。只建模 n 为 1 或 2，域外不启动。n 为 0 时首尾相同会涉及重入。端点判据见[原论文图 1](https://www.cs.unibo.it/~laneve/papers/ddJB.pdf#page=3) |
| [Philosophers3](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/Philosophers3/src/deadlockExamples/Philosopher.java) | `threeForks` 3 | 第一轮就能成环。上游注释中正反例的实参相同，按实际锁序验证 |
| ThreadCrazyness 的 `m4` | `startInside` 0 | 父线程已持有两锁才创建子线程。单看锁序会误判 |
| UseCases 的 LockJoin、SynchStaticMethod | `lockJoin` 2、`classLock` 2 | 前者持锁创建再等待。后者先创建，主线程按对象 1、类锁、对象 2 申请，子线程按类锁、对象 1 申请 |
| UseCases 的 GuardedLocks、MayNotHappenInParallel | `guard` 0、`serial` 0 | 同一外锁保护或在第二次启动前先等待第一次结束 |
| [BasicDeadlock 的三阶段版本](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/%5BPaperExamples%5D/Bug1/src/BasicDeadlock.java#L167-L232) | `phases(3)` 3 | 四参数 starterRec 启动三个相同工人，不等待它们结束。限制 n 为 2 或 3 |
| JPF [DiningPhil](https://github.com/javapathfinder/jpf-core/blob/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/examples/DiningPhil.java#L35-L60) | `sixForks` 6 | 按默认六席显式展开初始化和启动，保留相邻共享的餐叉 |
| JPF [JoinTest](https://github.com/javapathfinder/jpf-core/blob/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/tests/gov/nasa/jpf/test/vm/threads/JoinTest.java) | `twoWaiters` 0、`joinTwice` 0 | 提取 testMultipleJoins 和 testRedundantJoin 的等待关系，去掉测试框架和异常处理。任意交错下 yield 不新增等待边，保留空体 |
| OpenJDK jcstress [ResourceHierarchy](https://github.com/openjdk/jcstress/blob/1d143cbd430f4cca63a8f0c8c1fad3aabc065421/jcstress-samples/src/main/java/org/openjdk/jcstress/samples/problems/classic/Classic_01_DiningPhilosophers.java#L68-L98) | `hierarchy` 0 | 三个角色均按从小到大的编号拿锁，包括 0 再 2。只取这一种解法 |

[ProtocolModels.java](../analyzer/src/subjects/java/ProtocolModels.java) 还包含 5 个取自 [SEI CERT LCK07-J](https://cmu-sei.github.io/secure-coding-standards/sei-cert-oracle-coding-standard-for-java/rules/locking-lck/lck07-j/) 的教学模型。固定两个账户相互转账，比较按方向、按编号、只用一把全局锁。再用固定且不变的三个请求比较递归时顺序相反与一致的情况。只建模同步协议。

另列 7 个参数变体，改变网络端点或链长、工人数，以及在 [BasicDeadlock.gee](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/%5BPaperExamples%5D/Bug1/src/BasicDeadlock.java#L65-L109) 的 `adjacent` 模型中持独立锁启动两个子线程，使用 `n` 与 `n-1` 决定锁序。24 个自建对照覆盖提前解锁、缺一席、句柄转交、共享输入必须一致和分片锁别名等。上述缩减会改变代码规模、循环消耗或调用层次，所有界限和结论均针对入库的模型。

### 不直接纳入正确率统计的候选

- Java-Deadlocks 的 Reentrance 依赖可重入监视器，JoinSelf 依赖当前线程身份。直接改为同号锁或伪造句柄会改变语义。
- [JaConTeBe 论文表 III](https://mir.cs.uiuc.edu/~marinov/publications/LinETAL15JaConTeBe.pdf#page=5) 的 47 个真实并发缺陷中有 25 个死锁，分为 16 个资源死锁和 9 个通信死锁。前一类可以继续筛选。分类本身不足以证明实例满足本项目的静态调用、数据和锁约束。
- [VeriFIT](https://www.fit.vut.cz/research/group/verifit/public/benchmarks/) 的 [Dining Philosophers](https://www.fit.vut.cz/research/group/verifit/public/benchmarks/experiments/diningphil.tar.gz) 用共享状态和等待通知管理餐叉，无法只保留四个原语。jcstress 的限流和共享状态方案也不在本次范围内。

## 如何独立核验

[目录](catalog.tsv) 每行是一个协议和输入分区。`*` 表示参数不影响协议，数字表示固定参数。`/` 分开主线程与按创建顺序编号的角色，`Cn` 启动角色 n，`Jn` 等待它，`+k` 和 `-k` 申请与释放锁 k，`.` 是空体。每个脚本末尾隐含线程退出。

[ScheduleOracle](../analyzer/src/test/java/deadlock/bench/ScheduleOracle.java) 独立于 Tai-e、事件图、求解器和内置重放。它对各线程的程序计数器及锁持有者做广度优先搜索，区分尚未出生、可执行和已退出。每个前缀都检查等待图，有环立即返回，无环必须搜尽。退出不释放锁，单纯永久阻塞并不构成环。它还按原脚本逐步核验分析器给出的阳性调度及环。

[CatalogTest](../analyzer/src/test/java/deadlock/bench/CatalogTest.java) 对正负例都核验局部事件、线程退出和循环计数，另对 6 个入口检查符号解与所有代表输入分区的并集一致。[GeneratedSchedulesTest](../analyzer/src/test/java/deadlock/bench/GeneratedSchedulesTest.java) 从有限脚本生成 Java，按锁号首次出现顺序消除纯重命名重复，系统变化创建与等待的间隙、嵌套创建、非栈式释放、三四线程环和分支等。有分支的程序还分别固定 `x=0` 和 `x=1` 复核。`verified=true` 表示判定一致且存在见证时通过独立重放。

[GlobalBudgetTest](../analyzer/src/test/java/deadlock/bench/GlobalBudgetTest.java) 另用可手算的最小开销测试全局预算。成功等待已经结束的线程也要计入它消耗的迭代，环外线程可以保持未调度。

## 循环预算专项

```powershell
.\gradlew.bat :analyzer:loopBenchmark -PloopMode=none
.\gradlew.bat :analyzer:loopBenchmark -PloopMode=all
.\gradlew.bat :analyzer:loopBenchmark -PloopMode=all -PmarkLoops=true
python benchmarks/summarize.py
```

[LoopBenchmark.java](loops/LoopBenchmark.java) 组合 371 个循环模板、10 个输入（−3 到 6）、7 档总预算（0 到 6）。每次都比较两种事件展开，即事先固定输入，以及将输入代入保留符号的事件图。选项 `none` 仅比较轨迹，省略选项时还对预算 4 的全部输入调用求解器，`all` 对每个点进行固定输入求解。完整模式需数万次求解，可单独运行。结果在 `analyzer/build/benchmarks/loops-{raw,marked}-{none,default,all}/`。

参考程序由生成器在已知的体入口记录计数，用普通 JVM 实际执行。被分析程序不含参考标记。对参考记录在第一次超界前截断，保留最后一次合法入体后的条件求值，顺序比较计数、锁号、申请、释放、截断和退出。参考程序只记录锁调用，随后以不可重入语义判断是否发生重复申请。末尾的同锁二次申请是可达性探针。它测的是控制流和计数，多线程交错另由调度实验覆盖。

### 有源码时如何消除歧义

只拿到字节码时，短路 `do-while` 和嵌套 `do-while` 可共享相同的回边，直接 `break` 的循环还可能完全没有回边。建议从源码制备分析输入，尤其当判定依赖某个准确的预算阈值时。

```powershell
$out = 'build/marked-example'
java benchmarks/loops/MarkLoops.java $out analyzer/src/subjects/java/Demo.java analyzer/src/subjects/java/Scenarios.java
& $cli analyze $out '<Scenarios: void combined(int)>' --input 0=2 --max-iterations 4
& $cli analyze $out '<Scenarios: void combined(int)>' --input 0=2 --max-iterations 5
```

使用空目录或新目录，传入同一程序的所有 Java 源文件。[MarkLoops](loops/MarkLoops.java) 通过 JDK 编译器的语法树定位循环体，在内存中插入 `deadlock.markers.LoopBody.enter()`，保持原文件及行号。分析器仅将该保留签名的静态原生调用解释为内部计数事件，方法内有显式标记时禁用重复推断。不要手写标记、部分插入或在源码中遮蔽 `deadlock` 包名。它不扩展其他语义，例如数组和迭代器仍不支持。

## 复查原版兼容性

首次运行前用 Git 获取两个项目的对象（不检出源文件也可以）。[probe.py](probe.py) 固定了版本和路径。它逐项从 Git 读取并单独编译，禁用注解处理器，不运行上游的构建脚本和应用程序。两个同名类也不会彼此覆盖。

```powershell
git clone --no-checkout https://github.com/abelunibo/Java-Deadlocks.git build/java-deadlocks
git clone --no-checkout https://github.com/javapathfinder/jpf-core.git build/jpf-core
.\gradlew.bat :analyzer:installDist
python benchmarks/probe.py --jd build/java-deadlocks --jpf build/jpf-core
```

输出为 `analyzer/build/benchmarks/upstream.tsv`。`original` 为上游源码，`no-args` 只删除未使用的 `main` 参数。还可用 `--dist` 指定另一份安装目录、`--out` 指定输出文件。仓库中的 [upstream.tsv](results/upstream.tsv) 是引入普通 Java 前端之前的历史记录。使用当前版本会得到新的判定。只做常规回归、调度和循环测试时无需 Python。汇总或复查上游使用 Python 3.9+ 标准库。
