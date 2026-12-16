# Java 软件分析项目选题调研

调研日期为 2026 年 12 月 16 日。本文按单人课程项目估计范围，优先利用现有 Tai-e、JavaSMT 和 JDK 17 环境。文中的研究问题和里程碑是设计建议。两个配套程序是可运行的机制实验，公开项目的故障及修复来自原始记录，尚未在本机复现完整项目。

| 要做的决定 | 线程池饥饿死锁 | Git 合并后的行为干扰 |
|---|---|---|
| 谁会用 | 排查 Java 服务偶发卡死的开发者 | 需要评审两个并行改动的维护者 |
| 工具的输入 | Java 字节码、入口、执行器配置、并发上界 | 四版程序、双侧修改位置、可重用测试或构造代码 |
| 最有价值的输出 | 能使等待无法解除的提交顺序、线程栈、队列状态、可重放测试 | 四版对照、跨分支字段传播链和能复现差异的测试 |
| 最难的判定 | 任务阻塞后，是否还存在促成其完成的执行机会 | 两边的改动是否真的接触同一对象，并影响调用者可见结果 |
| 最早应验证的风险 | 能否从真实封装还原执行器和 Future 的对应关系 | 四版是否都能初始化、接受相同输入并产生可比较结果 |
| 我的取舍 | 适合优先追求完整的算法和可复现演示 | 适合优先追求有公开数据集支撑的论文式实验 |

## A　线程池饥饿死锁的静态分析与调度重放

### 1　值得研究的问题

即使所有任务之间的等待关系构成有向无环图，仍可能发生死锁。父任务持有一个工作线程，等待尚未开始的子任务。子任务本身没有等待任何任务，却需要一个空闲工作线程。**池的可用容量是任务启动的前提。** 在纯任务等待图里找环会漏掉这种情况。反过来，遇到同池提交后等待就报警，又会把有足够空闲线程、或在外部调用线程上等待的情况混进来。

建议研究以下两个问题。

1. 给定入口、池配置和并发上界，能否找到使一组任务永久阻塞的最小请求数和一条合法调度？“最小”限于建模范围，必须先排除所有更小的请求数。
2. 显式建模队列、拒绝策略和实际执行线程，是否比仅分析任务等待关系更准确？同样测试时间内，按静态依赖引导的调度是否比随机调度更容易复现？

### 2　一个反直觉的可运行实验

在项目根目录用 JDK 17 执行 [PoolProbe.java](examples/PoolProbe.java)。

```text
java examples/PoolProbe.java
```

两名父任务都开始后才允许它们分别提交一个子任务并等待。子任务只返回一个整数。执行器使用容量有限的先进先出队列和 `CallerRunsPolicy`。这条受控调度在当前 JDK 上产生了下列结果。

| 核心线程 | 最大线程 | 队列容量 | 峰值线程 | 调用者直接执行子任务 | 观测结果 |
|---:|---:|---:|---:|---:|---|
| 2 | 4 | 2 | 2 | 0 | 两个父任务等待，两个子任务排队 |
| 2 | 4 | 1 | 3 | 0 | 两个子任务均完成 |
| 2 | 2 | 1 | 2 | 1 | 两个子任务均完成 |
| 2 | 2 | 2 | 2 | 0 | 两个父任务等待，两个子任务排队 |

为什么最大线程数设成 4 也没有用？达到核心线程数后，执行器优先尝试排队。两个子任务都成功入队，没有触发扩容。队列只容纳一个任务时，第二次提交触发扩容，或者在不能扩容时由调用者自己执行。详见 [JDK 17 的 ThreadPoolExecutor 排队与拒绝规则](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/util/concurrent/ThreadPoolExecutor.html)。

两组停滞配置中，程序都观察到两个工作线程停在 `FutureTask.get`，两个子任务都排在队列里。Java 的 [ThreadMXBean.findDeadlockedThreads](https://docs.oracle.com/en/java/javase/17/docs/api/java.management/java/lang/management/ThreadMXBean.html) 检测监视器及可拥有同步器上的等待环，在这里没有报告锁环。示例在收集证据后主动中断并回收线程。这个实验只说明上述工作负载的行为，不能推导出“缩小队列总能修复死锁”。

### 3　分析器如何实现

**第一层，恢复任务图。** 从 Java 方法入口和给定工作负载开始。为执行器分配点、提交点、回调入口、Future 对象和等待点建立不同类别的节点。记录 `runsOn(task,pool)`、`produces(task,future)`、`waits(task,future)`。再记录每条边的调用上下文和分支条件。将提交点产生的静态节点与同一位置运行多次产生的动态任务区分开，否则两次请求会合并成一个父任务。

| 需要识别的操作 | 建模要点 |
|---|---|
| `newFixedThreadPool`、显式构造的 `ThreadPoolExecutor` | 提取核心数、最大数、队列类型、容量、拒绝策略，不能从变量名猜池身份 |
| `submit(Callable)` | 关联任务、目标池与返回的 Future。捕获变量要映射回提交上下文 |
| `execute(Runnable)` | 建立执行关系。自行完成的 Promise 需另有摘要 |
| 无超时 `get()` | 等待未完成的 Future。区分池内与外部调用线程，区分正常完成、异常完成与取消 |
| `get(timeout, unit)` | 保留超时后的控制流。时间到后无条件退出与捕获后无限重试有不同结论 |
| 批量等待及异步回调 | 进阶支持。集合中的 Future 要追溯到创建者，成功、失败、取消可能有不同的唤醒条件 |

**第二层，判定可达性。** 第一版先用显式状态搜索，状态包括各池有序队列、工作线程持有者、每个任务的程序位置、Future 的完成状态。转移包括提交、入队、直接执行、启动、等待、结束、唤醒和拒绝。先对小规模任务实现可检查的参考语义，再将有限步数的转移编码成 SMT，或只用求解器消除不可同时成立的分支并最小化输入。相同请求可以按对称性合并，但要保留 FIFO 次序。

在单池、无外部完成者、无超时和无后续外部提交的第一版里，以下条件构成一个充分的死锁见证。

1. 该状态能由给定初始化和合法事件序列到达，所有现有工作线程都在等未完成的 Future。
2. 每个受阻任务都至少有一个无法绕过的完成条件依赖于同池排队任务，且不存在能够提前唤醒它的其他事件。
3. 没有可执行的取队、扩容、内联、取消、超时或完成转移可以让这组任务推进。无关线程仍可运行。

可把查询写作 `Init(s0) ∧ T(s0,s1) ∧ … ∧ T(sk−1,sk) ∧ Stuck(sk)`，逐步增加搜索深度。超出上界、未知库调用、求解超时均保留为未知。若只建模了池容量与必要依赖，得到的是待确认候选。

**第三层，真实 JVM 重放。** 在任务入口、提交前后和等待前采集事件，并把求出的必要先后关系转换为测试控制点。测试应保持原执行器的容量和拒绝策略。确保到达判定点时，所有人为闸门都已经放开，避免测试器自身制造死锁。记录线程栈、队列中未启动的任务标识、Future 的完成者、等待者和超时分支。测试超时只负责终止，不能单独证明死锁。采用独立 JVM 或明确的清理协议。

### 4　真实案例与对照组

| 案例 | 对工具有什么要求 | 如何采用 |
|---|---|---|
| [Firebase Admin Java #981](https://github.com/firebase/firebase-admin-java/issues/981) · [修复 #985](https://github.com/firebase/firebase-admin-java/pull/985/files) | 50 个线程的自定义池中，父任务通过同池提交子任务，再批量等待。修复后异步入口使用回调链，同步入口仍有等待 | 首选真实案例。先固定同一池配置，模拟网络调用，保留真实提交与等待链。将异步改动与同一补丁中的默认池变更分开评估 |
| [Quarkus #13158](https://github.com/quarkusio/quarkus/issues/13158) | 上下文传播影响 Caffeine 使用的执行器。不同包装可能共用请求线程池 | 先使用配置摘要做同池和异池对照。原帖给出复现项目和线程栈 |
| [Hadoop HADOOP-13826](https://issues.apache.org/jira/browse/HADOOP-13826) · [AWS SDK #939](https://github.com/aws/aws-sdk-java/issues/939) | 分块复制的控制任务会生成子任务，有界池和队列影响可执行性 | 两个记录涉及同一类机制，统计时去重。完整场景依赖外部系统，可单列简化模型 |
| [Cassandra CASSANDRA-21855](https://issues.apache.org/jira/browse/CASSANDRA-21855) | 快照任务、日志线程和单线程执行器上的屏障构成复合等待 | 挑战项。只跟踪 Future 的第一版应报告建模不足 |
| [SEI CERT TPS01-J](https://cmu-sei.github.io/secure-coding-standards/sei-cert-oracle-coding-standard-for-java/rules/thread-pools-tps/tps01-j/) | 规范给出相互依赖任务及改写方案 | 用于教学型正负例。不能计作真实开源故障 |

### 5　相关工作及阅读顺序

完整书目信息见 [thread-pool.bib](thread-pool.bib)。建议从第 1、2、3 篇开始。

| 工作 | 可借鉴之处 | 与拟做工作的关系 |
|---|---|---|
| 1. Cui 等，[From Thread to Pool](https://doi.org/10.1145/3832783.3837508)，ASE 2026 | 直接研究 Java 线程池误用的建模与静态检测 | 高度相关。[作者主页](https://cuixiaoyiyi.github.io/)和会议日程可核对题录，本次没有取得全文。需进一步核对是否已有容量建模、最小并发数、重放和可用数据集 |
| 2. Casini 等，[Analyzing Parallel Real-Time Tasks Implemented with Thread Pools](https://retis.santannapisa.it/~d.casini/papers/2019/DAC2019/CasiniDAC2019.pdf)，DAC 2019 | 第 3 节讨论线程池中的阻塞与停滞 | 帮助定义容量条件。套用到 Java 前要重新处理入队、拒绝、超时和外部完成 |
| 3. Li 等，[Fray](https://rohan.padhye.org/files/fray-oopsla25.pdf)，OOPSLA 2025 · [工具](https://github.com/cmu-pasta/fray) | JVM 受控并发测试和确定性重放 | 可以作为动态探索基线。若采用它执行静态求出的调度，先验证其接口是否允许指定所需事件顺序 |
| 4. Voss 与 Sarkar，[An Ownership Policy and Deadlock Detector for Promises](https://arxiv.org/abs/2101.01312)，PPoPP 2021 | 追踪谁负责完成 Promise、遗漏完成与循环等待 | 借鉴完成者关系，再加入任务运行所需的工作线程 |
| 5. Baumann 等，[Context-Bounded Verification of Thread Pools](https://popl22.sigplan.org/details/POPL-2022-popl-research-papers/17/Context-Bounded-Verification-of-Thread-Pools)，POPL 2022 | 有界线程池、任务上下文切换与状态空间 | 帮助定义分析边界。不能拿它的理论结论为任意 Java 代码作完整性保证 |
| 6. Cui 等，[Detection of Java Basic Thread Misuses Based on Static Event Analysis](https://conf.researchr.org/details/ase-2023/ase-2023-papers/67/Detection-of-Java-Basic-Thread-Misuses-Based-on-Static-Event-Analysis)，ASE 2023 | 从程序中提取关键并发事件 | 可借用事件抽象思路。研究对象是基础线程 API |
| 7. Muller，[Language-Agnostic Static Deadlock Detection for Futures](https://ppopp24.sigplan.org/details/PPoPP-2024-papers/15/Language-Agnostic-Static-Deadlock-Detection-for-Futures)，PPoPP 2024 | 使用图类型近似并行依赖，并分析死锁 | 可用于解释 Future 依赖关系与有限池容量带来的差别 |
| 8. Orton 与 Mycroft，[Rehype](https://doi.org/10.1145/3464971.3468420)，FTfJP 2021 | 通过 Java 执行轨迹评估并发重构 | 参考运行期事件采集、等待分析与修复建议 |
| 9. Casini，[A Theoretical Approach to Determine the Optimal Size of a Thread Pool for Real-Time Systems](https://doi.org/10.1109/RTSS55097.2022.00016)，RTSS 2022 | 在实时模型下分析池大小 | 可参考其优化问题建模，研究给定池配置允许的工作负载 |

[SciTools CodeCheck 的规则清单](https://docs.scitools.com/codecheck/SEI_CERT_Java.html)也列有 TPS01-J。公开清单未给出具体算法。若只自行实现相应模式检查，报告中应将它标为自建基线。

### 6　可交付的实验

建议按场景分层报告结果。第一层在两三条任务链上枚举池容量、队列长度、回调与等待位置，使用独立的小状态穷举器或人工标注作为参考。第二层采用真实故障的缩减模型。第三层保留真实项目的异步代码，比较修复前后。将构建失败和框架未支持的数量一并列出。

同一预算下依次比较同池等待模式、考虑池容量的分析、加入队列和拒绝策略的分析、静态引导重放与随机调度。主要指标为场景级误报和漏报、复现成功率、首次复现耗时、重复重放稳定性。要报告静态候选总数和全部尝试重放的分母。

## B　跨分支字段依赖引导的 Java 合并回归测试生成

### 1　值得研究的问题

合并前两个分支各自通过测试，合并后调用者看到的状态却变了。有三种不同强度的证据。

- **潜在关联**。左边修改给某个字段赋值，右边修改读取它，静态分析推测访问的对象可能相同。
- **可复现的行为干扰**。在一次合并版执行中，右边读取的值确实来自左边的写入，四版对照还显示外部结果不同。
- **有依据的回归**。开发者写的断言、公开 API 契约、后续修复或人工复核确认该结果违反了预期。

建议提出两个问题。相同测试预算下，把搜索目标从覆盖改动行换成覆盖同一对象上的跨分支写读关系，能否发现更多可复现的行为干扰？在相同输入上，增加被修改参数、接收者字段、集合内容等观察点，能挽回多少只看返回值与异常时的漏报？

### 2　为什么覆盖两处修改仍会漏报

[MergeProbe.java](examples/MergeProbe.java) 是人为构造的四版本对照，独立演示跨方法写读与调用者可见副作用。运行命令为 `java examples/MergeProbe.java`。

假设导出接口接收非负的行数上限，传 0 代表全部导出。内部 `Request` 保存上限，`Report` 是调用者传入的结果对象。公开方法返回 `void`。

| 版本 | 配置阶段写入的 limit | 写出阶段怎样识别无限制 | requested=0、available=1 时的 Report.written |
|---|---|---|---:|
| 共同祖先 B | 原值 | `limit <= 0` | 1 |
| 左分支 L | 将 0 编码为 −1 | `limit <= 0` | 1 |
| 右分支 R | 原值 | `limit == 0` | 1 |
| 合并 M | 将 0 编码为 −1 | `limit == 0` | −1 |

右侧的优化依赖“内部字段非负”这一隐含前提，左侧的编码调整打破了它。四版均正常返回，错误最终体现在另一个对象的字段上。枚举上限 0 至 8、可用行数 1 至 8，72 组输入中有 8 组仅合并结果不同。若只测试正上限，即使两个方法都执行过也看不到差异。程序以继承模拟版本，不执行真实 Git 合并。

### 3　四版的判定规则

对相同输入、相同初始化和同一个稳定可观察位置，把四个值简记为 B、L、R、M。这里比较的是一个字段、一项断言或一个具体的异常结果。把整个输出对象当作不可分的整体，容易让两边独立修改的字段相互掩盖。

| 可检索的模式 | 条件 | 如何解释 |
|---|---|---|
| 合并独有变化 | `B=L=R ∧ M≠B` | 两个分支各自保持的性质在合并后发生变化 |
| 左侧效果丢失或被改变 | `L≠B ∧ R=B ∧ M≠L` | 检查右侧改动对左侧的影响 |
| 右侧效果丢失或被改变 | `R≠B ∧ L=B ∧ M≠R` | 对称检查 |
| 一致改动丢失 | `L=R ∧ L≠B ∧ M≠L` | 两侧产生相同新结果，合并破坏它 |

这些模式是候选筛选准则。若两个分支都改变了同一值，且 `L≠R`，应寻找可迁移的分支断言或交给开发者判断。只在一侧新增的 API 也无法直接进行四版比较，可以追溯到共同入口，或单列为两版断言回归检查。启动失败、缺失方法和不稳定测试需单独记录。

### 4　如何让静态分析真正指导测试生成

1. **版本与改动定位。** 选只有一个明确共同祖先的简单双亲合并，固定四个提交。先使用数据集提供的修改位置，后续再用 AST 匹配将不同版本的同一方法和语句对齐。单独标记人工解冲突和纯重构。被删除的语句需从旧版映射到存活的控制点，仅分析合并版会漏掉纯删除。
2. **静态找候选。** 在合并版上构建调用图。对每个字段写入和读取记录基对象的 points-to 集合、字段标识、位置与上下文。查找两侧同一字段且基对象集合相交的写读对，并交换左右再查一次。优先直接数据流，之后再加双方流入共同使用点和互相覆盖的写入。静态别名相交只表示可能性。
3. **确定入口和观察点。** 从写点、读点沿调用图逆向寻找共同可调用入口。从读点向前切片到返回值、异常、参数、接收者或可查询状态。优先使用现有测试中的工厂函数和对象构造过程，避免生成不满足类不变式的任意对象。只比较从公开操作可达且语义稳定的状态。
4. **引导搜索。** 以已有 JUnit 输入为种子，按“能到达写点、随后到达读点、读到同一对象上该次写入、影响可观察输出”分阶段评分。对简单整型和布尔条件，用 JavaSMT 翻转阻止下一阶段的分支。对字符串及集合先做定向变异。先定位合并版中的触发输入，再具体执行另外三版，避免直接枚举四份路径的笛卡尔积。
5. **动态核对字段依赖。** 在合并版中为运行时对象分配执行内编号，维护 `lastWrite[objectId, field]`。在右侧读点检查最近写入来自左侧目标位置。中间未修改的写入也要记录，否则无法过滤覆盖。对象编号不能跨 JVM 比较，四版以参数位置、字段路径和稳定内容对齐。可进一步通过去掉某一侧相关编辑再执行，排查与差异无关的偶然依赖。
6. **回放和缩减。** 每版独立 JVM，固定时钟、随机数和初始化，重复确认同版结果稳定。删减输入元素、无关调用和字段值，每次缩减都重新核对依赖与四版结果。报告一个经缩减的样例，不对全局最小性作无依据保证。

### 5　相关工作及阅读顺序

完整题录见 [semantic-merge.bib](semantic-merge.bib)。先读下表第 1 篇的第 6.2 节，再读第 2 篇的第 V 节，最后阅读第 3 篇的规约。

| 工作 | 可核查的结论 | 选题启发 |
|---|---|---|
| 1. Da Silva 等，[Detecting Semantic Conflicts with Unit Tests](https://research.chalmers.se/en/publication/541567)，JSS 2024 · [全文](https://pauloborba.cin.ufpe.br/publication/2024detecting_semantic_conflicts_with_unit_tests/2024-Leuson-Detecting-Semantic-Conflicts-with-Unit-Tests.pdf) · [SAM](https://github.com/leusonmario/SAM) | 自动生成并跨版本运行测试。正式论文报告最佳配置发现 29 个冲突中的 9 个 | 查漏报原因，尤其是难以初始化的对象、没检查的参数和过弱的断言 |
| 2. Muylaert 等，[Symbolic Execution to Detect Semantic Merge Conflicts](https://soft.vub.ac.be/~wmuylaer/repository/2023scam.pdf)，SCAM 2023 · [实验材料](https://github.com/ward/semantic-merge-conflicts-scam2023) | GumTree 对齐语法，Symbolic PathFinder 和 Z3 分析四版路径，原型需要提供入口与输入信息 | 四版符号执行已有先例。可探索自动选入口与可回放的对象状态见证 |
| 3. Sousa 等，[Verified Three-Way Program Merge](https://www.microsoft.com/en-us/research/publication/verified-three-way-program-merge/)，OOPSLA 2018 · [SafeMerge](https://github.com/marcelosousa/safemerge) | 为语义无冲突定义规约，组合依赖分析与关系推理，在 52 个真实合并场景评估 | 学习如何按输出比较四版。搜索到见证与证明所有输入无冲突是两种不同保证 |
| 4. de Jesus 等，[Lightweight Semantic Conflict Detection with Static Analysis](https://conf.researchr.org/details/icse-2024/icse-2024-posters/53/Lightweight-Semantic-Conflict-Detection-with-Static-Analysis)，ICSE Companion 2024 海报 · [静态分析实现](https://github.com/spgroup/conflict-static-analysis) | 轻量静态干扰分析。公开仓库提供定义使用、传递数据流和汇合等多类算法 | 可以选其中一种作纯静态基线，比较动态验证减少的误报 |
| 5. Maciel 等，[多方法语义冲突研究](https://pauloborba.cin.ufpe.br/publication/2024explorando_a_deteccao_de_conflitos_semanticos_nas_integracoes_de_codigo_em_multiplos_metodos/2024-Toni-Deteccao-de-conflitos-com-multiplos-metodos.pdf)，SBES 2024 | 研究包含 Focused EvoSuite 的组合，在 613 个合成场景检出 230 个冲突 | 定向覆盖修改过的方法已有工作。应比较按方法覆盖与按同对象写读关系引导的增益 |
| 6. Lira 等，[RefFilter](https://arxiv.org/abs/2510.01960)，2025 预印本 | 用重构识别降低静态干扰检测的误报 | 将纯重构列入负例并分析误报来源 |
| 7. de Oliveira 等，[A Quantitative Characterization of Semantic Conflicts in Open-Source Java Projects](https://conf.researchr.org/details/scam-2026/scam-2026-research-track/6/A-Quantitative-Characterization-of-Semantic-Conflicts-in-Open-Source-Java-Projects)，SCAM 2026 | 在 907 个 Java 合并场景上做过程间静态分析。所识别的直接流实例中，60.3% 涉及多个文件 | 说明把分析拓展到跨方法有意义。这个百分比不代表全部合并的故障率 |

### 6　从哪些案例和数据开始

- [jsoup 提交 a44e18a](https://github.com/jhy/jsoup/commit/a44e18a) 中，`TextNode.outerHtmlHead` 将结果写入第一个参数 `StringBuilder`。SAM 正式论文第 6.2 节分析了生成测试为什么漏看参数变化。可先手工构造合法节点，固定格式化配置，观察内容变化。论文第 2 节删除两次空白规范化调用的例子是基于该提交改编的教学例子，两者不可混用。
- 同一篇论文还讨论了 CloudSlang 的 `20bac30`。生成的测试检查对象是否为空，却没有检查决定差异的数组大小。适合验证“给定同一输入，仅改变观察点”的实验。
- [MergeDataSet](https://github.com/spgroup/mergedataset) 提供四版相关类、原始或改写后的 JAR、构建说明、修改行和标记。先检查每例工件完整性，再按是否涉及人工文本冲突处理、是否能四版执行、是否有目标写读关系分层。公开的改写版可能放宽可见性或补构造器。首要结果用原版，改写版结果单列。
- **注意分母。** SAM 的 [项目页](https://spgroup.github.io/papers/sam-semantic-merge-tool.html) 写 9/28，[正式发表版](https://research.chalmers.se/en/publication/541567) 写 9/29。正式论文涉及 31 个项目、51 个合并场景、85 对修改。复现实验应固定数据集提交，重新统计标签和可执行子集，区分修改对、合并和项目。

### 7　可交付的实验

构建一个二乘二实验。固定数据、入口、种子和时间预算，分别比较“修改行覆盖 / 同对象写读覆盖”与“返回值和异常 / 增加副作用观察”。同一输入集上的观察点实验要和重新搜索输入的实验分开。额外报告所有静态告警中，有多少在动态运行中真的建立了依赖。

输出从总样本数到四版可构建、可初始化、依赖可达、可稳定回放、复核确认的逐层计数。跨版本难构建是工程限制，不能直接算作工具判对。将数据集已有的揭示冲突测试留作独立评测，避免直接用答案引导搜索。若人为筛选了命中目标类型的场景，要同时报告该类型占全集的比例。

## 从现有课程框架开始

以下路径相对于[仓库内的课程框架源码](third_party/Tai-e/src/main/java/)。独立分析器位于 [analyzer/](analyzer/)。

| 本地已有部件 | 可以复用 | 要自己补的部分 |
|---|---|---|
| `pascal/taie/analysis/pta/PointerAnalysisResult.java` | points-to 查询、调用图 | 执行器包装关系、同一抽象对象的多次动态实例 |
| `pascal/taie/analysis/pta/plugin/invokedynamic/LambdaAnalysis.java`、`pta/plugin/ThreadHandler.java` | Lambda 调用建模和基础 Thread API 示例 | 线程池、任务与 Future 之间的语义摘要 |
| `pascal/taie/analysis/graph/cfg` 和 `graph/icfg` | 分支、异常边与过程间结构 | 调度转移，或跨版本语句对齐与切片 |
| `pascal/taie/analysis/sideeffect/SideEffect.java` | 方法和语句可能修改的抽象对象集合 | 字段级写读、覆盖与外部可观察性，需要进一步处理字段访问语句 |
| `pku/SmtExample.java`、`pku/SymbolicExecution.java` | JavaSMT 接入和课程符号执行思路 | JDK 库摘要、堆对象、多个版本或并发状态。原实验的整数及展开假设不能直接推广 |

## 开题前的两次小验证

**A 的第一道门槛。** 让分析器从两个不同方法接收的执行器参数中判断它们是否共用一个池，并能区分同池等待和外部线程等待。接下来自动推导 PoolProbe 的四组结论，移除预先写死的期望结果，再挑战 Firebase 的异步链路。

**B 的第一道门槛。** 先在公开数据中挑 5 个不同项目或难度的候选，记录筛选过程，至少打通一个四版真实入口。用同一输入分别观测返回值、异常、参数状态。能稳定回放以后，再增加自动寻找输入的能力。

如果时间只允许深入一个算法，A 优先完成容量与队列敏感的可达性判定，B 优先完成动态字段依赖确认和副作用断言。若时间充裕，A 可扩展多池与批量等待，B 可扩展跨版本删除和有界符号执行。两条路线均应留下可运行命令、明确的未知结果和可复核的失败案例。

