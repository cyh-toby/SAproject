# 用 ReadyJoin 讲清符号执行和 SMT

[现场演示 02、03](README.md) · [完整算法与代码索引](../../Report.md) · [原程序](../../benchmarks/shared/ReadyJoin.java) · [移动写入后的程序](../../benchmarks/shared/ReadyAfterJoin.java)

![从 Java 到死锁见证](figures/paths.svg)

## 先看两条等待边

主线程 T0 进入 `synchronized (gate)` 后执行三步。工作线程 T1 读取 `volatile` 字段 `ready`，只在条件成立时进入同一临界区。

| T0 持有 `gate` | T1 的任务 |
|---|---|
| `worker.start()` | 读取 `ready` |
| `ready = x == 17` | 若 `ready && y == 18`，申请 `gate` |
| `worker.join()` | 任务执行完毕后退出 |

表中每列各自按程序顺序执行。要在时刻 $H$ 形成环，T0 必须停在 `join` 上等待 T1 退出，T1 必须停在申请 `gate` 的位置等待 T0 释放锁。关键问题是 **T1 走得到申请锁的那一行吗？**

## 符号执行先保留读值

记输入为 $x,y$，T1 读到的布尔值为 $r$。T0 的写事件记为 $W$，T1 的读事件记为 $R$。符号执行分别生成各线程的事件，把到达事件的条件作为守卫。

$$
\operatorname{value}(W)=(x=17)
\qquad
\operatorname{guard}(\text{T1 申请 gate})=r\land(y=18)
$$

即便 T0 的执行次序还没选定，T1 也能带着 $r$ 继续分析。若两个分支回到同一指令，线程句柄、持锁状态、对象引用和发布关系一致，兼容的标量可以合成条件表达式。例如 `if (c) a=3; else a=7;` 在汇合处只需保留 $a=\operatorname{ite}(c,3,7)$。

## SMT 将读值与时间联系起来

顺序一致性要求读到同一位置最近一次已发生的写。这里 `ready` 初值为 `false`，程序中只有一次赋值。设 $t_E$ 为事件 $E$ 在调度中的位置，针对到达阻塞点的执行，有

$$
r \iff (t_W<t_R)\land(x=17).
$$

结合申请 `gate` 的守卫、`start` 和 `join` 的顺序，可得到一条满足所有约束的执行。

$$
x=17,\quad y=18,\quad
t_{\mathrm{lock}}<t_{\mathrm{start}}<t_W<t_R<H
$$

![报告中的执行前缀与阻塞点](figures/ready-join.svg)

在输出里找到 `READ` 末端的 `from e…`，用事件编号回查 `WRITE`。`H` 之前的事件都已完成，`H` 上的两项是各自正在等待的操作。`Cycle` 将这两条边首尾相连。

## 移动一行，为什么就能排除死锁？

[ReadyAfterJoin](../../benchmarks/shared/ReadyAfterJoin.java) 把 $W$ 移到了 `worker.join()` 后。只有 T1 已退出，T0 才能从 `join` 返回并完成这次写入。对于能执行到 $W$ 的调度，必有

$$
t_R < t_{\mathrm{exit}(T1)} < t_{\mathrm{join\ return}} < t_W .
$$

若 T0 仍阻塞在 `join`，这次写入尚未发生。两种情况下 $R$ 都读到 `false`，T1 都跳过加锁。

## 换成条件等待会怎样？

[现场演示 04](../../benchmarks/wait/MesaRetry.java) 中，主线程执行 `while (gate.count == 0) gate.wait()`。输入为 `73` 时，通知线程把计数写为 1，执行 `notify`，随后在同一临界区内把计数减回 0。主线程重新取得锁时看到 0，再次等待，此时通知线程已经退出。

这次只剩一名存活线程，已经没有线程能发出下一次通知。报告使用 `GLOBAL_BLOCKED` 表示所有存活线程都被阻塞，用 `DEADLOCK` 表示找到了等待环。两类见证都要重放成功。分析采用无中断、无定时等待、无虚假唤醒的模型。
