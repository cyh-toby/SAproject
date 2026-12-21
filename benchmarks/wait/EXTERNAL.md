# 公开程序中的等待与通知

[入口清单](../results/public/inputs.tsv)的 `scope_wait` 列标出 13 个涉及 `wait` 或通知的主入口。下表使用[默认界限的逐项判定](../results/public/cases.tsv)。六个全局阻塞均通过重放。

| 分组 | 全局阻塞 | 界内未发现 | 未知 |
|---|---|---|---|
| 监视器保护的条件 | ThreadCrazyness、BoundedBuffer、NestedMonitor | — | Philo |
| 没有通知者 | UCLA Infinite | — | — |
| 依赖无中断、无虚假唤醒 | — | TestAtomicity3、TestRace8、TestRace9 | — |
| 仅按顺序一致性解释 | START、oldclassic | TestAtomicity4、TestRace10、TestRace11 | — |

在[单项复查](../results/public/checks.tsv)中，`Philo` 单独运行得到界内未发现，主表保留整批测试时触及 30 秒时限的结果。主表中 `BoundedBuffer` 在循环预算 7 下报告全局阻塞。预算降为 4 时首次运行超时，单独复测得到界内未发现。

[扩大界限的测试](../results/public/expanded.tsv)另查了 `ThreadCrazyness` 的四个静态方法。`m2` 在对方登记等待前发出通知，`m3_1` 中主线程等待 `a` 时仍持有 `b`，通知者需要先取得 `b` 才能通知，均导致全局阻塞。`m3` 和 `m4` 均为界内未发现。四项判定都与 [JPF](../results/public/jpf.tsv) 一致，单独列在 146 个主入口之外。

[等待集公式与假设](DESIGN.md) · [自建等待用例](README.md) · [公开程序的编译与复测](../results/public/README.md)
