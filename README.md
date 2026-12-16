# SAproject · Java 有界死锁分析

给定 Java 字节码和入口方法，目标是在指定界限内寻找一组输入和一段调度，使一组线程因不可重入锁或 `join` 形成循环等待。模型、界限和验收用例见[架构设计](架构.md)。

**当前进度**　已接通课程版 Tai-e、JavaSMT 和 Z3。命令行可以检查单个方法的正常控制流图和调用点。死锁约束、见证重放和最终判定待实现。

## 快速验证

使用 x64 或 ARM64 的 JDK 17，在仓库根目录运行以下命令。首次构建需要下载 Gradle、Gradle 插件和 Maven 依赖。

```powershell
.\gradlew.bat check demo
```

Linux 和 macOS 使用 `./gradlew check demo`。根目录脚本复用课程版 Gradle Wrapper。[构建脚本](analyzer/build.gradle.kts) 调用 Tai-e 的 `fatJar`，同时准备当前平台的 Z3 原生库。仓库已包含[固定版本的完整 Tai-e 源码](third_party/README.md)，无需另行检出课程仓库或手动拷贝 JAR。

- `check` 运行[前端集成测试](analyzer/src/test/java/deadlock/frontend/taie/TaiEFrontendTest.java)和 [Z3 测试](analyzer/src/test/java/deadlock/smt/Z3SmokeTest.java)。后者验证 32 位有符号整数的两条分支条件互斥。
- `demo` 单独编译 [J1 样例](analyzer/src/subjects/java/Demo.java)，读取 `<Demo: void main(int)>` 并打印调用位置。该方法没有标准 JVM 启动签名，Tai-e 的 `main class was not given` 提示不影响按签名加载。

样例输出节选如下。第 2 处创建方法引用，子线程创建发生在随后的 `thread_create` 调用。

```text
<Demo: void main(int)>  |  normal CFG: 9 nodes
  IR 1  line 19  <Sync: void lock_require(int)>
  IR 2  line 20  method reference <Demo: void worker(int)>
  IR 3  line 20  <Sync: int thread_create(Sync$Target,int)>
  IR 4  line 21  <Sync: void thread_join(int)>
  IR 5  line 22  <Sync: void lock_release(int)>
```

运行 `demo` 后，还可以单独检查子线程入口。检查其他程序时，将下方的类目录和完整方法签名换成相应值。建议用 `javac -g --release 17` 编译输入，以便保留源位置。

```powershell
.\gradlew.bat :analyzer:run --args="inspect analyzer/build/classes/java/subjects '<Demo: void worker(int)>'"
```

## 代码放在哪里

自研代码统一放在 [`analyzer/src/main/java/deadlock/`](analyzer/src/main/java/deadlock/)，从 [Main.java](analyzer/src/main/java/deadlock/Main.java) 启动。使用一个 Java 17 模块，按包划分职责。课程框架和实验模板原样保留在 [`third_party/Tai-e/`](third_party/Tai-e/)，升级时可以独立替换。

| 目录 | 用途 |
|---|---|
| `analyzer/src/main/java/deadlock/` | 分析器实现 |
| `analyzer/src/test/java/deadlock/` | 按同名包组织单元测试和集成测试，手写事件图也放在测试端 |
| `analyzer/src/subjects/java/` | 待分析的 Java 输入，单独编译并保留行号，避免与分析器或 JUnit 共用类路径 |
| `examples/`、根目录调研笔记与文献 | 早期选题资料，保留原有运行方式 |

### 包与依赖方向

当前已有 `Main` 和 [`frontend.taie`](analyzer/src/main/java/deadlock/frontend/taie/TaiEFrontend.java) 的检查入口。下表是第一版实现计划，其余包随对应功能加入。

| 包 | 主要类型与职责 |
|---|---|
| `model` | 定义 `Bounds`、`SourceSite`、方法控制流、`ThreadInstance`、`EventGraph`、`Witness`。只使用 Java 类型 |
| `frontend.taie` | 由 `TaiEFrontend` 管理 World，读取 IR、CFG 和源码位置。按完整签名识别原语，将调用实参、返回句柄和方法引用转成模型对象 |
| `expand` | `SyncSlice` 检查影响同步的值和分支，`BoundedExpander` 展开调用、循环和潜在线程实例，记录 `ITER`、`CUT` 和覆盖缺口 |
| `symbolic` | `EventGraphBuilder` 在各线程内传播符号环境，用 Guard 和 ITE 合并分支，保留锁与句柄的来源 |
| `smt` | `SmtEncoder` 将事件图编码为前缀、生命周期、互斥、全局预算和等待环约束，解码候选见证 |
| `replay` | `WitnessChecker` 从方法控制流独立重放具体输入和调度，核实持锁者、join 目标和环上的每条等待边 |
| `report` | 输出判定、界限、截断位置和证据。仅通过重放的见证可报告 `DEADLOCK` |

让 Tai-e 类型留在 `frontend.taie`，JavaSMT 类型留在 `smt`。两端通过 `model` 交换数据，重放器无需读取求解器公式。这样可以先用手写的 L1、L2、J1 事件图验证求解与重放，再用同一组用例检查自动提取的结果。
