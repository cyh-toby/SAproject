# 两版架构 · 怎样找到一组让 Java 程序死锁的输入

**开场问题**　主线程拿着一把锁等待子线程结束，子线程有时也要拿这把锁。什么输入、什么调度会让它们永远互等？

两版都在给定界限内搜索一组入口整数和一段合法的执行前缀。找到一个可重放的等待环，就足以说明程序可能死锁，即使同一输入也有能正常结束的调度。选择分析版本时先问，**安排线程先后顺序时，是否还需要决定某次共享读取会读到什么？**

## 一张图讲清两条路径

![从 Tai-e 前端到求解与重放](figures/paths.svg)

<details>
<summary>展开查看查询失败后如何继续搜索</summary>

```mermaid
flowchart TD
    A["Java 源码或字节码"] --> B["Tai-e 的 IR 与控制流图<br/>建立入口符号、线程和对象身份"]
    B --> L["轻量版 deadlock<br/>按线程探索并缓存局部路径"]
    B --> S["共享版 deadlock-shared<br/>保留带守卫的分支和共享读写"]
    L --> P["JavaPath<br/>同线程路径取或，跨线程条件取与"]
    S --> G["SharedGraph<br/>切片后的事件、地址和读值变量"]
    P --> Z["JavaSMT / Z3<br/>选择输入和调度，检查等待关系"]
    G --> Z
    Z -->|有候选| R["用具体输入与调度重放<br/>核实等待边或全部阻塞位置"]
    Z -->|轻量版未命中| C["保留可达的语义缺口，排除已检查的输入区域"]
    Z -->|共享版未命中| W["检查纯等待循环深度和可达的语义缺口"]
    C -->|仍有输入| L
    W -->|需要更深的等待循环| S
    W -->|已查完或无法确定| O
    R --> O["分析报告"]
    C -->|已查完或无法确定| O
```

</details>

| 讲解要点 | 轻量版 | 共享版 |
|---|---|---|
| 命令入口 | `-a deadlock` 或 `analyze` | `-a deadlock-shared` 或 `analyze --shared` |
| 分支如何处理 | 按线程合并局部路径，无法独立复用时检查联合路径 | 用条件表达式合并相容状态，保留备选事件的执行条件 |
| 共享读取 | 启动时的快照加自身更新，检查决策值是否可靠 | 将相关读取的值和来源与调度一起求解 |
| 能查什么 | 监视器、显式锁与 `join` 构成的等待环 | 同样的环，另含通知后重新取锁成环、等待通知引起的全局阻塞 |
| 主要代价 | 不同输入可能需要多轮展开，跨线程传值可能导致未知 | 需要约束更多读写来源、锁区间、别名和通知配对 |

## 两版共用的模型

[前端](../../analyzer/src/main/java/deadlock/frontend/taie/TaiEFrontend.java)读取 Tai-e 的方法和正常控制流图。[入口参数](../../analyzer/src/main/java/deadlock/frontend/taie/JavaParameters.java)把 `Integer.parseInt(args[i])` 对应到第 i 个符号整数。两个线程引用的 `x` 是同一个变量。[整数编码](../../analyzer/src/main/java/deadlock/smt/JavaInts.java)使用 32 位位向量，保留 Java 的溢出和移位行为。

[事件](../../analyzer/src/main/java/deadlock/model/Event.java)记录动态编号、线程、源码位置、执行条件和操作数。同一行代码在不同线程、调用或循环中可以产生不同事件。锁按对象身份和锁种类区分。同一对象上的 `synchronized` 监视器与 `ReentrantLock.lock()` 操作的显式锁是两种资源。同一线程重入同一把锁时，前端维护深度，只在首次进入和最后退出时向调度器发出普通加锁和释放事件。[CounterReentry](../../benchmarks/java/CounterReentry.java) 里，从内层同步方法返回后外层仍然持锁。

[前缀编码](../../analyzer/src/main/java/deadlock/smt/PrefixEncoding.java)把观察点设为 `H = 0`。事件时间为负表示已完成。每个存活线程下一条条件成立但尚未完成的操作称为前沿。**仅仅排在前沿还不足以说明阻塞**，还要核实锁在其他线程手中、被 `join` 的线程仍然存活，或当前线程仍在等待通知。

- 同一线程内必须遵守程序顺序，子线程在创建后才能执行。同一把锁在不同线程中的持有区间不得重叠。
- 找环只需选择非空线程集合 D，让 D 中每个线程都在等待 D 中某个线程。有限集合内沿边走下去必然重复，解码时截取真正的环。环外线程仍可运行。
- 报告里的负序号表示重放顺序，`H` 行显示尚未完成的操作。已经成功取得锁与正在申请锁必须分开讲。

## 轻量版 · 先从输入推断路径

[NumericArgs.java](../../analyzer/src/test/pku/NumericArgs.java) 从标准主方法解析 `x` 和 `y`。主线程持有 `gate` 并启动工作线程。只有 `x == 17` 时主线程才会 `join`，只有 `y == x + 1` 时工作线程才会申请 `gate`。

两个条件必须对同一组输入成立。解得 **17、18**。此时主线程等工作线程退出，工作线程等主线程释放锁。

1. 求解器从尚未覆盖的输入中取一个模型，[JavaDecisions](../../analyzer/src/main/java/deadlock/frontend/taie/JavaDecisions.java) 用它选择分支。记录的是沿途谓词，因此一次查询可以覆盖同一组分支决定下的许多输入。
2. [JavaExpansion](../../analyzer/src/main/java/deadlock/frontend/taie/JavaExpansion.java) 按线程生成局部事件序列。[ThreadPaths](../../analyzer/src/main/java/deadlock/model/ThreadPaths.java) 按线程实例缓存可复用的局部路径。比如线程 1 已发现条件 A、B，线程 2 已发现条件 C、D，调度求解时检查 `(A ∨ B) ∧ (C ∨ D)`。两个线程使用同一组参数，互斥的条件不能同时成立。
3. [LocalPathSearch](../../analyzer/src/main/java/deadlock/smt/LocalPathSearch.java) 优先选择能让多个线程一起发现新路径的输入，必要时逐个线程补足。[PathContext](../../analyzer/src/main/java/deadlock/model/PathContext.java) 按父线程、调用点、循环历史和创建语句区分线程与对象。可选线程只在创建它的路径上需要相应的局部轨迹。[SmtEncoder.solveJava](../../analyzer/src/main/java/deadlock/smt/SmtEncoder.java) 只在求解调度后排除已检查的输入区域。可达的语义缺口会保留未知原因。1,024 个种子用完后若仍有未覆盖输入，就返回 `UNKNOWN`。
4. [LightMemory](../../analyzer/src/main/java/deadlock/frontend/taie/LightMemory.java) 跟踪读值如何传入后续运算。另一个线程可能改写该值，且该值用于分支、锁身份、下标等决策时，才在首次不可靠的使用点截断。分析还会尝试查找发生在相关写入之前的环。这个尝试只能支持阳性结论。

**为什么缓存也要做跨路径检查？** 设子线程 A 仅在 `x=8` 时写字段，B 仅在 `y=7` 时用该字段决定是否取锁。先选 `(8,0)` 和 `(0,7)`，这两次都没有干扰。合并后的 `(8,7)` 却可能受影响。[PathEffects](../../analyzer/src/main/java/deadlock/model/PathEffects.java) 将写入、读取及使用点的条件合在一起，再排除不同地址、不同数组下标和已知的先后顺序。只有仍可能受影响的使用点会阻断后续事件。找到候选时，在具体输入下重建线程与对象映射，再核实锁和等待边。

## 共享版 · 把读值和调度一起求解

保留上面的持锁等待结构，换成 [ReadyJoin.java](../../benchmarks/shared/ReadyJoin.java)。此时 `ready` 是初值为 `false` 的静态 `volatile boolean`。下面摘出解析参数后的关键代码。

```java
Object gate = new Object();
Thread worker = new Thread(() -> {
    if (ready && y == 18) {
        synchronized (gate) {}
    }
});
synchronized (gate) {
    worker.start();
    ready = x == 17;
    worker.join();
}
```

即使固定输入为 `17 18`，工作线程也可能先读到初值并退出。轻量版无法确定这次分支依赖的共享值，符号查询返回 `UNKNOWN`。共享版找到了下面这条执行。

| 顺序 | 主线程 T0 | 工作线程 T1 |
|---|---|---|
| −4 | 取得 `gate` | |
| −3 | 启动 T1 | |
| −2 | 写入 `ready = true` | |
| −1 | | 从刚才的写入读到 `true`，且 `y == 18` |
| H | `join(T1)`，等待 T1 退出 | 申请 `gate`，等待 T0 解锁 |

**反推输入**　要让 T1 在前沿申请锁，就要求它读到 `true` 且 `y == 18`。唯一能提供 `true` 的写入要求 `x == 17`，还必须发生在读取之前。求解器同时给出 **17、18** 和这个先后关系。

**只移动一行**　在 [ReadyAfterJoin.java](../../benchmarks/shared/ReadyAfterJoin.java) 中把写入移到 `join` 后面。写入必须等到 T1 退出，而 T1 的读取在退出之前。它只能读到初值，因此共享版可以排除这个环。

![事件顺序与等待环](figures/ready-join.svg)

共享版有三个关键实现点。

- [SharedExpansion](../../analyzer/src/main/java/deadlock/frontend/taie/SharedExpansion.java) 仍做符号求值，用守卫表示事件出现的条件，用 `ite(条件, 真值, 假值)` 合并相容分支。动态读值使用内部符号，不能由用户随意指定。
- [SharedGraph.slice](../../analyzer/src/main/java/deadlock/model/SharedGraph.java) 从同步、循环和截断事件反向追踪依赖。一个读值一旦相关，其他线程对该位置的候选写入也要保留，包括环外线程的写入。
- [SharedMemory](../../analyzer/src/main/java/deadlock/smt/SharedMemory.java) 在顺序一致性假设下，要求每次读取得到此前最近的同位置写入，或无先前写入时的初值。实例字段按对象和字段区分。数组先按数组对象归并候选，有潜在别名时再按下标精化。

## 等待通知为什么需要第二种判定

[MesaRetry.java](../../benchmarks/wait/MesaRetry.java) 在输入 `73` 下可以出现这样的调度。等待者释放锁并登记等待，通知者写入 1、发出通知，又在释放锁前把值减回 0。等待者重新取得锁，检查条件后再次等待。此时通知者已经退出，存活的线程只剩一个。

[WaitSetEncoding](../../analyzer/src/main/java/deadlock/smt/WaitSetEncoding.java) 把一次等待拆为原子登记并释放全部重入层的 `WAIT` 和通知后重新竞争该监视器的 `REACQUIRE`。其他锁保持原样。单播在当前等待集中选一个，广播选全部，空集合上的通知丢失。尚未收到通知的等待者没有确定的锁持有者，不能凭空连一条等待边。

- 已被通知但拿不到锁的线程可以参与普通等待环。
- 至少一个线程仍在等待通知，且所有存活线程确实无法推进时，报告 `GLOBAL_BLOCKED`。运行中的线程、可执行的通知和展开截断都不能冒充阻塞。
- 可识别的纯条件等待循环从深度 1 开始。若还没有见证且更深重试可达，就将深度翻倍并重建事件图。带业务写入的普通循环继续消耗全局预算。详细语义见[等待与通知设计](../../benchmarks/wait/DESIGN.md)。

## 怎样解释可信度与边界

[Analyzer](../../analyzer/src/main/java/deadlock/Analyzer.java) 收到[候选见证](../../analyzer/src/main/java/deadlock/model/Candidate.java)后会做具体检查。轻量版用解出的输入重新展开 Java IR。共享版通过 [SharedReplay](../../analyzer/src/main/java/deadlock/replay/SharedReplay.java) 在有守卫的事件图上重算读写来源。两版都由 [JavaReplay](../../analyzer/src/main/java/deadlock/replay/JavaReplay.java) 检查同步和阻塞证据。重放成功说明见证符合当前模型，真实 JVM 的某次运行仍可能采用其他调度。

| 输出 | 演讲时可以说什么 |
|---|---|
| `DEADLOCK` | 至少有一组输入和调度能形成可重放的等待环 |
| `GLOBAL_BLOCKED` | 共享版找到所有存活线程都阻塞的执行，至少一个仍在等待通知 |
| `NO_DEADLOCK_WITHIN_BOUNDS` | 本次输入域、展开界限和所支持语义内没有找到目标状态，不能推广到无界执行 |
| `UNKNOWN` | 存在未解决的语义缺口、资源限制、超时或重放失败，不能判安全 |

[默认界限](../../analyzer/src/main/java/deadlock/model/Bounds.java)为普通调用深度 4、所有线程合计进入普通循环体 7 次、线程创建深度 3、总线程数 16。实验调整过界限时，应与默认值分开报告。[命令行](../../analyzer/src/main/java/deadlock/CommandDeadline.java)默认给整次分析 30 秒，超时终止工作 JVM。模型面向无数据竞争的程序，排除外部中断、定时唤醒和虚假唤醒。当前覆盖 Java 监视器的等待通知，未覆盖 `Condition.await/signal` 等全部并发库行为。

复核示例可查[轻量入口测试](../../analyzer/src/test/java/pku/DeadlockAnalysisTest.java)、[共享入口与定值测试](../../analyzer/src/test/java/pku/SharedDeadlockAnalysisTest.java)和[独立 JPF 定值对照](../../benchmarks/jpf/README.md)。
