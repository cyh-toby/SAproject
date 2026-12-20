# 两次写入和一次选锁能否来自同一段执行

[VersionedRoute.java](VersionedRoute.java) 的主线程拿着 `target` 之后启动读线程并等待它退出。若读线程也申请 `target`，两者就形成环。读线程究竟选哪把锁，同时取决于共享对象数组里的引用和共享字段 `stamp`。

## 独立计算判定

三种操作都在同一个路由对象的监视器内完成。初始时两个槽都指向空闲锁，版本为 0。

| 操作 | 同一临界区内的效果 |
|---|---|
| P · put | 把目标锁写到掩码最低位指定的槽，版本置为 1 |
| C · copy | 把另一槽的**当前引用**复制到目标槽，版本置为 2 |
| R · choose | 版本与期望相同才取指定槽，否则返回空闲锁。离开临界区后申请选中的锁 |

三个命令行参数依次为顺序模式、地址掩码和期望版本。掩码最低位指定 P 的写槽，第 1 位指定 C 的目标槽，第 2 位指定 R 的读槽。范围以外的输入在启动线程前返回。这样就能完整检查全部 5 × 8 × 3 个有效输入。

| 顺序模式 | 允许的临界区顺序 | 有环输入数 / 24 |
|---|---|---:|
| 0 | 三个操作的 6 种排列 | 8 |
| 1 | PCR | 4 |
| 2 | CPR | 4 |
| 3 | RPC、RCP | 0 |
| 4 | PCR、CPR | 8 |

[测试代码](../../analyzer/src/test/java/deadlock/bench/VersionedRouteTest.java) 用两个布尔值记录槽内是否为目标锁，一个整数表示版本，独立执行上述排列。读操作之后的写入不能改变已经选中的锁。只要至少一种合法排列让 R 取到目标锁，主线程就可以在持有它时等待 R 退出。其余线程既不申请目标锁也不等待其他线程，故不存在其他类型的环。

**反例**　掩码 6 表示 P 写槽 0、C 写槽 1、R 读槽 1。读到版本 1 有可能，槽 1 中出现目标锁也有可能。但目标锁能进入槽 1 的唯一顺序是 P 后 C，此时版本已变为 2。因此 `0 6 1` 不成环，`0 6 2` 可成环。若对读值分别放宽而丢失它们之间的顺序，就可能误报前者。

## 验证范围

| 固定参数 | 查询数 | 有环 | 界内未见 |
|---|---:|---:|---:|
| 三个整数全部固定 | 120 | 24 | 96 |
| 固定顺序和掩码，求版本 | 40 | 20 | 20 |
| 固定顺序和版本，求掩码 | 15 | 6 | 9 |
| 仅固定顺序 | 5 | 4 | 1 |
| 全部由 SMT 求解 | 1 | 1 | 0 |
| 合计 | 181 | 55 | 126 |

部分固定和全符号查询的预期来自对 24 个阳性输入的投影。测试还要验证报告输入符合约束、临界区的执行前缀能补全成一个阳性顺序，以及等待边确实连接主线程、读线程和目标锁。[入口清单](cases.tsv)给出一个允许的解，不要求 SMT 只输出这一组。逐项检查[定值清单](fixed.tsv)与独立枚举一致后，再用 [JPF 对照](../jpf/routing.tsv)验证相同字节码。

```powershell
.\gradlew.bat :analyzer:test --tests deadlock.bench.VersionedRouteTest
.\gradlew.bat :analyzer:installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/routing/VersionedRoute.java --shared --input '0=0,1=6,2=1'
& $cli analyze benchmarks/routing/VersionedRoute.java --shared --input '0=0,1=6,2=2'
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --routing --timeout 650
```

最后一条命令需要先按 [JPF 说明](../jpf/README.md)准备仓库。650 秒是 120 次独立分析所在整批的外层保护，每次分析仍有 30 秒限时。
