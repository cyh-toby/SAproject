# 轻量版如何避免逐一检查线程路径组合

[IndependentPaths.java](IndependentPaths.java) 的两个线程读取独立的入口整数。每个整数的低两组四位分别映射到 0 至 9，各有 10 种路径。两个结果相等时按 A、B 的顺序进入监视器，否则直接结束。每个线程有 100 条路径，合起来有 10,000 种可行组合。**两线程始终遵循同一锁序，手工可判无环。** 这个程序专门测路径数量增长时的表现。

## 同一份字节码下的对照

用 [6ec10b4](https://github.com/cyh-toby/SAproject/commit/6ec10b4) 的轻量版作为基线。小规模版本只保留 `digit` 的 0、1、2 三个 case，其他值返回 3。结果列出三次串行测量的中位数。大规模旧版只测一次，达到默认时限，未取得内部计时。[逐次数据](timings.tsv)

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
