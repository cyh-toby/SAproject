# Java 有界死锁分析项目报告

**给定一个 Java 程序，什么输入、什么调度会让线程陷入死锁？**

我们用**符号执行**算出各线程到达同步操作的条件，再用 **SMT 求解器**寻找一组输入和一段调度，使线程形成等待环，或使所有存活线程都阻塞且至少一人仍在等待通知。分析器按求出的顺序逐步重放，报告触发输入、持锁位置和等待关系。

对于涉及共享数据的程序，**读到什么值会影响下一步执行哪条语句，线程的执行顺序又会影响读到什么值**。我们给每次待定的读取一个符号，让线程内的符号执行继续推进。等各线程都展开后，再用同一组事件时间约束读写、取锁、等待和通知。

## 1　从程序到 SMT 公式

设 $P$ 是程序，$B$ 是展开界限，$X$ 是入口参数，$\pi$ 是从程序开始到观察时刻为止的执行前缀。先把寻找等待环写成一个存在性问题。

$$
\exists X,\pi.\quad
\mathrm{Input}(X)\land \mathrm{Legal}_B(P,X,\pi)\land \mathrm{Cycle}(\pi)
$$

三个条件依次要求输入合法、各线程能按该顺序执行、此刻存在等待环。公式可满足（SAT）时，求解器给出一组输入和一段调度。公式不可满足（UNSAT）时，排除本次查询范围内的等待环。

同一组输入可以有多种调度。只要其中一种能形成环，就找到了死锁。环外的线程仍可继续运行。

### 1.1　符号执行给出每个事件的发生条件

每个线程都有独立的符号状态 $\langle \sigma,\mathrm{Next},\mathrm{Cond},E\rangle$。$\sigma$ 把变量映射到符号表达式，$\mathrm{Next}$ 指向下一条语句，$\mathrm{Cond}$ 记录当前路径条件，$E$ 保存已经生成的事件。所有线程共享同一组入口符号 $X$，Java 的 `int` 用 32 位位向量表示。

| 操作 | 状态如何变化 |
|---|---|
| 赋值 $x\gets e$ | 用当前环境求出表达式的符号值 $\sigma(e)$，更新 $x$ 的绑定 |
| 条件分支 $c$ | 真、假两条边的路径条件分别为 $\mathrm{Cond}\land\sigma(c)$ 和 $\mathrm{Cond}\land\neg\sigma(c)$ |
| 共享读取 $x\gets a$ | 记录读事件 $r$，用新符号 $v_r$ 绑定 $x$，后续表达式可以直接引用 $v_r$ |
| 共享写入 $a\gets e$ | 记录写事件 $w$ 和写入值 $\mathrm{val}(w)=\sigma(e)$，由事件顺序决定哪些读取能看到它 |
| 普通方法调用 | 在当前线程建立新栈帧，用实参的符号值初始化形参，返回时把结果传回调用者 |
| 线程启动 | `start()` 生成创建事件，为子线程建立独立的调用栈并传递捕获值。直接调用 `run()` 按普通方法调用处理 |
| 同步操作 | 记录事件 $e$、所属线程和操作对象，把到达该处所需的条件记为守卫 $g_e$ |

符号执行给出每个线程内部的事件顺序。SMT 在这些局部顺序的约束下选择线程之间的交错。

### 1.2　事件时间给出合法调度

把观察时刻固定为 $H=0$。给每个事件 $e$ 一个整数时间 $\tau_e$。负数表示已经完成，正数是尚未完成的占位值。对每个存活线程，把此刻**下一条应执行、尚未完成的操作**称为前沿。

令 $p_e$ 为同线程中上一个守卫为真的事件时间。首个事件用线程启动时间，主线程从最早的虚拟时刻开始，尚未启动或已退出的线程取 0。用 $d_e$ 表示事件已完成，$f_e$ 表示事件位于前沿。

$$
\begin{aligned}
d_e &\iff \tau_e<0\\
d_e &\Rightarrow g_e\land p_e<\tau_e\\
f_e &\iff g_e\land p_e<0\land\neg d_e
\end{aligned}
$$

第二行要求每个已完成事件的守卫成立，且前一事件更早完成。这样，每个线程已完成的事件就构成一段连续前缀。第三行选出紧接在这段前缀后的第一个有效事件。

**线程生命周期。** 子线程的启动时间等于对应 `start()` 完成的时间。对已经启动的目标线程 $j$，`join(j)` 成功返回要求 $\tau_{\mathrm{exit}(j)}<\tau_{\mathrm{join}(j)}<0$。在目标启动前执行的 `join` 直接返回。

**锁互斥。** 成功取锁事件 $e$ 的持有区间从 $\tau_e$ 开始，终点 $u_e$ 是对应释放的时间。若到 $H$ 仍然持锁，则 $u_e=0$。同一把锁的两次获取 $e,h$ 必须满足
$$
d_e\land d_h\Rightarrow (u_e<\tau_h)\lor(u_h<\tau_e).
$$

锁由对象身份和锁的种类共同确定，同一对象的内置监视器与显式锁各自独立。`synchronized` 和 `ReentrantLock` 都按线程记录重入深度。普通加锁和解锁只在深度从 0 变为 1、从 1 变为 0 时产生事件。同一线程再次进入同一监视器只增加深度。

**事件排序。** 同一线程的操作、线程间的同步操作以及冲突的读写都要满足相应的先后关系。彼此独立的事件可以同刻，解码时按线程编号排出重放顺序。

### 1.3　把循环等待写成布尔公式

在 $H$ 处，满足下列任一条件就连一条从 $i$ 到 $j$ 的等待边 $W_{ij}$。

- $i$ 的前沿要取得另一线程 $j$ 持有的锁。申请锁和收到通知后重新取锁都适用。
- $i$ 的前沿是 `join(j)`，且 $j$ 仍存活。这条规则也覆盖线程等待自己结束的情况。

给每个线程一个布尔变量 $m_i$。当 $m_i$ 为真时，选中线程 $i$。求解器要选出至少一个线程，并保证每个选中的线程都在等待另一个选中线程或它自己。

$$
\mathrm{Cycle}(\pi)\iff \exists \mathbf{m}.\quad
\left(\bigvee_i m_i\right)
\land
\bigwedge_i\left(m_i\Rightarrow\bigvee_j(W_{ij}\land m_j)\right)
$$

**为什么这就够了？** 从任一选中的线程出发，沿等待边一直走。集合有限，每一步又都有后继，所以必然再次遇到某个线程。两次遇到它之间的那段路径就是环。反过来，选中一个环上的所有线程，公式立即成立。

## 2　联合求解读值、通知与调度

### 2.1　用守卫合并分支

若两个分支在同一程序位置汇合，且堆、锁和线程状态相容，分析器用两个分支守卫的析取表示到达条件。设分支条件为 $c$，变量 $x$ 在真、假分支上的符号值分别为 $u,v$。合并后 $\sigma(x)=\mathrm{ite}(c,u,v)$，条件成立时取 $u$，否则取 $v$。

### 2.2　用最近一次写入确定读值

分析器采用**顺序一致性（SC）**。所有线程的读写与同步事件排在同一条时间线上。每次读取都返回此前同一地址最近一次写入的值。实例字段的地址由对象身份和字段签名组成，数组元素的地址由数组身份和下标组成。

对每个已完成的读 $r$，将该地址的初始值视为最早的一次写入 $w_0$。把所有能为 $r$ 提供值的写入放在集合 $S_r$ 中。

$$
S_r=\{w_0\}\cup\{w\mid d_w\land \tau_w<\tau_r\land \mathrm{addr}(w)=\mathrm{addr}(r)\}.
$$

用 $v_r$ 表示读到的值，用整数 $L_r$ 表示提供这个值的写入时间。最近写入必须同时满足两个条件。

$$
\begin{aligned}
&\bigvee_{w\in S_r}\bigl(L_r=\tau_w\land v_r=\mathrm{val}(w)\bigr)\\
&\bigwedge_{w\in S_r}\tau_w\le L_r
\end{aligned}
$$

第一行让时间和值来自同一次写入，第二行排除所有已被覆盖的旧值。实现把集合成员条件展开为布尔表达式，对每个候选写加入常数个约束。若同一位置有 $R$ 次读和 $W$ 次写，这部分公式的规模为 $O(R(W+1))$。

### 2.3　等待通知为何还要检查全局阻塞

线程在持有监视器时调用 `wait()`，会原子地加入该监视器的等待集并释放它的全部重入层，同时继续持有其他锁。`notify()` 从非空等待集中选择一人并移出，`notifyAll()` 移出所有人。等待集为空时，通知随即失效。被通知的线程要重新取得该监视器，恢复重入深度，才能继续执行。

对每次已发生的等待 $w$，用 $s_w$ 记录选中它的通知时刻，尚未收到通知时取 0。通知 $n$ 发出前，同一监视器的等待集中恰好包含满足 $\tau_w<\tau_n\le s_w$ 的等待。若 $n$ 选中了 $w$，就有 $s_w=\tau_n$。同一次等待至多被选中一次。线程成功拿回锁还要求 $s_w<\tau_{\mathrm{reacquire}}<0$，并满足锁互斥约束。

设 $q_i$ 表示线程 $i$ 仍在等待通知。此时通知者尚未确定，等待图中暂时不给它连边。收到通知后，若重新取锁受阻，就可以向锁持有者连边。分析器先查等待环，再检查是否至少有一人等待通知，且每个存活线程都已阻塞。

$$
\mathrm{Global}=
\left(\bigvee_i q_i\right)\land
\bigwedge_i\left(\mathrm{alive}_i\Rightarrow
\left(q_i\lor\bigvee_j W_{ij}\right)\right)
$$

把线程内顺序、线程生命周期、锁互斥和展开界限合称为 $\mathrm{Schedule}_B$，把所有最近写入约束记为 $\mathrm{SC}$，等待与通知配对约束记为 $\mathrm{Wake}$。给定程序和展开界限，令 $V$ 表示各次读取的值，$S$ 表示通知的选择。完整的求解目标为

$$
\exists X,\pi,V,S.\quad \mathrm{Input}\land\mathrm{Schedule}_B\land\mathrm{SC}\land\mathrm{Wake}
\land(\mathrm{Cycle}\lor\mathrm{Global}).
$$

### 2.4　SMT 公式有多长

固定一次展开，设 $N$ 为切片后保留的事件数，$D$ 为入口符号、分支守卫和值表达式的总规模。这里衡量的是交给 Z3 的公式大小，按表达式有向无环图（DAG）的节点和边计数。多个事件引用同一个表达式时，表达式本身只算一次，每次引用各算一条边。Java 的 `int` 固定为 32 位。

每个事件只需记录自己的时间、守卫和前沿条件。线程内顺序通过上一事件的时间逐步传递，这部分共需 $O(D+N)$。其余约束主要取决于需要配对的事件数。

| 配对 | 计数方式 | 每对需要检查的条件 |
|---|---|---|
| 锁申请 $K$ | 统计不同线程对同一把锁的申请对，包含收到通知后的重新取锁 | 持锁区间互斥，以及双方能否形成等待边 |
| 读与候选写 $C$ | 对每次读，累加裁剪后剩余的候选写数量 | 地址、先后顺序和最近写入时间 |
| 等待与通知 $Q$ | 统计同一监视器上来自不同线程的等待与通知对 | 通知时是否仍在等待集、是否被选中 |
| `join` 与目标线程 $J$ | 对每次 `join`，累加候选目标数 | 目标是否已启动、是否已退出 |

每对只增加常数个条件。有多个候选写时，一次读只需用同一个最近写入时间 $L_r$ 和各候选写比较。每次 `notify()` 用一个整数指定被选中的等待者。这样就省去了候选写之间、候选等待者之间的两两比较。检测等待环时复用等待边，每个线程再引入一个布尔变量 $m_i$。于是一次展开的公式规模满足

$$
\lvert\Phi\rvert = O(D+N+K+C+Q+J).
$$

若平均每个事件只参与常数次配对，公式规模为 $O(D+N)$。两个线程对同一把锁分别申请 $a$ 次和 $b$ 次，就需要比较 $ab$ 对，配对数可达二次量级。每个子线程都对应一个创建事件，因此线程数至多为 $N+1$，四类配对数都至多为二次量级。**单张事件图的公式规模上界为 $O(D+N^2)$。** 所有合法交错共用这份公式。

## 3　代码执行流程

Tai-e 从 Java 源码或类文件建立中间表示（IR）和控制流图（CFG）。[JavaEntry](analyzer/src/main/java/deadlock/frontend/taie/JavaEntry.java) 定位入口，[JavaParameters](analyzer/src/main/java/deadlock/frontend/taie/JavaParameters.java) 创建符号输入。标准 `main(String[] args)` 使用十进制整数参数，读取 `args.length` 时可一起求长度。课程式静态入口直接接受 `int` 和 `boolean` 参数。求解器由 JavaSMT 接入 Z3。

### 3.1　从 IR 到可重放的执行前缀

[Analyzer.analyze](analyzer/src/main/java/deadlock/Analyzer.java) 调用 [SmtEncoder.solveJava](analyzer/src/main/java/deadlock/smt/SmtEncoder.java)。一次调用中的所有查询共用输入约束和总时限。

1. **展开线程。** [JavaExpansion](analyzer/src/main/java/deadlock/frontend/taie/JavaExpansion.java) 沿各分支推进，遇到 `start()` 就为子线程登记新的任务。调用栈、循环次数和线程编号区分同一行代码的多次执行。相容的状态在汇合点合并，共享引用按候选对象展开，由读值选出实际调用的实现。
2. **反向切片。** [SharedGraph.slice](analyzer/src/main/java/deadlock/model/SharedGraph.java) 从同步、线程、循环和截断事件出发，反向追踪守卫和操作数。每保留一个读，就保留同一位置的候选写及其依赖，包含环外线程的写入。
3. **联合求解。** `SharedMemory`、`WaitSetEncoding` 与 `PrefixEncoding` 共用事件时间。数组先按对象合并候选写入，初步检查有解时再加入精确的下标约束。先查环，再查全局阻塞。若两者都无解，就检查纯等待循环能否再执行一轮。若能，按 $1,2,4,\ldots$ 增加展开深度并重建事件图，沿用同一时限。
4. **复核读值与同步。** [SharedReplay](analyzer/src/main/java/deadlock/replay/SharedReplay.java) 按候选顺序重算实际地址、最近写入、读值和分支，再交给 `JavaReplay` 检查锁、线程、通知匹配及每个阻塞位置。

### 3.2　不同路径上的线程如何区分

**一次展开中，每个生成的 `CREATE` 事件对应一个潜在线程实例。** 主线程为 `T0`。[JavaExpansion.start](analyzer/src/main/java/deadlock/frontend/taie/JavaExpansion.java) 每次展开一个有效的 `start()`，都会新建任务。[JavaRuntime.Task](analyzer/src/main/java/deadlock/frontend/taie/JavaRuntime.java) 用任务表的下一个下标作为 `tid`，记录父线程、`Thread` 对象和执行入口。子线程有独立的调用栈和持锁计数。每次重建事件图时重新编号。

- **同一行多次启动不同对象。** 通过循环或多次方法调用到达同一行，每次启动都分配新编号。父线程的 `CREATE` 事件用 `SourceSite` 记录启动位置、当前线程的调用点序列和累计进入普通循环体的次数。沿父线程逐级回溯可以还原创建链。
- **分支在启动前汇合。** 同一次方法调用内，两条路径到达同一位置，且循环进度、局部变量、锁、线程句柄、堆和类初始化状态相容时，可以合并。合并后只展开一次公共的 `start()`，捕获的标量差异由 $\mathrm{ite}$ 保留。若状态无法合并，即使启动位置相同，也会分别编号。
- **分支各自启动线程。** 两个分支各自生成带守卫的 `CREATE` 和独立编号。同一个 `Thread` 对象也能在互斥分支中对应多个候选编号。每条路径的句柄表 `handles` 记录对象与编号的对应关系，映射不同的状态保持分开。

设 $c_i$ 是启动子线程 $i$ 的事件，其启动时间为 $\mathrm{ite}(d_{c_i},\tau_{c_i},0)$。只有 $c_i$ 已完成，子线程才能执行。因此互斥分支中的两个候选实例至多有一个真正启动。其他线程对该对象调用 `join()` 时，求解器根据此前已完成的启动事件确定等待目标。线程数上限按主线程加上已完成的启动次数计算。

### 3.3　如何减少求解开销

- **合并后续相同的分支。** 调用帧、对象身份、锁和线程状态相容时，局部变量与私有对象的标量字段用条件表达式合并。后续代码只需展开一次。路径条件直接用布尔公式表示，已翻译的子表达式由同一张图上的其他事件复用。
- **先排除不可能的写入。** 沿线程内顺序和 `start()` 形成的先后关系，去掉必定晚于读取的写入。若读取前必定存在一次同地址写入，还可以排除比它更早的写入。父线程启动子线程后的写入仍需根据调度判断。
- **按锁对象配对。** 锁身份确定时，正向扫描维护每个线程的持锁状态，反向扫描记录下一次有效释放。只对不同线程持有同一把锁的区间建立互斥约束。
- **增量求解。** 在同一个 Z3 会话中保留公共约束，按需加入目标条件、数组下标和等待重试约束。对事件数较多的程序先检查较短的执行前缀。短前缀没有找到见证时，再检查完整界限。

### 3.4　分析时间如何增长

**符号执行。** 只考虑二选一的分支时，若一个线程的每条路径最多经过 $b$ 次分支，最多产生 $2^b$ 条路径。各次选择都可行且状态无法合并时，展开规模就可能随 $b$ 指数增长。合并路径会增加条件表达式，同时能让后续代码只展开一次。越早合并，节省的重复工作越多。

**切片与编码。** 设切片前的事件数和表达式规模分别为 $N_0,D_0$。反向切片按地址组织写入，每个相关表达式只需访问一次。在哈希表操作平均耗时为常数的条件下，切片耗时为 $O(N_0+D_0)$。

编码时还要扫描最终被排除的候选对。设 $h$ 为线程创建链的最大深度，判断一对读写的先后关系最多向上追溯 $h$ 层。按构造的公式节点、引用边和查表次数计，单张切片后事件图的编码开销上界为 $O(D+(h+1)N^2)$。固定线程创建深度后，上界简化为 $O(D+N^2)$。

**求解。** 公式长度决定了要交给求解器多少约束。求解器还要搜索输入、事件顺序、读值和通知选择，最坏情况下搜索时间可随选择数指数增长。纯等待循环的深度每轮翻倍，若从 1 加深到 $k$，共检查 $1+\log_2 k$ 个深度。各轮共用同一时限。

### 3.5　分析范围与返回值

分析按顺序一致性建模，面向无数据竞争的程序，支持 `synchronized` 代码块和方法、默认构造的 `ReentrantLock`、`Thread.start`、无限期 `join` 和监视器上的无限期等待与通知。静态字段、实例字段和一维数组可保存 `int`、`boolean`、`byte`、`short`、`char` 或对象引用。模型假定没有外部中断和虚假唤醒。

默认普通调用深度为 **4**，线程创建深度为 **3**，含主线程最多 **16** 个线程。普通循环按进入循环体计次，所有线程和调用合计最多 **7** 次。分析器对识别出的纯等待循环单独计数，这类循环只检查条件并调用 `wait`。命令行默认时限为 **30 秒**。

| 输出 | 判定依据 |
|---|---|
| `DEADLOCK` | 已重放一组触发输入和执行前缀，确认存在等待环 |
| `GLOBAL_BLOCKED` | 重放确认所有存活线程均已阻塞，至少一人仍在等待通知 |
| `NO_DEADLOCK_WITHIN_BOUNDS` | 已查完给定输入域和展开界限内的执行，目标状态均不可达 |
| `UNKNOWN` | 超时、重放失败、资源耗尽，或执行可到达未建模的操作 |

遇到展开边界或未建模的操作时，`CUT` 让该路径停下，保留此前的执行前缀。只有真正的等待操作能产生等待边。

## 4　项目文件组织

[third_party/Tai-e/](third_party/Tai-e/) 保存课程框架。[analyzer/](analyzer/) 是分析器模块，[build.gradle.kts](analyzer/build.gradle.kts) 管理构建、求解器依赖和测试任务，[deadlock.yml](analyzer/src/main/deadlock.yml) 注册 `deadlock` 及默认参数。

### 4.1　入口与前端

源码根目录为 [analyzer/src/main/java/](analyzer/src/main/java/)。下表列出包名和对应的 Java 文件名，省略 `.java` 后缀。

| 包或模块 | 文件与职责 |
|---|---|
| [pku](analyzer/src/main/java/pku/) | `DeadlockAnalysis` 从当前 Tai-e World 加载程序，执行分析并输出报告 |
| [deadlock](analyzer/src/main/java/deadlock/) | `Main` 解析命令，`CommandDeadline` 监督工作进程，`Analyzer` 调度求解与重放 |
| [deadlock.frontend](analyzer/src/main/java/deadlock/frontend/) | `JavaSource` 编译单文件。独立命令通过 [DeadlockWorldBuilder](analyzer/src/main/java/pascal/taie/frontend/java/DeadlockWorldBuilder.java) 加载应用类 |
| [deadlock.frontend.taie](analyzer/src/main/java/deadlock/frontend/taie/) | `TaiEFrontend` 读取程序，`JavaEntry` 解析入口，`JavaParameters` 建立输入域 |
| `deadlock.frontend.taie` 的执行状态 | `BytecodePreparation` 规范化字节码，`LoopEntries` 识别循环入口，`JavaFrame` 保存调用帧，`JavaHeap` 管理对象身份 |
| `deadlock.frontend.taie` 的符号执行 | `JavaExpansion` 展开线程并合并分支，`JavaDecisions` 记录异常路径的截断条件，`JavaRuntime` 解释调用和库方法 |
| `deadlock.frontend.taie` 的堆与引用 | `SharedHeap` 跟踪私有对象及其发布，`ReferenceChoices` 计算引用读取的候选对象 |

### 4.2　事件、求解与报告

以下包都位于 [deadlock/](analyzer/src/main/java/deadlock/) 下。

| 包 | 文件与职责 |
|---|---|
| [model](analyzer/src/main/java/deadlock/model/) | `Program` 封装入口和展开器，`Bounds` 定义界限，`Expr` 表示符号表达式，`SourceSite` 定位动态语句 |
| `model` 事件图 | `Event` 和 `EventGraph` 表示事件及线程顺序，`SharedGraph` 加入读写位置并切片，`Candidate` 保存候选输入和调度 |
| [smt](analyzer/src/main/java/deadlock/smt/) | `SmtEncoder` 管理查询，`JavaInts` 编码位向量，`SolverBatch` 在批量测试中复用求解上下文 |
| `smt` 展开控制 | `ExpansionChecks` 检查候选分支的可行性并管理等待深度 |
| `smt` 约束编码 | `PrefixEncoding` 编码调度和阻塞，`SharedMemory` 约束读取来源，`WaitSetEncoding` 匹配等待和通知 |
| [replay](analyzer/src/main/java/deadlock/replay/) 与 [report](analyzer/src/main/java/deadlock/report/) | `SharedReplay` 重算共享读写，`JavaReplay` 核对同步事件，`Report` 输出输入、源码位置和执行顺序 |

### 4.3　测试与实验

- [analyzer/src/test/](analyzer/src/test/) 下的 `pku/` 存放课程式输入程序，`java/` 存放 JUnit 测试、基准驱动和独立交错枚举器。
- [benchmarks/](benchmarks/) 下的 `java/`、`paired/`、`paths/` 和 `loops/` 检查路径与循环，`shared/`、`heap/` 和 `routing/` 检查共享读写，`wait/` 和 `protocols/` 检查通知协议。`jpf/` 存放 Java Pathfinder 对照，`results/` 保存逐项数据。
- [docs/talk/](docs/talk/) 中的 `demo.py` 运行示例，`check_results.py` 校验实验表。
- 早期 [Sync 模型](benchmarks/LEGACY.md) 仅用于回归测试。`MethodLowering` 转换指令。[expand/](analyzer/src/main/java/deadlock/expand/) 中的 `BoundedExpander` 按循环次数展开控制流，`SyncSlice` 删除无用的局部绑定。[symbolic/](analyzer/src/main/java/deadlock/symbolic/) 中的 `Value` 表示符号值，`EventGraphBuilder` 生成事件图。`ConcreteMachine` 执行具体指令，`WitnessChecker` 核对等待环。

## 5　实测结果

### 5.1　同一批公开程序上，能给出多少明确结论？

本工具、Java Pathfinder（JPF）和 CalFuzzer 的 iGoodlock 都测了[同一批 146 个公开入口](benchmarks/results/public/unified.tsv)。三方使用相同的字节码、参数和数据文件，在 Windows 上用 JDK 17 依次运行，堆上限为 512 MiB。判定实验对每个入口单独限时 30 秒。第 5.4 节另用复用 JVM 的方式测量完整分析耗时。本工具沿用默认界限，普通循环总预算为 7，调用深度为 4。

**明确率**是报告死锁或在搜索范围内未发现死锁的入口数除以全部入口数。等待环和全局阻塞都计为死锁。超时、内存不足和分析未完成的入口都计入未知。

| 工具 | 报告死锁 | 未发现死锁 | 未知 | 明确率 |
|---|---:|---:|---:|---:|
| 本工具 | 41 | 62 | 43 | 103/146（70.5%） |
| JPF | 49 | 65 | 32 | 114/146（78.1%） |

iGoodlock 根据第一条 JPF 执行轨迹上的加锁顺序寻找候选环。它在 146 项中**完成了 122 项（83.6%）**，其中 36 项有候选，86 项无候选，另有 24 项未完成。单条轨迹上找不到候选，其他调度仍可能死锁，因此这里单列候选生成的完成率。

本工具找到的 **35 个等待环和 6 个全局阻塞全部通过事件重放**。按来源拆分如下。

| 来源 | 入口 | 等待环 | 全局阻塞 | 界内未发现 | 未知 |
|---|---:|---:|---:|---:|---:|
| Java-Deadlocks | 54 | 23 | 1 | 12 | 18 |
| CalFuzzer tests | 54 | 9 | 0 | 35 | 10 |
| CalFuzzer src | 15 | 0 | 3 | 6 | 6 |
| UCLA Baseline | 13 | 3 | 1 | 6 | 3 |
| JPF examples | 10 | 0 | 1 | 3 | 6 |
| **合计** | **146** | **35** | **6** | **62** | **43** |

43 项未知中，29 项涉及库对象分配或库方法，7 项涉及线程启动或线程 API，7 项涉及浮点数、类型转换或多维数组。JPF 的 32 项未知中，10 项超时，5 项内存不足，16 项因异常中止，1 项未到达终态。

### 5.2　报出的死锁有多少是真的？已知的死锁能找到多少？

**精确率**等于正确报告数除以报告数，**召回率**等于正确报告数除以已知死锁数。已知死锁上返回未知也会降低召回率。对 iGoodlock，每个有候选环的入口计一次报告。

**公开程序用 JPF 的明确结论作参照。** 在全部 146 项中，双方都给出结论的有 97 项，仅本工具给出结论的有 6 项，仅 JPF 给出结论的有 17 项，双方都未知的有 26 项。双方共同判定的 97 项中，40 项都报告死锁，56 项都未发现死锁，1 项判定不同。

| 以 JPF 判定的 114 项为准 | 正确报告 | 误报 | 死锁判为阴性 | 死锁判为未知 | 精确率 | 召回率 |
|---|---:|---:|---:|---:|---:|---:|
| 本工具 | 40 | 0 | 1 | 8 | 40/40（100%） | 40/49（81.6%） |
| iGoodlock | 33 | 2 | 15 | 1 | 33/35（94.3%） | 33/49（67.3%） |

JPF 在 `jd-three` 上内存不足，在 `jd-simple` 上超时。因此，本工具在前者重放的三线程等待环和 iGoodlock 在后者生成的候选环都保留在报告总数中，单独列在评分范围外。

唯一的明确分歧是 `DiningPhil`。主线程先循环创建 6 把叉子，再循环启动 6 名哲学家。预算为 7 时，分析只展开到第一名哲学家启动。JPF 找到了 6 名哲学家各持一把叉子、等待下一把的执行。[将预算提高到 12](benchmarks/results/public/checks.tsv) 后，本工具也能重放这个六线程等待环。上表保留默认预算的结果。

**自建程序按预设答案评分。** 三方都运行了[同一批 292 组程序与固定输入](benchmarks/jpf/unified.tsv)。其中 58 组有等待环，11 组全局阻塞，223 组在界内无死锁。有了独立的预设答案，三种工具的精确率和召回率就可以直接比较。

| 工具 | 报告数 | 正确报告 | 误报 | 漏报 | 精确率 | 召回率 |
|---|---:|---:|---:|---:|---:|---:|
| 本工具 | 69 | 69 | 0 | 0 | 69/69（100%） | 69/69（100%） |
| JPF | 70 | 69 | 1 | 0 | 69/70（98.6%） | 69/69（100%） |
| iGoodlock | 16 | 13 | 3 | 56 | 13/16（81.3%） | 13/69（18.8%） |

本工具和 JPF 的明确率均为 292/292（100%），iGoodlock 完成了全部 292 项候选搜索。固定输入中，`VersionedRoute` 有 24 组死锁输入。主线程持锁等待子线程结束，子线程又需要这把锁。这个环由一次 `join` 和一次加锁组成，只看监视器的加锁顺序会漏掉这 24 组。

### 5.3　自建程序的正确性检查

[常规测试](analyzer/src/test/java/deadlock/)共 570 项，全部通过。下表按分析查询计数。每个程序可以先求解符号输入，再用多个固定输入复查。三组共 **3,085 次查询**，均与预期一致。

| 测试组 | 查询 | 等待环 | 界内未发现 | 核对方法 |
|---|---:|---:|---:|---|
| [线程、锁与输入](benchmarks/results/java-schedules.tsv) | 2,473 | 639 | 1,834 | 手写标签与独立交错穷举 |
| [共享标量](benchmarks/results/memory.tsv) | 516 | 276 | 240 | 穷举读写、同步和调度 |
| [共享数组](benchmarks/shared/README.md) | 96 | 50 | 46 | 枚举交错，在 JVM 中执行数组读写 |

[循环边界实验](benchmarks/results/java-loops-all.tsv)将 371 个程序分别代入 10 个输入和 0 至 7 共 8 档循环预算。每种编译方式各求解 29,680 次，并与 JVM 参考轨迹核对。纯字节码下有 25,840 项与参考一致，3,840 项因循环入口有歧义返回未知。在编译副本中标记循环入口后，29,680 项全部一致。[默认预算 7](benchmarks/results/java-loops.tsv) 的 3,710 项中，两种编译方式分别有 480 项和 0 项未知。

#### 固定输入中，JPF 为什么多报了一项？

在 [292 组固定输入](benchmarks/jpf/unified.tsv)中，双方有 291 项判定一致。唯一的分歧出现在 [TwinWake(13)](benchmarks/protocols/TwinWake.java)。我们的分析器在给定界限内未发现死锁，JPF 则报告死锁，两个线程都在等待通知。

在这个程序中，第三个线程拿到锁时，前两个线程已经在同一对象上等待。根据 [Java 语言规范 §17.2.2](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.2)，第一次 `notify()` 会立即从等待集中移出一个线程。第三个线程仍然持锁，刚被唤醒的线程还无法重新获取锁，因此第二次 `notify()` 只能选中另一个等待者。在真实 JVM 上运行 500 轮，三个线程每轮都正常结束。

[JPF 的执行轨迹](benchmarks/jpf/notify-audit.txt)显示，所测版本（`java-17` 分支，`6964d9b`）两次都选中了发通知的线程自己，等待集始终是 `[0, 1]`。这就解释了 JPF 为什么会误报死锁。

我们把程序精简为 `LostNotify`，让第三个到达的线程唤醒一个等待者，再由醒来的线程通知另一个等待者。JPF 在第一次通知后仍让两个线程留在等待集中，随后报告死锁。我们已将精简程序、运行命令和执行轨迹提交到 [Java Pathfinder 的 issue #691](https://github.com/javapathfinder/jpf-core/issues/691)。

### 5.4　复用 JVM 时，完整分析一次需要多久？

每组实验中，三个工具各用一个独立的 JVM 连续处理整组输入。**完整分析耗时**从调用工具入口开始，到输出报告为止，包含参数解析、字节码加载、分析和结果输出。iGoodlock 的时间包含 JPF 采集首条轨迹的开销。各工具先预热一轮，再按正序和逆序各测一轮。每项取两次测量的平均值，下表给出各组的中位数。

| 工具 | 公开程序（97 个入口） | 自建程序（292 组输入） |
|---|---:|---:|
| 本工具 | 54.6 ms | 66.8 ms |
| JPF | 105.7 ms | 357.6 ms |
| iGoodlock | 115.8 ms | 390.2 ms |

公开组从 146 个入口中选取本工具和 JPF 都有明确结论的 97 项，三种工具都在这 97 项上计时。iGoodlock 在其中 1 项返回未知，该次调用也计入统计。自建组全部参与计时。[两轮逐项记录](benchmarks/results/public/reused.tsv)和[计时汇总](benchmarks/results/reused.tsv)由[复测脚本](benchmarks/results/public/reuse.py)生成。

本工具的 JVM 运行 Tai-e 和分析器。Tai-e 加载被测程序的字节码，分析器在事件图上重放调度，无需执行被测程序的 `main`。JPF 也运行在宿主 JVM 中，由它模拟被测程序的执行并搜索线程调度。

[路径合并实验](benchmarks/paths/README.md)中，两个线程各自的路径数从 16 增至 100，路径组合从 256 种增至 10,000 种。合并后两次都只需编码 13 个事件。

## 6　运行方法与演示

### 6.1　从仓库根目录运行

使用 JDK 17，在仓库根目录打开 PowerShell。下列命令通过 Gradle Wrapper 构建并运行分析器，首次构建需要联网下载依赖。Linux 和 macOS 将 `.\gradlew.bat` 换成 `./gradlew`。

```powershell
.\gradlew.bat :analyzer:run --args="-cp <程序目录> -m <完整主类名> -a <分析配置> --output <报告路径>"
```

| 参数 | 用法 |
|---|---|
| `-cp` | 指向 Java 源码或编译后类文件的包根目录 |
| `-m` | 指定包含 `main(String[] args)` 的完整类名。课程式静态入口改用 `--input-classes <类名>` |
| `-a` | 用 `deadlock` 启动分析。在分析名后用 `=arg-count:N` 指定命令行整数个数 |
| `--output` | 将完整报告写入指定文件。终端也会打印分析结果 |

对标准 `main`，`arg-count` 只指定参数个数。程序通过 `Integer.parseInt(args[i])` 读取整数，具体值由求解器搜索。课程式入口的参数个数由方法签名确定。

以下输出节选自实际报告。`Input values` 给出触发输入，`replay OK` 表示重放通过。负数标出已完成事件的先后顺序，`H` 标出观察时刻的阻塞位置。

### 6.2　演示一　求出触发等待环的两个整数

[NumericArgs.java](analyzer/src/test/pku/NumericArgs.java) 的主线程持有 `gate` 时启动子线程。主线程在 `x == 17` 时等待子线程退出，子线程在 `y == x + 1` 时申请 `gate`。

```powershell
.\gradlew.bat :analyzer:run --args="-cp analyzer/src/test/pku -m NumericArgs -a deadlock=arg-count:2 --output build/numeric-args.txt"
```

```text
DEADLOCK  <NumericArgs: void main(java.lang.String[])>
Input: args[0]=17, args[1]=18  H=0  replay OK
Input values: 17 18
  -2  T0  REQUIRE(monitor #5)  <NumericArgs: void main(java.lang.String[])>:10 ir=15
  -1  T0  CREATE(T1) <NumericArgs: void lambda$main$0(int,int,java.lang.Object)>  <NumericArgs: void main(java.lang.String[])>:11 ir=16
   H  T0  JOIN(T1)  <NumericArgs: void main(java.lang.String[])>:12 ir=19  -> T1
   H  T1  REQUIRE(monitor #5)  <NumericArgs: void lambda$main$0(int,int,java.lang.Object)>:8 ir=3  -> T0 acquired at <NumericArgs: void main(java.lang.String[])>:10 ir=15
Cycle: T0 --join--> T1 --monitor #5--> T0
```

输入 **`17 18`** 时，主线程 `T0` 在第 10 行取得锁，在第 12 行等待 `T1` 退出。`T1` 在第 8 行申请同一把锁。最后一行的两条箭头分别对应 `join` 和取锁，构成等待环。

### 6.3　演示二　收到通知后再次等待

[MesaRetry.java](benchmarks/wait/MesaRetry.java) 的主线程在 `count == 0` 时调用 `wait()`。子线程把 `count` 写成 1 并发出通知，随后根据输入决定是否在解锁前将它减回 0。

```powershell
.\gradlew.bat :analyzer:run --args="-cp benchmarks/wait -m MesaRetry -a deadlock=arg-count:1 --output build/mesa-retry.txt"
```

```text
GLOBAL_BLOCKED  <MesaRetry: void main(java.lang.String[])>
Input: args[0]=73  H=0  replay OK
Input values: 73
 -11  T0  WAIT(monitor #4) e3  <MesaRetry: void main(java.lang.String[])>:16 ir=13
  -8  T1  NOTIFY(monitor #4) e17 -> woke T0 (wait e3)  <MesaRetry: void lambda$main$0(MesaRetry,int)>:10 ir=3
  -6  T1  WRITE e19 <MesaRetry: int count>#4 = 0  <MesaRetry: void lambda$main$0(MesaRetry,int)>:11 ir=8
  -4  T0  REACQUIRE(monitor #4)  <MesaRetry: void main(java.lang.String[])>:16 ir=13
  -3  T0  READ e5 <MesaRetry: int count>#4 = 0 from e19  <MesaRetry: void main(java.lang.String[])>:16 ir=11
  -2  T0  WAIT(monitor #4) e6  <MesaRetry: void main(java.lang.String[])>:16 ir=13
  -1  T1  EXIT  <MesaRetry: void lambda$main$0(MesaRetry,int)>:13 ir=14
Global blockage: all 1 live threads blocked
   H  T0  REACQUIRE(monitor #4)  <MesaRetry: void main(java.lang.String[])>:16 ir=13  -> wait e6 still awaiting notification
```

输入 **`73`** 时，`T1` 发出通知，唤醒了正在等待的 `T0`。`T0` 重新取得锁后，`from e19` 表明它读到的是 `T1` 解锁前写回的 0。于是 `T0` 再次等待，`T1` 随后退出。此时唯一存活的线程仍在等通知，分析器报告 `GLOBAL_BLOCKED`。
