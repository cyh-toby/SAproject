# 共享堆扩展对外部程序的影响

2026-12-18，Windows x64，JDK 17。用 [6912a96](https://github.com/cyh-toby/SAproject/commit/6912a9650c0840653f6beb5d8853130d3ce9083a) 和[共享堆版 3c23122](https://github.com/cyh-toby/SAproject/commit/3c23122) 读取同一批字节码。原有 121 个可编译入口加上 15 个 CalFuzzer 源码样例和 10 个 JPF 示例，共 146 个。包含缺少环境模型、数据竞争及不支持的同步操作等压力用例。以下统计衡量工具给出确定结论的范围，不能视作准确率。

| 来源及版本 | 入口 | 旧共享版未知 | 新共享版未知 | 新增确定结论 |
|---|---:|---:|---:|---:|
| [Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062) | 54 | 19 | 19 | 0 |
| [CalFuzzer testcases](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b/test/benchmarks/testcases) | 54 | 16 | 16 | 0 |
| [UCLA Baseline](https://github.com/ucla-pls/baseline/tree/9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91) | 13 | 6 | 4 | 2 |
| [CalFuzzer src 样例](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks) | 15 | 13 | 10 | 3 |
| [JPF examples](https://github.com/javapathfinder/jpf-core/tree/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/examples) | 10 | 7 | 7 | 0 |
| 合计 | 146 | 61 | 56 | 5 |

[逐入口记录](../results/heap-external.tsv)列出源码相对路径、主类、参数数量、调用深度、两版判定及新共享版的环长。每行按所列参数数量建模十进制整数输入，使用总循环界 12、线程深度 3、线程数 16、求解超时 30 秒。原有 85 个确定结论和环长均保留。新共享版得到 39 个死锁、51 个界内无环，轻量版保持 39 个死锁、48 个界内无环、59 个未知。阳性均要求重放成功。

## 满足无数据竞争假设的新增入口

以下三个 CalFuzzer 样例原先都在共享实例字段写入处截断。现在都能判为界内无环，采用调用深度 4 和当时的默认循环界 4 重测也得到相同结论，均无潜在截断。用 [JPF java-17](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5) 对相同字节码、零参数入口完成独立搜索，三个程序都能终止且未发现死锁。

| 入口 | 共享堆行为 | 轻量版 | JPF 新状态数 |
|---|---|---|---:|
| [AtomicityAccount](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/AtomicityAccount.java) | 余额受账户监视器保护，读取的方法返回值决定后续分支 | 未知 | 202 |
| [Bank](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/Bank.java) | 两个存款线程都在账户监视器下访问余额，主线程等它们结束后读取 | 界内无环 | 196 |
| [ChessTest](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/ChessTest.java) | [Account](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/Account.java) 用实例字段 L 保护余额，主线程最后一次直接读取位于 join 之后 | 未知 | 75 |

有些程序把读取和更新分在不同临界区。没有等待环并不能证明整个存取款操作满足原子性。

## 另列的两个顺序一致性结果

UCLA 的 `NotADeadlock` 在类锁内交换两个静态锁引用，读取者没有持有同一把类锁。`DependentDatarace` 用类锁保护对象引用，但两个 `i++` 存在数据竞争。两者在 SC 下都从未知变为界内无环，JPF 也未发现死锁，分别探索了 439 和 156 个新状态。这两个结果仅用于考察 SC 编码，不计入无数据竞争程序的增量。

另外，CalFuzzer 的 `BoundedBuffer`、`NestedMonitor`、`START`、`Philo` 和 JPF 的 `oldclassic` 已能越过先前的共享堆截断，后续的 `wait` 或 `notify` 仍使它们返回未知。
