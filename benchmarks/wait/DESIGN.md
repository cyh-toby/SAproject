# 在共享版中检查 Java 等待与通知

共享版用一组带守卫的事件同时求解入口整数、共享读值、线程调度和通知对象。轻量版保留原来的行为。可用 [pre-wait-notify-f338378](https://github.com/cyh-toby/SAproject/tree/pre-wait-notify-f338378) 取得改动前的完整仓库，标签指向 `f3383781bbdba721bc83aa143dd68f2873c9be4f`。

## 为什么要区分两种阻塞

[MesaRetry](MesaRetry.java) 中，主线程持锁启动通知者，然后执行 `while (gate.count == 0) gate.wait()`。在输入 `73` 下可以重放以下顺序。

| 步骤 | 主线程 | 通知线程 | 等待集 |
|---|---|---|---|
| 1 | 读到 0，登记第一次等待，释放锁 | | 第一次等待 |
| 2 | | 取得锁，写 1，执行 `notify()` | 空 |
| 3 | 仍拿不到锁 | 仍持锁，把数量改回 0，解锁 | 空 |
| 4 | 拿回锁，重新读到 0，再次登记等待 | 退出 | 第二次等待 |

到这里已经没有线程能发出下一次通知。这个状态只有一名存活线程，没有锁环。把所有未收到通知的等待都视为死锁也会误报，例如 [MesaRestored](MesaRestored.java) 中通知者还能补充资源。

[ReacquireCycle](ReacquireCycle.java) 展示另一种结果。等待者已收到通知，却需要拿回通知者仍持有的内层锁。通知者又在申请等待者保留的外层锁。这时可以给出明确的两条等待边。

## 研究依据和取舍

| 资料 | 对本实现的影响 |
|---|---|
| [Java 语言规范 §17.2](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2) | 每个对象有独立等待集。等待释放该对象的全部重入层，返回前逐层恢复。单播从当时的等待者中任选一个，广播唤醒当时所有等待者。通知本身不放锁。 |
| [Lampson 与 Redell，Experience with Processes and Monitors in Mesa，第 4 节](https://bwlampson.site/23-ProcessesInMesa/WebPage.html) | 通知只表示值得再次检查。被唤醒者继续竞争锁，期间条件可能再次改变。保留原始循环和每轮共享读取，不假定收到通知时条件为真。 |
| [Said 等，Generating Data Race Witnesses by an SMT-based Analysis](https://cs.wmich.edu/~zijiang/pub/nfm11final.pdf#page=9) | 在轨迹分析中把等待拆成释放与恢复两个原子事件，编码等待集与通知选择。这里从 Java 控制流构造有界图，允许前缀停在两步之间，并用一个时钟表示每次等待的移出时刻。 |
| [Agarwal 与 Stoller，Run-Time Detection of Potential Deadlocks for Programs with Locks, Semaphores, and Condition Variables](https://www3.cs.stonybrook.edu/~stoller/papers/PADTAD-2006.pdf#page=6) | 分析已观测轨迹的可行重排时，需要维持通知与等待返回的因果关系。本项目还要发现尚未观测的输入和调度，所以由 SMT 一起决定匹配与先后关系。 |
| [Laneve 与 Padovani，Deadlock Analysis of Wait-Notify Coordination](https://www.cs.unibo.it/laneve/papers/DAoWNC.pdf) | 通过行为类型研究等待通知协议。这里直接跟踪每个对象上的动态等待实例，保留通知丢失、同处多次等待、共享数值及触发输入。 |
| [Java PathFinder 的调度与偏序约简](https://javapathfinder.github.io/jpf-core/devel/Partial-Order-Reduction) | 使用独立的字节码状态搜索核对具体输入。另用显式小状态枚举器核对通知的非确定选择。 |

## 时钟与通知配对

[SharedExpansion](../../analyzer/src/main/java/deadlock/frontend/taie/SharedExpansion.java) 先检查当前线程是否持有接收对象的监视器。同一对象的重入计数在前端维护，只有计数从零变正或降到零才对外发出普通加锁或释放事件。等待生成同一线程上两个相邻、守卫相同的事件。

- `WAIT(m)` 同时登记到等待集并结束该锁的持有区间。其他锁保留。
- `REACQUIRE(m)` 仅在收到通知后才能完成。它开启新的互斥区间，后继沿用原重入深度。线程可在这一步被持锁者挡住。
- `NOTIFY(m)` 和 `NOTIFY_ALL(m)` 都在持有监视器期间执行。选中的等待者立即离开等待集，因此同一临界区内下一次通知不能再选它。

[WaitSetEncoding](../../analyzer/src/main/java/deadlock/smt/WaitSetEncoding.java) 沿用调度前缀的时间轴。观察点为 `H = 0`，已完成事件的时间为负，未完成事件有互异的正占位时间。每次动态等待 `w` 有一个辅助整数 `u(w)`。

1. `u(w) = 0` 表示等待尚未执行或仍留在集合内。否则它必须等于同一对象上某个已完成通知 `n` 的时间，且 `w` 已经完成并满足 `t(w) < t(n)`。同一线程在等待期间无法通知自己。
2. 对任何已完成通知，执行前的成员关系为 `present(w,n) = done(w) ∧ t(w) < t(n) ∧ t(n) ≤ u(w)`。这里用小于等于，是为了让恰好被本次通知选中的等待者仍属于通知前的集合。先前的通知不能留给未来的等待。
3. 单播在集合非空时要求至少一个 `u(w) = t(n)`。一个选择变量必须等于每个被选中的等待事件编号，保证至多一个。广播对每个满足 `present` 的等待都强制这一等式。无等待者时通知照常完成。
4. 重新取得锁的事件 `r` 需要 `u(w) < 0 ∧ u(w) < t(r)`，并满足互斥区间约束。每轮复查按普通 SC 读值规则选取当时最近的写。锁与共享内存使用同一组时钟。

按对象分组后，等待和通知的候选配对数至多为 `Σₘ Wₘ × Nₘ`。同一对象上的通知时刻互异。用选择变量避免为单播另外枚举等待者两两互斥关系。共享读写来源和互斥区间仍有各自的开销，此式只计算通知配对。

## 查哪些状态

[PrefixEncoding](../../analyzer/src/main/java/deadlock/smt/PrefixEncoding.java) 在同一求解器中分别检查以下目标。找到一个可重放见证即可返回，报告不承诺枚举所有类型或最短调度。

- **DEADLOCK** 沿用局部锁和 join 等待环。已被通知但无法重新取锁的线程可以参与环。尚在等待集内的线程没有确定的通知者，不为它添加猜测的边。环外线程可以运行。
- **GLOBAL_BLOCKED** 至少一个线程仍在等待通知，且每个已创建、未退出的线程都停在未获通知、申请被其他线程占有的锁、被通知后仍拿不到锁，或等待一个存活线程结束的位置。进入等待集之前的抢锁也按普通锁处理。未执行的通知、可获取的空闲锁、普通指令、资源或展开截断均不能冒充阻塞。
- **否定和未知** 未找到阳性时检查纯等待循环是否需要继续展开，再检查其他可达的不支持操作。只能在这些查询都排除后给出 `NO_DEADLOCK_WITHIN_BOUNDS`。超时、无法覆盖的操作或重放失败返回 `UNKNOWN`。数组粉碎产生的候选在确定阳性、展开需求或语义缺口前做下标精化。

[SharedReplay](../../analyzer/src/main/java/deadlock/replay/SharedReplay.java) 按证据顺序重新执行守卫和具体堆读写。[JavaReplay](../../analyzer/src/main/java/deadlock/replay/JavaReplay.java) 单独维护线程存活、锁所有者和物理等待集。证据记录等待事件编号到通知事件编号的映射，包括已唤醒但尚未拿到锁的线程。重放器检查每个通知当时可以选谁、实际选了几个、返回是否过早，以及全局阻塞证据是否覆盖全部存活线程。重放使用展开图，另用 JPF 核对从源码到字节码语义的差异。

## 循环和效率

[LoopEntries](../../analyzer/src/main/java/deadlock/frontend/taie/LoopEntries.java) 在正常 CFG 中识别单回边、仅一次等待且等待支配回边的纯等待循环。允许条件读、比较和局部临时表达式。带其他调用、共享写、跨轮局部更新、复杂嵌套等情况继续使用全局 `ITER` 预算。

每次动态进入识别出的循环，从最多等待 1 次开始。若仍需进入下一轮，在循环体入口留下内部截断。只有 SMT 证明这个入口可达且当前没有阳性时，才按 1、2、4、8 等深度重建。退出该循环后清掉本次计数，合并相容后继，避免将所有历史重试次数传入后续方法。无虚假唤醒时，能走到下一轮就必须消耗一次新的通知。程序其他循环仍然有界。求解器共享入口约束和总超时，重建前撤回旧图并清空内部读槽与表达式缓存。

大图可先按每线程一次普通迭代的短展开搜索阳性，仍检查全局迭代总数和所有存活线程。短展开未命中会回到完整界限。共享版还扣除创建链上必经的迭代，合并各锁的下一次释放表达式，提前排除不同常量下标的写。已发布对象的构造期标量值可以暂时传播，发现并发写后丢弃受影响的整张图并重新展开。

## 适用范围与验证

- 假定顺序一致性，目标为无数据竞争的 Java 代码。支持无限期 `wait()`、`wait(0L)`、`wait(0L, 0)` 和两个通知方法。Java 允许虚假唤醒，本实验排除虚假唤醒、外部中断和定时唤醒。正超时、未持锁调用、显式使用 Thread 自身监视器、`Condition.await/signal` 等保留语义缺口。异常控制流沿用原项目限制。
- 除可证的锁环外，本版要求全局停顿才报告通知型阻塞。一个线程可能永远收不到通知、另一个线程却能持续运行时，不能据此判断饥饿、活锁或等待最终会返回。
- [16 个标准 Java 程序](README.md)共 48 次查询。[JPF 对照表](../jpf/wait.tsv)覆盖其中 32 次定值输入。[独立枚举测试](../../analyzer/src/test/java/deadlock/smt/WaitDifferentialTest.java)遍历 100 组单监视器协议、2,185 个去重状态，分别检查无守卫和有输入守卫的 200 次判定。76 组存在阻塞，24 组无阻塞。阳性还核对具体线程和第几次等待。
- [边界测试](../../analyzer/src/test/java/deadlock/WaitSemanticsTest.java)检查持锁、超时、动态重试、普通循环截断与发布后修改。[伪造见证测试](../../analyzer/src/test/java/deadlock/replay/WaitReplayTest.java)检查重放器拒绝非法唤醒或无效阻塞。[外部实测](EXTERNAL.md)分开列出原始入口、额外方法和仅适合 SC 压力测试的程序。
