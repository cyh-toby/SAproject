# 轻量版如何避免逐一检查线程路径组合

[IndependentPaths.java](IndependentPaths.java) 的两个线程读取独立的入口整数。每个整数的低两组四位分别映射到 0 至 9，各有 10 种路径。两个结果相等时按 A、B 的顺序进入监视器，否则直接结束。每个线程有 100 条路径，合起来有 10,000 种可行组合。**两线程始终遵循同一锁序，手工可判无环。** 这个程序专门测路径数量增长时的表现。

## 可选启动、嵌套线程与堆读写

[ContextGrid.java](ContextGrid.java) 让两个父线程各自分配对象、写入实例字段并用读回的值决定是否启动子线程。每个父线程把两个三位片段分别映射到 0 至 5，因此有 36 个局部选择，共 1,296 种组合。两个父线程写入不同对象。只在两个片段经映射后相等时才启动子线程，所有子线程都遵循同一锁序，期望界内无环。

### 本轮串行复测

[18 条计时](context-timings.tsv)比较 101d6d8 与当前轻量版。每个规模使用相同的字节码，表中时间为三轮中位数。两版默认时限均为 30 秒，超时计入进程清理开销。

| 程序 | 路径组合 | 探索种子，旧 → 新 | 内部分析，旧 → 新 | 端到端，旧 → 新 |
|---|---|---:|---:|---:|
| IndependentPaths（缩小） | 16 × 16 | 17 → 17 | 217.0 → 225.1 ms | 1.352 → 1.321 s |
| IndependentPaths | 100 × 100 | 104 → 105 | 665.5 → 620.3 ms | 1.790 → 1.706 s |
| ContextGrid | 36 × 36 | 超时 → 38 | 超时 → 315.9 ms | 30.160 → 1.403 s |

ContextGrid 的旧版三次都因超时得到 `UNKNOWN`，新版三次均为界内未发现。其余两组的结果均为界内未发现。原有测试的内部耗时有升有降。ContextGrid 专门触发了旧版放弃合并的条件，收益不能外推到其他程序。

### 正确性检查

[ContextPaths.java](ContextPaths.java) 和 [ContextPathTest](../../analyzer/src/test/java/deadlock/ContextPathTest.java) 还用 12 个入口对照关闭缓存的枚举、轻量版和共享版。每个入口包含 1 组全符号、2 组部分固定和 4 组完整输入。下表给出各入口在触发条件可满足时的结论。

| 方法 | 检验内容 | 轻量版 | 共享版 |
|---|---|---|---|
| reorder、joinTarget、nested | 创建顺序改变，可选兄弟线程，子线程捕获值与 join 目标 | 环 | 环 |
| loopSites、interned、explicit | 重复分配、全局对象身份、同对象的显式锁和监视器 | 环 | 环 |
| privateLocks | 不同线程在同一行分配私有锁 | 无环 | 无环 |
| beforeStore | 潜在写入在取锁之后，死锁可阻止写入 | 环 | 环 |
| interfering | 写入可改变另一线程取锁条件 | 未知 | 环 |
| arrayAlias | 相同下标可能发生干扰，但没有反向锁序 | 未知 | 无环 |
| disjointGuards、afterReader | 分支条件互斥，或写入在读取线程退出后 | 无环 | 无环 |

复现新旧版本计时前，先在独立目录从 [101d6d8](https://github.com/cyh-toby/SAproject/commit/101d6d8) 构建旧 JAR。调用 [measure.py](measure.py) 时把该 JAR 的路径作为唯一位置参数，脚本会复用当前版本的原生库。每个规模分别编译一次，旧版与当前版交替串行执行三轮，每次启动独立 JVM。

```powershell
.\gradlew.bat :analyzer:fatJar
python -B benchmarks/paths/measure.py build/context/101d6d8.jar
.\gradlew.bat :analyzer:test --tests deadlock.ContextPathTest --tests deadlock.LocalPathTest
```

## 首次引入路径合并的历史对照

下表比较 [6ec10b4](https://github.com/cyh-toby/SAproject/commit/6ec10b4) 与 101d6d8 的轻量版。小规模版本只保留 `digit` 的 0、1、2 三个 case，其他值返回 3。结果列出三次串行测量的中位数。大规模旧版只测一次，达到默认时限，未取得内部计时。[逐次数据](timings.tsv)

| 局部路径组合 | 版本 | 探索种子 | 内部分析 | 命令总耗时 | 结论 |
|---|---|---:|---:|---:|---|
| 16 × 16 | 旧 | 256 | 1,830.1 ms | 3.219 s | 界内未发现 |
| 16 × 16 | 新 | 17 | 264.5 ms | 1.609 s | 界内未发现 |
| 100 × 100 | 旧 | 未返回 | 未返回 | 30.157 s | UNKNOWN，超时 |
| 100 × 100 | 新 | 104 | 953.5 ms | 2.578 s | 界内未发现 |

种子是用于引导符号执行的一组参数。一个种子可以同时发现多个线程的新路径，已检查的种子数不等于调度查询次数。实际数量依赖求解器选取的模型。上表不能用于估算一般程序的加速比。

## 复现

使用 JDK 17，在项目根目录运行。两版分别打包，使用同一份已编译的目标程序。每次命令启动独立 JVM，预编译目标程序的耗时不计入。

```powershell
.\gradlew.bat :analyzer:fatJar
javac --release 17 -g -d build/paths/classes benchmarks/paths/IndependentPaths.java
java -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -Xmx512m "-Dfile.encoding=UTF-8" "-Djava.library.path=analyzer/build/smt-native" -jar analyzer/build/tai-e-deadlock.jar analyze build/paths/classes IndependentPaths
.\gradlew.bat :analyzer:test --tests deadlock.LocalPathTest
```

[LocalPathTest](../../analyzer/src/test/java/deadlock/LocalPathTest.java) 还检查两个安全种子 `(0,0)`、`(1,1)` 合并后能否找出未直接采样的死锁输入 `(1,0)`。其他对照覆盖互斥条件、分配和创建顺序改变、共享读写、可达语义缺口、主线程启动后的分支、全局循环预算，并与关闭缓存的联合路径枚举进行差分检查。详见[路径求解流程](../../架构.md)。
