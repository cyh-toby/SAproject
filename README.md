# SAproject · Java 有界死锁分析

给定 Java 17 字节码和一个静态入口，分析器寻找一组输入和一段可执行的调度，使至少一组线程形成循环等待。它支持不可重入锁、创建线程和 `join` 的混合等待环。其他线程仍可运行。判定语义和验收用例见[架构设计](架构.md)。

## 运行示例

使用 x64 或 ARM64 的 JDK 17，在仓库根目录运行以下 PowerShell 命令。首次构建需联网下载 Gradle、插件和 Maven 依赖。Linux 和 macOS 将 `.\gradlew.bat` 换成 `./gradlew`。

```powershell
.\gradlew.bat check demo
```

`check` 运行测试，`demo` 单独编译 [Demo.java](analyzer/src/subjects/java/Demo.java)，随后分析 `<Demo: void main(int)>`。这是普通静态方法，Tai-e 的 `main class was not given` 提示不影响加载。下面是一次运行的输出节选。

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
| `--max-call-depth` | 4 | 每个线程的根帧为 0，普通调用返回后恢复深度 |
| `--max-iterations` | 4 | 所有线程和调用在已完成前缀中进入循环体的总次数 |
| `--max-thread-depth` | 3 | 主线程深度为 0 |
| `--max-threads` | 16 | 含主线程在内的潜在线程实例数，可调至 32 |
| `--timeout-ms` | 30000 | 每次求解器会话的毫秒限时，0 关闭。加载类、展开及启动原生库的时间另计 |

### 结果解释

- **`DEADLOCK`**　存在经独立具体解释器重放验证的输入、事件前缀和等待环。仅需一组可行调度。
- **`NO_DEADLOCK_WITHIN_BOUNDS`**　在给定输入约束、展开界限和支持的语义内查完且无环。不能据此推断无界安全。
- **`UNKNOWN`**　没有可重放的见证，且仍有可达的未支持行为、潜在线程生成缺口、无效释放或句柄、超时等问题。原因见 `Reason`。

`Potential CUT` 列出静态展开的截断位置和路径条件。它可能位于未选中的分支。超出调用、循环或线程深度的边不能继续执行；生成名额造成的可达遗漏会影响否定结论。

## 分析自己的程序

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
