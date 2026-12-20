# SAproject · Java 有界死锁分析

[演讲准备与现场演示](docs/talk/README.md) · [两版架构](docs/talk/architecture.md) · [实验结果与适用范围](docs/talk/experiments.md)

这是一个与 `sa-labs` 作业使用同一套入口的 Tai-e 全程序分析。给定普通 Java 源码或类文件，SMT 搜索**一组入口参数和一段线程调度**，使至少一组线程形成循环等待。共享版还搜索由等待通知引起的全局阻塞。目标程序不需要引入项目的类或标记函数，分析时不会启动目标程序。

| Java 分析 | Tai-e | 单文件命令 | 适用场景 |
|---|---|---|---|
| 轻量版（默认） | `-a deadlock` | `analyze` | 允许共享读写，按输入路径分区域求解。跨线程传值不影响控制流和同步时可直接使用 |
| 共享版 | `-a deadlock-shared` | `analyze --shared` | 共享字段、数组元素或对象引用影响分支、取锁或动态调用时，联合求解输入、跨线程读写和调度 |

## 用 Tai-e 分析普通 Java 程序

使用 x64 或 ARM64 的 JDK 17，在仓库根目录运行以下 PowerShell 命令。首次构建需联网下载 Gradle、插件和 Maven 依赖。Linux 和 macOS 将 `.\gradlew.bat` 换成 `./gradlew`。

运行 `.\gradlew.bat demo` 分析 [SymbolicOrder.java](analyzer/src/test/pku/SymbolicOrder.java)，报告写到 `analyzer/build/demo.txt`。也可以按课程格式指定类。

```powershell
.\gradlew.bat run --args="-cp analyzer/src/test/pku --input-classes SymbolicOrder -a deadlock --output build/result.txt"
```

该类的入口是 `public static void main(int x, int y)`。第一个线程在 `x + y == 42` 时按 A、B 的顺序进入两层 `synchronized`，第二个线程在 `x == 73` 时按 B、A 的顺序加锁。两个线程共享同一组参数。下面是报告节选。

```text
DEADLOCK  <SymbolicOrder: void main(int,int)>
Input: x=73, y=-31  H=0  replay OK
Input values: 73 -31
```

报告还会列出两条线程分别在哪里持锁、下一次申请什么锁以及等待环。这组输入允许死锁发生，实际运行仍取决于线程调度。

### 入口与符号参数

| 源码入口 | Tai-e 选项 | 输入域 |
|---|---|---|
| [SymbolicOrder](analyzer/src/test/pku/SymbolicOrder.java) 的 `static void main(int x, int y)` | `--input-classes SymbolicOrder -a deadlock` | 每个 `int` 独立取 Java 32 位有符号整数，可混用 `boolean`，用 0 或 1 表示 |
| [LabJoin](analyzer/src/test/pku/LabJoin.java) 的 `static void LabJoin(int x, int y, int z)` | `--input-classes LabJoin -a deadlock` | 按 B1 的类同名静态方法约定，整数取闭区间 `[-10000,10000]` |
| [NumericArgs](analyzer/src/test/pku/NumericArgs.java) 的 `main(String[] args)` | `-m NumericArgs -a deadlock=arg-count:2` | 两个十进制整数串，通过 `Integer.parseInt(args[i])` 读入，求得 `17 18` |

标量入口是给分析器调用的静态方法，可返回 `void` 或 `int`。要用 JDK 17 的 `java` 命令启动目标程序，请使用标准 `public static void main(String[] args)`。`--input-classes` 指定一个类时优先选择 B1 同名方法，`-m` 优先选择标准主方法。可用 `-a deadlock=entry:scenario` 指定其他静态方法，重载有歧义时按提示指定完整签名。

对标准主方法，默认从 `args[0]` 等直接常量下标推断所需参数个数。读取 `args.length` 或传递整个数组时也对长度求解。仅长度参与条件时，未读取的参数可补 0。若动态访问了无法推断的槽位，相关路径会报告 `UNKNOWN`，可用 `arg-count:N` 明确个数（0 到 256）。这里仅建模合法十进制整数输入，不覆盖任意字符串、无效格式或解析异常。

### 普通 Java 示例

```powershell
.\gradlew.bat run --args="-cp analyzer/src/test/pku -m LockOrder -a deadlock --output build/lock-order.txt"
.\gradlew.bat run --args="-cp analyzer/src/test/pku -m Ordered -a deadlock --output build/ordered.txt"
```

第一个命令读取 [LockOrder.java](analyzer/src/test/pku/LockOrder.java)。两个普通的 `Thread` 分别以相反顺序进入两层 `synchronized`，报告会列出持锁位置、被阻塞的位置和等待环。第二个命令分析 [Ordered.java](analyzer/src/test/pku/Ordered.java)，两个线程都以同一顺序申请，结果为界内无环。还可以将主类换成 [JoinWhileHolding](analyzer/src/test/pku/JoinWhileHolding.java) 或 [ReentrantPair](analyzer/src/test/pku/ReentrantPair.java)。

`-cp` 指向包目录的根，`-m` 使用完整类名。例如 `src/foo/Main.java` 中的 `package foo;` 对应 `-cp src -m foo.Main`。也可以使用已编译类目录，框架会优先读同名的类文件。多次分析时可以只构建一次，在项目根目录执行下列命令。

```powershell
.\gradlew.bat fatJar
java "-Djava.library.path=analyzer/build/smt-native" -jar analyzer/build/tai-e-deadlock.jar -cp analyzer/src/test/pku -m JoinWhileHolding -a deadlock --output build/join.txt
```

默认报告写入 `result.txt`。以 `-a "deadlock=max-iterations:12;max-threads:24"` 覆盖界限。分析从新进程的初始状态开始。

### 共享字段、数组与动态分派

在 [FlagOrder.java](benchmarks/shared/FlagOrder.java) 中，T1 持有 A，写入 `flag = x + y`，再请求 B。T2 持有 B，只有读到 `flag == 42` 且 `x == 73` 才请求 A。

```powershell
.\gradlew.bat run --args="-cp benchmarks/shared --input-classes FlagOrder -a deadlock-shared --output build/shared-flag.txt"
.\gradlew.bat run --args="-cp benchmarks/shared -m ReadyJoin -a deadlock-shared=arg-count:2 --output build/shared-ready.txt"
.\gradlew.bat run --args="-cp benchmarks/heap -m DispatchSwitch -a deadlock-shared=arg-count:1 --output build/shared-dispatch.txt"
```

第一条命令求得 `73 -31`。报告用 `e编号` 标识实际读写，`from e编号` 给出读取来源，`from initial` 表示初始零值。把写入移到取得 B 之后，如 [FlagAfterLock.java](benchmarks/shared/FlagAfterLock.java)，成环所需的值就不可能及时写入。第二条命令处理标准主方法，求得 `17 18`。参见[更多正反例与差分验证](benchmarks/shared/README.md)。

- 共享版采用**顺序一致性（SC）**。普通和 `volatile` 字段的读写都在同一条时间线上，每次读取最近已完成的同位置写入。普通字段存在数据竞争时，Java 内存模型还可能允许其他结果。界内无环的结论只覆盖 SC。
- 支持静态与实例字段中的 `int/boolean/byte/short/char` 及对象引用。实例字段按对象身份和字段签名区分。被线程捕获的局部数组、实例数组和静态数组都按数组对象粉碎，必要时精化具体下标。支持一维基本类型数组和引用数组。
- 第三条命令分析 [DispatchSwitch](benchmarks/heap/DispatchSwitch.java)。当输入为 `42` 时，一个线程把共享接口字段换成反向取锁的实现。另一个线程读取对象编号后调用对应实现，形成两线程环。报告用 `object #N` 和 `null` 表示引用值。见[共享堆正反例](benchmarks/heap/README.md)。
- 当一个引用可能读到多个对象时，按候选身份分别展开，SMT 联合决定读取来源与实际调用。支持受保护的引用替换、引用比较、`instanceof` 和可解析的虚方法与接口调用。候选过多、无法建模的库调用、可达空引用解引用等仍可能产生 `UNKNOWN`。不覆盖可变的 `long/float/double` 共享状态、反射或任意 JDK 内部堆。
- 在一个求解器会话中合并相容分支，切掉与同步、截断及循环计数无关的读写，联合求解剩余事件。重放时从初始状态逐次计算读值，逐步检查线程、锁和等待环。内部读值不会被当成命令行参数。共享版没有轻量版的 1024 个探索种子的限制，仍受展开资源、用户界限和超时限制。

### 共享版的等待与通知

```powershell
.\gradlew.bat run --args="-cp benchmarks/wait -m MesaRetry -a deadlock-shared=arg-count:1 --output build/mesa.txt"
```

[MesaRetry](benchmarks/wait/MesaRetry.java) 的触发输入是 `73`。通知者写入资源数量 1，执行 `notify()`，又在离开临界区前将数量减到 0。等待者重新取得锁后读到 0，再次等待。通知者已退出，因此报告 `GLOBAL_BLOCKED`。换成 [MesaRestored](benchmarks/wait/MesaRestored.java)，资源会得到补充。

这是 [Mesa 式监视器](https://bwlampson.site/23-ProcessesInMesa/WebPage.html)的典型行为。真实通知发出后，第三个线程也可能先拿到锁、取走资源。因此 `while (!ready) gate.wait()` 每次醒来都要重新检查条件。[Java 规范允许的虚假唤醒](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.1)是另一条路径，等待者没有收到通知也能醒来。当前共享版覆盖前者，排除后者。

- 支持持有同一对象监视器时调用 `wait()`、`wait(0L)`、`wait(0L, 0)`、`notify()`、`notifyAll()`。等待时放开这把锁的全部重入层，保留外层其他锁。收到通知后还得重新竞争监视器。报告会列出通知选择了哪些等待事件。
- 假定没有中断和虚假唤醒。正超时等待、未持锁调用和 `java.util.concurrent.locks.Condition` 等尚未建模，可达时可能导致 `UNKNOWN`。轻量版保留原有行为。
- 共享版识别出的纯条件等待循环单独自适应展开，直到找到见证或排除更深重试。带写入或其他业务操作的循环继续消耗普通迭代预算。见[论文调研和编码设计](benchmarks/wait/DESIGN.md)、[16 组程序](benchmarks/wait/README.md)与[外部实测](benchmarks/wait/EXTERNAL.md)。

### 轻量版支持范围

轻量版跟踪字段和数组的读值来源。只写共享数据、将读值用于普通计算或记录统计量，通常可以继续分析。例如在 `synchronized` 转账方法内先做 `balance -= amount` 再调用对方的同步方法，只要余额没有影响控制流或加锁，仍能找到反向转账造成的等待环。赋值右侧的调用、加锁和异常检查仍会执行。

每个线程从 `start()` 时的快照出发，能使用自己的更新。若另一线程的写入可能改变某次读取，并且该值用于分支、循环、锁对象、线程目标、下标、除数或其他可能改变执行的操作，则在**使用点**截断。此时也会尝试寻找相关写入发生前就能形成的死锁。若截断可达且未找到有效死锁，返回 `UNKNOWN`。共享字段、数组或引用参与这种决策时可改用 `--shared`。

- 所有线程共享一组符号参数，支持 32 位整数运算、溢出、移位、条件分支、`switch` 和有界循环。轻量版[按线程缓存并合并局部路径](benchmarks/paths/README.md)。可选启动、嵌套启动和新分配的对象按创建位置、调用与循环上下文区分。启动后的字段和数组写入也能参与合并，只有能影响决策的干扰才触发条件截断。重放从入口重新计算具体对象和线程编号。检查 1024 个种子后若仍有未覆盖输入，或求解超时，未找到死锁时报告 `UNKNOWN`。
- 支持对象、实例方法、构造器、一维数组的符号长度和下标、线程私有数据、共享字段和线程启动前的简单类初始化。支持 `Thread` 子类、匿名类、`Runnable`、常见 Lambda 与方法引用、`start`、直接调用 `run`、`currentThread` 和无限期 `join`。
- `synchronized` 代码块、实例同步方法、静态同步方法及默认构造的 `ReentrantLock.lock/unlock` 均按可重入语义建模。一个对象的内置监视器和它作为显式锁时的状态各自独立。
- 假设无异步中断、无外部取消、常规控制台输出正常结束，有限 `sleep` 不引入等待边。只分析受支持的正常路径。可能抛出的未建模操作、并发类初始化、等待通知、定时等待、显式使用线程对象监视器、线程池和未知库调用等会截断对应路径。超出普通指令展开资源限额也报告覆盖缺口。
- 找到候选后，将求出的参数代回 Tai-e IR，重新展开各线程，再独立重放事件，检查锁所有权、线程生命周期、预算和环。更多细节见[架构设计](架构.md)和[原版 Java 基准](benchmarks/JAVA.md)。

### 单文件和编译目录

安装后的命令也可以直接接受一个独立源文件，自动定位唯一的主类。单文件编译禁用注解处理，不解析相邻源码。多文件项目可先用 `javac -g --release 17` 编译。

```powershell
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze analyzer/src/test/pku/SymbolicOrder.java --input 0=73
& $cli analyze analyzer/src/test/pku/SymbolicOrder.java --input '0=73,1=-30'
& $cli analyze analyzer/src/test/pku/ReentrantPair.java
& $cli analyze benchmarks/shared/FlagOrder.java --shared --input 0=73
& $cli analyze benchmarks/shared/ArrayOverwrite.java --shared
& $cli analyze benchmarks/wait/MesaRetry.java --shared
& $cli analyze benchmarks/wait/ReacquireCycle.java --shared
javac -g --release 17 -d build/classes analyzer/src/test/pku/LockOrder.java
& $cli analyze build/classes LockOrder
```

独立命令的 `--input` 按从 0 开始的下标固定部分或全部参数。上面第一条分析只给出 `x`，求解器补出 `y=-31`。第二条将 `y` 固定为 `-30`，结果为 `NO_DEADLOCK_WITHIN_BOUNDS`。

### 分析选项

| 选项 | 默认值 | 含义 |
|---|---|---|
| `--shared` | 关闭 | 使用顺序一致性的全局共享变量分析，支持其余全部选项 |
| `--input` | 所有入口参数均为符号值 | 按下标固定部分输入，例如 `--input 0=1,1=-2`。下标从 0 开始，布尔值用 0 或 1 |
| `--arg-count` | -1 | 自动推断标准主方法的参数个数，显式指定时取 0 到 256 |
| `--max-call-depth` | 4 | 每个线程的根帧为 0，普通调用返回后恢复深度 |
| `--max-iterations` | 7 | 所有线程和调用在已完成前缀中进入普通循环体的总次数。共享版识别出的纯等待循环独立计数 |
| `--max-thread-depth` | 3 | 主线程深度为 0 |
| `--max-threads` | 16 | 含主线程，可调至 32。轻量版按同一输入下的创建轨迹计数，共享版按同一前缀实际启动的线程计数 |
| `--timeout-ms` | 30000 | 单次分析的总时限，单位毫秒。0 使用默认值，负数报错 |

### 调整分析时限

轻量版和共享版默认都限时 **30 秒**。下面两条命令都将时限调为 5 秒。第一条使用已安装的命令，第二条使用课程式入口。

```powershell
& .\analyzer\build\install\analyzer\bin\analyzer.bat analyze benchmarks/wait/MesaRetry.java --shared --timeout-ms 5000
.\gradlew.bat run --args="-cp benchmarks/wait -m MesaRetry -a deadlock-shared=arg-count:1;timeout-ms:5000 --output build/mesa.txt"
```

轻量版去掉第一条的 `--shared`，或将第二条的 `deadlock-shared` 改成 `deadlock`。直接在 PowerShell 里传入含分号的分析配置时，给整个配置加引号，例如 `-a 'deadlock-shared=arg-count:1;timeout-ms:5000'`。

从项目命令行入口开始计时，覆盖工作 JVM 启动、编译目标源码、加载 Tai-e、展开、全部 SMT 查询、重放和生成报告。不同路径或循环加深共用同一时限。到期时终止工作进程并输出 `UNKNOWN` 和超时原因，课程式入口也会覆盖 `--output` 指定的报告。Gradle 构建、启动外层 JVM 及最后的进程回收和报告写出有额外耗时。这个选项只限制分析工具的运行时间，目标程序的定时 `wait` 仍不在模型内。

独立命令、项目的 `gradlew run` 和打包的 `tai-e-deadlock.jar` 都使用[进程级时限](analyzer/src/main/java/deadlock/CommandDeadline.java)。直接嵌入 `Analyzer` 或绕过项目启动器调用框架原始 `pascal.taie.Main` 时只能协作式取消，无法强制终止卡在原生库中的代码。需要硬时限时应使用项目命令行入口。

### 结果解释

- **`DEADLOCK`**　存在通过重放验证的事件前缀和等待环。仅需一组可行调度。
- **`GLOBAL_BLOCKED`**　共享版发现所有尚存线程都已阻塞，且至少一个仍在等待通知。报告给出通过重放的全部阻塞位置，可能没有等待环。
- **`NO_DEADLOCK_WITHIN_BOUNDS`**　在给定输入约束、展开界限和支持的语义内查完，未发现所查的环或全局阻塞。不能据此推断无界安全、无饥饿或所有等待都会返回。
- **`UNKNOWN`**　没有可重放的见证，且仍有可达的未支持行为、潜在线程生成缺口、无效释放或句柄、超时等问题。原因见 `Reason`。

`Potential CUT` 列出静态展开的截断位置和路径条件。它可能位于未选中的分支。超出调用、循环或线程深度的边不能继续执行；生成名额造成的可达遗漏会影响否定结论。

## 基准与验证

在同一 JVM 内连续调用 `Analyzer.analyze` 或 `Analyzer.analyzeShared` 时，可将调用循环放入 `try (var batch = deadlock.smt.SolverBatch.open()) { ... }`。原生 Java 基准已采用这种方式。每次分析仍独立创建求解器、断言和超时计时器。批处理只在当前线程短期复用 Z3 公式上下文，退出时释放。单独运行命令无需设置。

[原生 Java 基准](benchmarks/README.md)包含手写正反例、从 JaConTeBe 提取的锁协议、自动生成的线程交错和循环边界实验。全部使用 Java 的线程和锁。可以先尝试[同一对象重入后持锁等待](benchmarks/java/CounterReentry.java)及其[解锁后再等待的对照](benchmarks/java/CounterRelease.java)。

```powershell
.\gradlew.bat check
.\gradlew.bat :analyzer:benchmark
.\gradlew.bat :analyzer:sharedBenchmark :analyzer:sharedRegression
.\gradlew.bat :analyzer:loopBenchmark
python -B benchmarks/summarize.py --loops raw
```

生成的独立 Java 源码和逐项结果在 `analyzer/build/benchmarks/java/`。调度结果与独立交错穷举器比较。另有 [JPF 差分实验](benchmarks/jpf/README.md)、[上游 Java 源码记录](benchmarks/JAVA.md)和 [JaConTeBe 适配结果](benchmarks/jacontebe/README.md)。循环任务比较 JVM 参考轨迹和静态展开，可用 `-PmarkLoops=true` 检查字节码无法恢复的循环边界。

`sharedBenchmark` 运行全局标量与数组的独立对照，`sharedRegression` 用共享版复测原生 Java 基准。逐项结果分别位于 `analyzer/build/benchmarks/shared/` 和 `analyzer/build/benchmarks/shared-regression/`。

早期的 [Sync 模型和命令](benchmarks/LEGACY.md)保留在独立的归档任务中。它假设锁不可重入，结论仅适用于该模型。

## 代码组织

| 位置 | 职责 |
|---|---|
| [DeadlockAnalysis](analyzer/src/main/java/pku/DeadlockAnalysis.java) 与 [deadlock.yml](analyzer/src/main/deadlock.yml) | 注册课程式分析，从当前 World 读取主方法，返回结果并输出报告 |
| [JavaParameters](analyzer/src/main/java/deadlock/frontend/taie/JavaParameters.java) 和 [JavaDecisions](analyzer/src/main/java/deadlock/frontend/taie/JavaDecisions.java) | 建立入口符号变量和取值域，收集所有线程共享的路径约束 |
| [JavaExpansion](analyzer/src/main/java/deadlock/frontend/taie/JavaExpansion.java) 和 [JavaReplay](analyzer/src/main/java/deadlock/replay/JavaReplay.java) | 普通 Java 对象、线程、监视器和事件重放 |
| [LightMemory](analyzer/src/main/java/deadlock/frontend/taie/LightMemory.java) | 轻量版启动快照、读值依赖与跨线程写入检查 |
| [SharedExpansion](analyzer/src/main/java/deadlock/frontend/taie/SharedExpansion.java) 和 [SharedGraph](analyzer/src/main/java/deadlock/model/SharedGraph.java) | 按线程展开带条件的 Java 事件、合并分支、跨线程切片 |
| [SharedMemory](analyzer/src/main/java/deadlock/smt/SharedMemory.java) 和 [SharedReplay](analyzer/src/main/java/deadlock/replay/SharedReplay.java) | 编码最近写入与数组别名，独立重建共享内存与读值来源 |
| [WaitSetEncoding](analyzer/src/main/java/deadlock/smt/WaitSetEncoding.java) 和 [PrefixEncoding](analyzer/src/main/java/deadlock/smt/PrefixEncoding.java) | 等待集、通知选择、锁区间、局部环和全局阻塞 |
| [Main](analyzer/src/main/java/deadlock/Main.java) 与 [Analyzer](analyzer/src/main/java/deadlock/Analyzer.java) | 命令行、分析流程与结果分类 |
| [frontend.taie](analyzer/src/main/java/deadlock/frontend/taie/) | 构建 World、提取正常 CFG、识别原语与循环体入口，转换为独立指令 |
| [DeadlockWorldBuilder](analyzer/src/main/java/pascal/taie/frontend/java/DeadlockWorldBuilder.java) | 独立命令分析编译目录时按需读取当前 JDK 的类信息，课程式 `-a` 入口沿用 Tai-e 的完整 World |
| [model](analyzer/src/main/java/deadlock/model/) | 程序、符号表达式、事件、线程实例、界限和候选见证 |
| [expand](analyzer/src/main/java/deadlock/expand/) 与 [symbolic](analyzer/src/main/java/deadlock/symbolic/) | 局部变量活性、有界展开、分支合并和线程实例化 |
| [smt](analyzer/src/main/java/deadlock/smt/) | JavaSMT 和 Z3 编码连续前缀、持锁区间及循环等待，解码候选见证 |
| [replay](analyzer/src/main/java/deadlock/replay/) 与 [report](analyzer/src/main/java/deadlock/report/) | 具体解释程序、逐事件核验并打印证据 |
| [subjects](analyzer/src/subjects/java/) 与 [test](analyzer/src/test/java/deadlock/) | 独立编译的分析输入、手写图、端到端回归和小规模交错穷举对照 |
| [third_party/Tai-e](third_party/README.md) | 固定的课程版源码，保留上游构建方式和许可证 |
| [examples](examples/) 和调研资料 | 早期项目探针，独立于检测器 |

根目录脚本复用课程版 Gradle Wrapper。[构建脚本](analyzer/build.gradle.kts) 调用框架的 `fatJar` 并准备当前平台的 Z3 原生库，无需同级课程仓库。运行 `.\gradlew.bat build` 可在 `analyzer/build/distributions/` 生成当前平台的发布包。测试报告位于 `analyzer/build/reports/tests/test/index.html`。
