# 公开程序中的共享堆访问

从[公开基准](../results/public/README.md)中选出五个涉及账户余额或对象引用的入口。[分析器](../results/public/cases.tsv)和 [JPF](../results/public/jpf.tsv) 在五个入口中均未发现死锁。以下列出默认界限下的同步条件和 JPF 搜索规模。

## 监视器与线程结束建立的先后关系

| 入口 | 共享堆行为 | JPF 新状态数 |
|---|---|---:|
| [AtomicityAccount](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/AtomicityAccount.java) | 余额受账户监视器保护，读取的方法返回值决定后续分支 | 202 |
| [Bank](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/Bank.java) | 两个存款线程都在账户监视器下访问余额，主线程等它们结束后读取 | 196 |
| [ChessTest](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/ChessTest.java) | [Account](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/Account.java) 用实例字段 L 保护余额，主线程最后一次直接读取位于 join 之后 | 75 |

这三个 CalFuzzer 程序的冲突访问由监视器或 `join()` 排序。分析器将账户对象与字段名共同作为地址，区分同名字段所在的账户，再按各次读取前的最近一次写入计算余额。

## 含数据竞争的两个压力测试

UCLA 的 `NotADeadlock` 在类锁内交换两个静态锁引用，读取者没有持有同一把类锁。`DependentDatarace` 用类锁保护对象引用，但两个 `i++` 存在数据竞争。两项仅按顺序一致性解释。JPF 分别探索了 439 和 156 个新状态。

涉及等待与通知的程序另见[等待集专项结果](../wait/EXTERNAL.md)。
