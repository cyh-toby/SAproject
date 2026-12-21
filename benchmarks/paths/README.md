# 如何合并线程内的路径

[IndependentPaths.java](IndependentPaths.java) 的两个线程读取独立的入口整数。每个整数的低两组四位分别映射到 0 至 9，各有 10 种路径。两个结果相等时按 A、B 的顺序进入监视器，否则直接结束。每个线程有 100 条路径，合起来有 10,000 种可行组合。**两线程始终遵循同一锁序，手工可判无环。** 这个程序专门测路径数量增长时的表现。

## 可选启动、嵌套线程与堆读写

[ContextGrid.java](ContextGrid.java) 让两个父线程各自分配对象、写入实例字段并用读回的值决定是否启动子线程。每个父线程把两个三位片段分别映射到 0 至 5，因此有 36 个局部选择，共 1,296 种组合。两个父线程写入不同对象。只在两个片段经映射后相等时才启动子线程，所有子线程都遵循同一锁序，期望界内无环。

## 串行测量

分析器在分支汇合处合并相容的状态。两个分支到同一位置时，条件取或，局部变量和私有对象的标量字段按条件选择。两个线程各自完成合并后，求解器再检查两个线程的输入条件、共享读写和同步是否相容。

[逐次计时](../results/paths.tsv)中每个规模使用同一份字节码，独立启动三次 JVM。表中列出时间中位数，单位为毫秒。九次运行均为界内未发现死锁。

| 程序 | 路径组合 | 合并次数 | 事件数 | 内部分析 | 其中 SMT | 端到端 |
|---|---:|---:|---:|---:|---:|---:|
| IndependentPaths | 16 × 16 | 14 | 13 | 168.3 | 135.5 | 1269.337 |
| IndependentPaths | 100 × 100 | 38 | 13 | 184.3 | 150.7 | 1271.859 |
| ContextGrid | 36 × 36 | 20 | 19 | 183.6 | 134.8 | 1304.170 |

## 正确性检查

[ContextPaths.java](ContextPaths.java) 和 [ContextPathTest](../../analyzer/src/test/java/deadlock/ContextPathTest.java) 检查 12 个入口的手工预期、见证输入与线程身份。每个入口包含 1 组全符号、2 组部分固定和 4 组完整输入。下表给出各入口在触发条件可满足时的结论。

| 方法 | 检验内容 | 结论 |
|---|---|---|
| reorder、joinTarget、nested | 创建顺序改变，可选兄弟线程，子线程捕获值与 join 目标 | 环 |
| loopSites、interned、explicit | 重复分配、全局对象身份、同对象的显式锁和监视器 | 环 |
| privateLocks | 不同线程在同一行分配私有锁 | 无环 |
| beforeStore | 潜在写入在取锁之后，死锁可阻止写入 | 环 |
| interfering | 写入可改变另一线程取锁条件 | 环 |
| arrayAlias | 相同下标可能发生干扰，但没有反向锁序 | 无环 |
| disjointGuards、afterReader | 分支条件互斥，或写入在读取线程退出后 | 无环 |

另有两项测试单独检查不同数组下标和嵌套创建。`ContextGrid` 的 1,296 种组合只需 5 个线程实例，分别对应主线程、两个父线程和两个可能启动的子线程。

## 复现

在仓库根目录运行以下命令。[计时脚本](measure.py)通过缩减 `IndependentPaths` 中两次调用的数字映射表得到 16 × 16 规模，在 `build/context-timing/` 下保存编译副本、报告和 `timings.tsv`。

```powershell
.\gradlew.bat :analyzer:fatJar :analyzer:test --tests deadlock.ContextPathTest
python -B benchmarks/paths/measure.py
```
