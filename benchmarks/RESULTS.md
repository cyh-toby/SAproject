# 归档的 Sync 实验结果

[当前 Java 基准与结果](README.md)使用真实线程和可重入锁。本文保留最初的兼容性和差分实验。加入普通 Java 前端之后，15 个原版入口已经用 Tai-e 直接复测，见[普通 Java 源码结果](JAVA.md)。

## 归档用例复测

2026-12-21 重新运行了 80 项归档测试。58 个具名查询、1,314 个生成入口和 74 个额外固定输入全部符合预期。普通编译与标记循环入口的两组程序各做了 25,970 次求解。前者有 22,610 项与参考结果一致，3,360 项未知，后者全部一致。用 [summarize_legacy.py](summarize_legacy.py) 生成的调度、具名查询和两组循环统计与 [归档表](results/legacy/) 逐项一致。归档数据独立于原生 Java 测试。

## 历史实验设置

最初验证于 2026-12-16 至 17 日在 Windows 上完成，使用 Microsoft OpenJDK 17.0.4.1、课程版 Tai-e、JavaSMT 和 Z3。[筛选依据、来源和运行命令](LEGACY.md)列出了每项缩减。分析器基线为 [aecf7a1](https://github.com/cyh-toby/SAproject/commit/aecf7a1be2ec1ec071ffd9a11e5b4758c7ae6ee0)。常规分析使用调用深度 4、全局循环预算 4、线程深度 3、最多 16 个线程。调度基准每次求解器会话限时 10 秒，循环基准为 5 秒。

**推荐将公开的锁协议和自建对照用于日常回归。有源码且结论依赖精确入体次数时，用 MarkLoops 制备输入。** 这次暴露的判定错误集中在循环边界恢复。仅依靠字节码时，消除已知误判的代价是拒绝判断更多歧义程序。

## 上游兼容性

对 [Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062) 全库、[JPF](https://github.com/javapathfinder/jpf-core/tree/c517709377c52fc91f04544fa8e3c2eaed9b3341) 的 `src/examples` 和 `src/tests`、[jcstress](https://github.com/openjdk/jcstress/tree/1d143cbd430f4cca63a8f0c8c1fad3aabc065421) 的 `jcstress-samples` 检索项目四个原语名。分别检查 247、249、80 个 Java 文件，均无匹配。这个数字只表示接口筛查的文件量。

[原版入口与逐项原因](results/legacy/upstream.tsv)包括 14 个 Java-Deadlocks 入口和 JPF 的 DiningPhil。15 个原版均编译成功，静态分析均返回 `UNKNOWN`。最先遇到的限制分别是入口签名 9 个、异常处理器 4 个、类初始化 2 个。另对其中 13 个只删除未用的 `String[] args`，仍全部为 `UNKNOWN`，首个限制变成对象创建 8 个、异常处理器 3 个、类初始化 1 个和 `Thread.currentThread()` 1 个。未改 `m4()` 和需要读取参数的 DiningPhil。

这些记录不提供原始程序有无死锁的标签。下文统计手工建模后的 `Sync` 程序，不能据此推断对普通 Java 应用或整个上游项目的检出率。

## 调度与别名

| 组别 | 查询数 | 有环 | 界内无环 | 与参考不符 | 未知 |
|---|---:|---:|---:|---:|---:|
| Java-Deadlocks 模型 | 12 | 9 | 3 | 0 | 0 |
| JPF 模型 | 3 | 1 | 2 | 0 | 0 |
| jcstress 模型 | 1 | 0 | 1 | 0 | 0 |
| CERT 教学模型 | 5 | 2 | 3 | 0 | 0 |
| 参数变体 | 7 | 3 | 4 | 0 | 0 |
| 自建对照 | 24 | 3 | 21 | 0 | 0 |
| 上述入口的额外符号查询 | 6 | 4 | 2 | 0 | 0 |
| 生成程序的符号查询 | 1,314 | 589 | 725 | 0 | 0 |
| 生成程序的额外定值查询 | 74 | 25 | 49 | 0 | 0 |

- [具名结果](results/legacy/named.tsv)中的 52 行脚本累计访问 17,679 个状态。6 次额外符号查询复用已单独验证的输入分区。阳性还检查等待环长度、前缀、锁号及输入。例子包括六人就餐的六线程环、相同锁序分阶段的三线程环，以及 `relay(1)` 的 `T0 → T3 → T2 → T1 → T0`。最后一条边等待锁 100，其余三条均等待线程结束。
- [生成程序分组](results/legacy/schedules.tsv)包括 1,186 个系统生成的程序和 128 个固定种子的随机程序。37 个含分支程序各追加两个固定输入。独立搜索共访问 274,552 个状态，按程序及分区分别去重，阳性找到首个环即可停止。求解器给出的 589 个符号阳性见证中，环长 1、2、3、4 的数量分别为 146、373、68、2。同一程序可以有多个可行见证。
- 这两组主要考查交错、锁所有权、句柄传递和分支相关性。测试脚本、参数分区、协议抽取和参考搜索本身仍可能有遗漏。程序数量不等于独立的真实世界缺陷数量。

## 循环边界差分

371 个方法 × 10 个输入 × 7 档预算，共 25,970 个不同的测试点。每种版本对同一批测试点分别求解。正例表示在预算内可到达同一线程第二次申请同一把锁的位置。反例表示在预算内不能形成此环。参照来自独立 JVM 执行记录。下表中未知单列。[逐预算数据](results/legacy/loops.tsv)还区分未知中实际为正例和反例的数量。

| 版本 | 预算 | 真阳性 | 真阴性 | 误报 | 漏报 | 未知 | 完全一致的事件轨迹 |
|---|---|---:|---:|---:|---:|---:|---:|
| 基线 | 4 | 2,791 | 604 | 4 | 21 | 290 | 3,114 |
| 修复后纯字节码 | 4 | 2,726 | 504 | 0 | 0 | 480 | 3,230 |
| 源码标记 | 4 | 3,046 | 664 | 0 | 0 | 0 | 3,710 |
| 基线 | 0 至 6 | 15,053 | 8,521 | 84 | 282 | 2,030 | 22,129 |
| 修复后纯字节码 | 0 至 6 | 14,829 | 7,781 | 0 | 0 | 3,360 | 22,610 |
| 源码标记 | 0 至 6 | 16,539 | 9,431 | 0 | 0 | 0 | 25,970 |

固定展开和符号展开分别比较，两者在本次测试的完全匹配数相同。预算 4 已计入全量。基线有 1,445 个点虽然最终判定碰巧相同，事件轨迹却不同。修复后的纯字节码在 48 个模板上仍无法区分边界。

[逐点转移](results/legacy/transitions.tsv)显示，原有 366 个误判中有 265 个改判正确，101 个改为未知。原来判对的 2,069 个点也转为未知，另有 840 个未知恢复判断。默认预算的 25 个误判中有 18 个改判正确、7 个转为未知。仅报告误判归零会掩盖覆盖损失。

### 最小复查示例

[默认预算误判明细](results/legacy/errors-budget4.tsv)中的 `I` 表示一次入体，`Rk` 和 `Lk` 表示对锁 k 的申请和释放，`CUT` 表示达到预算。测试代码见运行生成的 `input/Loops.java`。

1. `p120(5)` 使用 `while ((i < 2 ? i : i + 1) < x)`，从 0 开始自增，恰好进入四次。旧版将条件中的向前跳转也当作入体，遗漏循环后的自锁。修复后得到锁 4 上的自环。
2. `p352(4)` 使用 `while (true)`，体内先检查 `if (i == x || i >= 6) break` 再自增。跳出前第 5 次入体也应计数。旧版预算 4 误报，修复后字节码版返回未知，标记版确认界内无环。
3. `do ++i; while (i < 2 || i < x);` 和 `do do ++i; while (i < 2); while (i < x);` 的跳转结构可能相同。初值 0、输入 4 时分别耗费 4 和 7 次预算。[回归测试](../analyzer/src/test/java/MarkedLoopTest.java)检查这两个阈值及其前一档。

完成两次全量循环测试和 `:analyzer:installDist` 后，可直接复查前两个例子。

```powershell
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
$raw = 'analyzer/build/benchmarks/loops-raw-all/input/classes'
$marked = 'analyzer/build/benchmarks/loops-marked-all/input/classes'
& $cli analyze $raw '<Loops: void p120(int)>' --input 0=5
& $cli analyze $raw '<Loops: void p352(int)>' --input 0=4
& $cli analyze $marked '<Loops: void p352(int)>' --input 0=4
```

另发现分支合流时旧值丢失导致的 `UNKNOWN`。例如 `int y = 0; if (x > 0) y = (x < 5 ? x : --x) + x++;`，初值 1 时应得到 `x + y == 4`。现在在构建 IR 的内存副本中保存分支值。[StackMergeTest](../analyzer/src/test/java/deadlock/frontend/taie/StackMergeTest.java)覆盖赋值表达式、前后置自增减、布尔值和句柄选择。未改第三方框架或输入类文件。

## 重现实验

使用[运行说明](LEGACY.md)的 `check`、`:analyzer:legacyBenchmark` 和两次 `-PloopMode=all`，再运行 `python benchmarks/summarize_legacy.py`。本次 `check` 有 201 个 JUnit 测试，0 失败、0 跳过，部分测试在内部遍历多组输入。JUnit 数与上表有重叠。汇总脚本会核验测试点集合、JVM 参照一致性、最终判定和轨迹，输出到 `analyzer/build/benchmarks/summary/`。自定义随机数量时需配套 `--extra`。

仅在需要重测历史基线时，另构建旧版安装包，在新版本根目录使用当前的测试驱动和旧版的库。下例使用空的 `build/baseline` 目录，不切换工作分支。

```powershell
New-Item -ItemType Directory -Force build | Out-Null
git archive --format=zip -o build/baseline.zip aecf7a1
Expand-Archive build/baseline.zip build/baseline
.\build\baseline\gradlew.bat -p build/baseline :analyzer:installDist
.\gradlew.bat :analyzer:compileLoopBenchJava
$lib = (Resolve-Path 'build/baseline/analyzer/build/install/analyzer/lib').Path
$driver = (Resolve-Path 'analyzer/build/classes/java/loopBench').Path
java "-Djava.library.path=$lib" -cp "$driver;$lib/*" LoopBenchmark all build/old-loops raw
```

旧版本存在差异，当前驱动写完报告后会以非零状态结束。确认 `summary.txt` 和完整的 `results.tsv` 已生成，再运行 `python benchmarks/summarize_legacy.py --baseline build/old-loops/results.tsv`。测试机上以独立 JVM 分开测量，避免混用版本。基线全量测量后，驱动增加了失败退出检查。另从归档重建基线，确认分析器 JAR 散列相同。用当前驱动的 `default` 模式复测，25,970 组轨迹和 3,710 组默认预算判定与基线首次测量逐项一致。

这些模板专门针对容易出错的边界，多个测试点共享实现，不能当作真实程序的误判率或完备性证明。纯字节码可能已经丢掉源级结构，也无法保证识别出所有歧义。
