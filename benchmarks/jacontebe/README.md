# JaConTeBe 资源死锁

本目录分开记录上游驱动的兼容性和自建 Java 对照程序的判定结果。自建程序只保留涉及循环等待的调用和锁，全部使用普通的 `Thread`、`synchronized` 和方法调用，入口是 `static void main(int, int)`。分析时无需下载第三方项目。

## 四组正反对照

根据 [JaConTeBe 测试驱动及其线程转储](https://github.com/ChopinLi-cp/JaConTeBe_TSVD/tree/f21807d0b075d37ba6b4bbd3800d2578f01550e8/jacontebe) 和对应的问题记录，重新编写了 [8 个单文件程序](java/)。表中版本取自该镜像的测试驱动。每组首个程序均可产生两线程环，带 `Safe` 后缀的程序仅改变锁的使用方式，所有输入下均应无环。这些对照是本项目设计的实验，不代表上游的完整修复补丁。

| 案例与版本 | 成环所需的条件与锁序 | 对照改动 |
|---|---|---|
| [DBCP-65](https://issues.apache.org/jira/browse/DBCP-65) · DBCP 1.2 | [借用和淘汰](java/Dbcp65Eviction.java) 通过下标最低位从两个连接中选出同一个。前者持连接锁申请池锁，后者持池锁，经语句回调申请连接锁 | [在池锁内确定候选，释放后再回调](java/Dbcp65EvictionSafe.java) |
| [DBCP-270](https://issues.apache.org/jira/browse/DBCP-270) · DBCP 1.2 | [空闲检查与校验查询](java/Dbcp270Validation.java) 两个标志均为 1。关闭连接时持连接锁申请池锁，校验时持池锁，在登记语句时申请连接锁 | [登记操作改用单独的跟踪锁](java/Dbcp270ValidationSafe.java) |
| [DERBY-5560](https://issues.apache.org/jira/browse/DERBY-5560) · Derby 10.5.1.1 | [逻辑连接](java/Derby5560Close.java) 未关闭且无挂起事务时，关闭过程会申请池连接锁。另一线程持池连接锁并重入父类的同步方法，再申请逻辑连接锁 | [在逻辑连接锁内判断能否回收，释放后再回收](java/Derby5560CloseSafe.java) |
| [LOG4J-41214](https://issues.apache.org/bugzilla/show_bug.cgi?id=41214#c35) · Log4j 1.2.13 | [两个日志器](java/Log4j41214Callback.java) 共用输出对象。子日志器持输出锁格式化消息时，`toString()` 回调根日志器。另一线程持根日志器锁请求输出锁。级别和阈值限定为 0 至 3，消息级别需达到阈值，且阈值至多为 1 | [在获取输出锁之前格式化消息](java/Log4j41214CallbackSafe.java) |

上述程序把请求编号、状态标志和日志级别作为符号输入。省略了真实数据库、连接池内容变更、日志 I/O、计时、插桩、模拟库和测试框架。每个问题只提取能构成环的两个线程。日志案例只保留格式化回调，未模拟异常流。

运行 `.\gradlew.bat :analyzer:benchmark` 会按 [cases.tsv](cases.tsv) 检查 8 个符号入口的判定和环长，再按 [fixed.tsv](fixed.tsv) 做 16 次定值检查。每组用一对触发输入和两对无环输入测试原锁序，再将触发输入代入 `Safe` 对照。

默认界限下，24 次查询均符合手工给定的标签。其中 8 次找到可重放的两线程环，16 次界内无环。一次符号求解按表中顺序得到 `(0, 0)`、`(1, 1)`、`(0, 0)` 和 `(2, 1)`。部分案例存在多个可行输入。

在仓库根目录可用以下命令比较同一程序的两个输入，以及改变锁作用域后的对照。

```powershell
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
$src = 'benchmarks/jacontebe/java'
& $cli analyze "$src/Dbcp65Eviction.java" --input '0=7,1=13'
& $cli analyze "$src/Dbcp65Eviction.java" --input '0=2,1=3'
& $cli analyze "$src/Dbcp65EvictionSafe.java"
```

第一组输入的两个下标都为 1，可能发生死锁。第二组下标分别为 0 和 1，不会发生循环等待。第三次让两个参数都保持符号化，以检查所有输入。

## 未改动的上游驱动

[Lin 等人的 JaConTeBe 论文](https://doi.org/10.1109/ASE.2015.87) 表 III 将 25 个死锁分为 16 个资源死锁和 9 个通信死锁。本次根据[公开镜像的说明和源码](https://github.com/ChopinLi-cp/JaConTeBe_TSVD/tree/f21807d0b075d37ba6b4bbd3800d2578f01550e8/jacontebe) 选取全部 16 个资源死锁驱动。镜像是 TSVD 使用的副本，未与最初发布的 SIR 压缩包做逐字节比对。

[逐项结果](upstream.tsv) 保留了各驱动的源文件 SHA-256、入口和首个阻断原因。16 个驱动在 JDK 17 上均编译成功。对具备静态入口的 15 个驱动，按空命令行参数和分析器默认界限检查，**15 个均为 `UNKNOWN`**。其中 13 个在 `Reporter.reportStart` 创建 `StringBuilder` 时中断，JDK-6492872 在类初始化时遇到相同操作，GROOVY-4736 在类初始化时调用了 `Class.desiredAssertionStatus()`。DERBY-764 仅提供 JUnit 实例测试，在清单中记作 `NO_MAIN`，未提交给求解器。以上结果未计入自建对照的正确率。

使用 [probe.py](probe.py) 可重测。脚本从指定 Git 提交读取驱动源码和依赖，独立编译，禁用注解处理，仅运行分析器。无需执行上游构建脚本或测试程序。使用 JDK 17 的 `javac -source 8 -target 8` 读取旧版 API，未复原历史 JDK 6/7 的运行时、启动类或字节码插桩。以下命令在仓库根目录运行，输出到 `analyzer/build/benchmarks/jacontebe.tsv`。

```powershell
git clone --no-checkout https://github.com/ChopinLi-cp/JaConTeBe_TSVD.git build/jacontebe
.\gradlew.bat fatJar
python benchmarks/jacontebe/probe.py build/jacontebe
```

数据出处为 Ziyi Lin, Darko Marinov, Hao Zhong, Yuting Chen, Jianjun Zhao, [JaConTeBe: A Benchmark Suite of Real-World Java Concurrency Bugs (T)](https://mir.cs.illinois.edu/marinov/publications/LinETAL15JaConTeBe.pdf), ASE 2015, pp. 178–189。
