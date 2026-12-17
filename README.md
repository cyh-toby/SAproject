# SAproject · Java 有界死锁分析

这是一个与 `sa-labs` 作业使用同一套入口的 Tai-e 全程序分析。给定普通 Java 源码或类文件，SMT 搜索**一组入口参数和一段线程调度**，使至少一组线程形成循环等待。目标程序不需要引入项目的类或标记函数，分析时不会启动目标程序。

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

### 支持范围

- 所有线程共享一组符号参数，支持 32 位整数运算、溢出、移位、条件分支、`switch` 和有界循环。SMT 按路径条件划分输入域，并在各区域内求解参数和调度。若检查 1024 条路径后仍有未覆盖输入或求解超时，未找到死锁时报告 `UNKNOWN`。
- 支持对象、实例方法、构造器、一维数组的符号长度和下标、线程私有数据、发布后只读的字段和线程启动前的简单类初始化。支持 `Thread` 子类、匿名类、`Runnable`、常见 Lambda 与方法引用、`start`、直接调用 `run`、`currentThread` 和无限期 `join`。
- `synchronized` 代码块、实例同步方法、静态同步方法及默认构造的 `ReentrantLock.lock/unlock` 均按可重入语义建模。一个对象的内置监视器和它作为显式锁时的状态各自独立。
- 假设无异步中断、无外部取消、常规控制台输出正常结束，有限 `sleep` 不引入等待边。只分析受支持的正常路径。可能抛出的未建模操作、并发修改共享字段、并发类初始化、等待通知、定时等待、显式使用线程对象监视器、线程池和未知库调用等会截断对应路径。超出普通指令展开资源限额也报告覆盖缺口。
- 找到候选后，将求出的参数代回 Tai-e IR，重新展开各线程，再独立重放事件，检查锁所有权、线程生命周期、预算和环。更多细节见[架构设计](架构.md)和[原版 Java 基准](benchmarks/JAVA.md)。

### 单文件和编译目录

安装后的命令也可以直接接受一个独立源文件，自动定位唯一的主类。单文件编译禁用注解处理，不解析相邻源码。多文件项目可先用 `javac -g --release 17` 编译。

```powershell
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze analyzer/src/test/pku/SymbolicOrder.java --input 0=73
& $cli analyze analyzer/src/test/pku/SymbolicOrder.java --input '0=73,1=-30'
& $cli analyze analyzer/src/test/pku/ReentrantPair.java
javac -g --release 17 -d build/classes analyzer/src/test/pku/LockOrder.java
& $cli analyze build/classes LockOrder
```

独立命令的 `--input` 按从 0 开始的下标固定部分或全部参数。上面第一条分析只给出 `x`，求解器补出 `y=-31`。第二条将 `y` 固定为 `-30`，结果为 `NO_DEADLOCK_WITHIN_BOUNDS`。

## 早期 Sync 模型

保留了早期 `Sync` 模型和符号输入测试，便于构造与 Java 监视器语义不同的不可重入锁实验。运行 `.\gradlew.bat check demoSync` 即可查看。

`check` 运行测试，`demoSync` 单独编译 [Demo.java](analyzer/src/subjects/java/Demo.java)，随后分析 `<Demo: void main(int)>`。这是普通静态方法，Tai-e 的 `main class was not given` 提示不影响加载。下面是一次运行的输出节选。

```text
DEADLOCK  <Demo: void main(int)>
MAX_CALL_DEPTH=4  MAX_TOTAL_LOOP_ITERATIONS=4  MAX_THREAD_DEPTH=3  MAX_THREADS=16
Input: x=1  H=0  replay OK
  -2  T0  REQUIRE(1)  <Demo: void main(int)>:19 ir=1
  -1  T0  CREATE(T1) <Demo: void worker(int)> args=[1]  <Demo: void main(int)>:20 ir=3
   H  T0  JOIN(T1)  <Demo: void main(int)>:21 ir=4  -> T1
   H  T1  REQUIRE(1)  <Demo: void worker(int)>:13 ir=3  -> T0 acquired at <Demo: void main(int)>:19 ir=1
Cycle: T0 --join--> T1 --lock 1--> T0
```

这里 `T0` 拿到锁 1 后创建了 `T1`。当 `x > 0` 时，子线程必须先拿到锁 1 才能结束，父线程又要等子线程结束才会解锁。负序号表示已完成事件，`H` 标记尚未成功的请求。求解器也可能给出其他正整数。

### 命令行

一次构建后可以直接运行脚本。下列命令依次检查字节码、固定输入使 J1 无环、寻找反向锁序死锁，以及触发共享数据的覆盖提示。

```powershell
.\gradlew.bat installDist :analyzer:compileSubjectsJava
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
$classes = 'analyzer\build\classes\java\subjects'

& $cli inspect $classes '<Demo: void main(int)>'
& $cli analyze $classes '<Demo: void main(int)>' --input 0=0
& $cli analyze $classes '<Locks: void l1Opposite(int)>'
& $cli analyze $classes '<Scenarios: void mutable(int)>'
```

也可以直接使用 Gradle。以下例子中，父子线程分别进入循环体 3 次和 2 次。将全局预算从默认的 4 提升到 5，才可见混合等待环。

```powershell
.\gradlew.bat :analyzer:run --args="analyze analyzer/build/classes/java/subjects '<Scenarios: void combined(int)>' --input 0=2 --max-iterations 5"
```

| 选项 | 默认值 | 含义 |
|---|---|---|
| `--input` | 所有入口参数均为符号值 | 按下标固定部分输入，例如 `--input 0=1,1=-2`。下标从 0 开始，布尔值用 0 或 1 |
| `--arg-count` | -1 | 自动推断标准主方法的参数个数，显式指定时取 0 到 256 |
| `--max-call-depth` | 4 | 每个线程的根帧为 0，普通调用返回后恢复深度 |
| `--max-iterations` | 4 | 所有线程和调用在已完成前缀中进入循环体的总次数 |
| `--max-thread-depth` | 3 | 主线程深度为 0 |
| `--max-threads` | 16 | 含主线程在内的潜在线程实例数，可调至 32 |
| `--timeout-ms` | 30000 | 每次求解器会话的毫秒限时，0 关闭。普通 Java 的一次会话覆盖各路径的展开及求解 |

### 结果解释

- **`DEADLOCK`**　存在通过重放验证的事件前缀和等待环。仅需一组可行调度。
- **`NO_DEADLOCK_WITHIN_BOUNDS`**　在给定输入约束、展开界限和支持的语义内查完且无环。不能据此推断无界安全。
- **`UNKNOWN`**　没有可重放的见证，且仍有可达的未支持行为、潜在线程生成缺口、无效释放或句柄、超时等问题。原因见 `Reason`。

`Potential CUT` 列出静态展开的截断位置和路径条件。它可能位于未选中的分支。超出调用、循环或线程深度的边不能继续执行；生成名额造成的可达遗漏会影响否定结论。

## 编写自定义 Sync 模型

1. 参考 [Demo.java](analyzer/src/subjects/java/Demo.java) 声明 `Sync` 及其 `Target` 接口。允许带包名的 `Sync`。四个 `static native` 方法仅用作分析标记，无需编写原生实现。不要直接执行样例。
2. 用 `javac -g --release 17 -encoding UTF-8 -d classes Demo.java` 编译。将所有待分析类置于同一个类目录；保留调试信息有助于定位源码。
3. 运行 `& $cli analyze classes '<Demo: void main(int)>'`。入口和普通被调方法使用静态方法，参数为 `int` 或 `boolean`，返回 `void`、`int` 或 `boolean`。重编译后重新启动命令。

| 原语 | 建模语义 |
|---|---|
| `Sync.lock_require(int)` | 按锁号申请独占、不可重入的锁。同一线程重复申请可自锁 |
| `Sync.lock_release(int)` | 只有当前持有者可释放。不同锁允许非栈式释放 |
| `Sync.thread_create(Sync.Target,int)` | 由静态方法引用或可解析的静态 Lambda 异步启动线程，返回唯一句柄 |
| `Sync.thread_join(int)` | 等待句柄对应的线程结束。句柄可复制、传参和按分支合并，不能伪造 |

普通计算使用 Java 32 位整数语义，包括溢出、移位和有符号除余。循环按字节码中能恢复的自然循环计数。编译器完全消除的源代码循环无法从类文件还原，检测到的歧义或不可约控制流按未支持处理。当前保守处理字段与数组访问、异常处理器、类初始化、动态派发和原生 Java 并发 API。模型没有超时等待、中断或线程结束时的隐式解锁。

## 基准与验证

[基准说明](benchmarks/README.md)和[实测结果](benchmarks/RESULTS.md)区分上游 Java 程序、按同步协议重写的 `Sync` 模型和自建用例。以下任务分别检查调度与循环预算。

```powershell
.\gradlew.bat :analyzer:benchmark
.\gradlew.bat :analyzer:loopBenchmark -PloopMode=none
```

调度任务用独立交错搜索检查公开模式、对照组和生成程序。循环任务用 JVM 记录对照固定输入与符号展开的事件轨迹，改用 `-PloopMode=all` 可逐点求解。数据写入 `analyzer/build/benchmarks/`。

若预算按源码入体次数定义，建议用 [MarkLoops](benchmarks/README.md#有源码时如何消除歧义) 从完整源码另行编译。它可以区分共享回边的嵌套循环，也能保留必定 `break` 的首次入体。默认的纯字节码分析仍有不可恢复的边界。

## 代码组织

| 位置 | 职责 |
|---|---|
| [DeadlockAnalysis](analyzer/src/main/java/pku/DeadlockAnalysis.java) 与 [deadlock.yml](analyzer/src/main/deadlock.yml) | 注册课程式分析，从当前 World 读取主方法，返回结果并输出报告 |
| [JavaParameters](analyzer/src/main/java/deadlock/frontend/taie/JavaParameters.java) 和 [JavaDecisions](analyzer/src/main/java/deadlock/frontend/taie/JavaDecisions.java) | 建立入口符号变量和取值域，收集所有线程共享的路径约束 |
| [JavaExpansion](analyzer/src/main/java/deadlock/frontend/taie/JavaExpansion.java) 和 [JavaReplay](analyzer/src/main/java/deadlock/replay/JavaReplay.java) | 普通 Java 对象、线程、监视器和事件重放 |
| [Main](analyzer/src/main/java/deadlock/Main.java) 与 [Analyzer](analyzer/src/main/java/deadlock/Analyzer.java) | 命令行与分析流程，判定三种结果 |
| [frontend.taie](analyzer/src/main/java/deadlock/frontend/taie/) | 构建 World、提取正常 CFG、识别原语与循环体入口，转换为独立指令 |
| [model](analyzer/src/main/java/deadlock/model/) | 程序、符号表达式、事件、线程实例、界限和候选见证 |
| [expand](analyzer/src/main/java/deadlock/expand/) 与 [symbolic](analyzer/src/main/java/deadlock/symbolic/) | 局部变量活性、有界展开、分支合并和线程实例化 |
| [smt](analyzer/src/main/java/deadlock/smt/) | JavaSMT 和 Z3 编码连续前缀、持锁区间及循环等待，解码候选见证 |
| [replay](analyzer/src/main/java/deadlock/replay/) 与 [report](analyzer/src/main/java/deadlock/report/) | 具体解释程序、逐事件核验并打印证据 |
| [subjects](analyzer/src/subjects/java/) 与 [test](analyzer/src/test/java/deadlock/) | 独立编译的分析输入、手写图、端到端回归和小规模交错穷举对照 |
| [third_party/Tai-e](third_party/README.md) | 固定的课程版源码，保留上游构建方式和许可证 |
| [examples](examples/) 和调研资料 | 早期项目探针，独立于检测器 |

根目录脚本复用课程版 Gradle Wrapper。[构建脚本](analyzer/build.gradle.kts) 调用框架的 `fatJar` 并准备当前平台的 Z3 原生库，无需同级课程仓库。运行 `.\gradlew.bat build` 可在 `analyzer/build/distributions/` 生成当前平台的发布包。测试报告位于 `analyzer/build/reports/tests/test/index.html`。
