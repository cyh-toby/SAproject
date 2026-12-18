# 等待与通知的外部基准复测

本表记录[加入整次命令时限前的版本](https://github.com/cyh-toby/SAproject/tree/ffa8ba133e8d7c0edd3bba2dfc2a4563e4cfad29)。当时的 30 秒仅约束 SMT 会话。当前命令还计入编译、加载和重放，并为每次分析启动独立工作进程。两版耗时口径不同。

[逐入口数据](../results/wait-external.tsv)沿用[上次共享堆实验](../results/heap-external.tsv)的 146 个原始 `main`。增加监视器等待与通知后，共享版有 **12 项从 `UNKNOWN` 变为确定结论**，其中 6 项全局阻塞，6 项在界限内未发现死锁。轻量版逐项状态和环长保持不变。

|模式|等待环 `DEADLOCK`|全局阻塞 `GLOBAL_BLOCKED`|界限内未发现死锁|`UNKNOWN`|
|---|---:|---:|---:|---:|
|轻量版，改动前后|39|0|48|59|
|原共享版|39|0|51|56|
|新共享版|39|6|57|44|

`kind=method` 的 4 行来自同一程序的额外入口，单独统计。`NO_DEADLOCK_WITHIN_BOUNDS` 只适用于给定模型和界限。`GLOBAL_BLOCKED` 表示所有活跃线程都无法推进，至少一个线程仍在等通知，无需形成锁依赖环。所有报告等待环或全局阻塞的结果都通过了事件重放。

## 哪些结果在假设内

旧共享版有 13 个入口因调用 `Object.wait`、`notify` 或 `notifyAll` 截断。其余 133 项标为 `non-target`，共享版的状态和环长全部不变。有些程序会先碰到其他限制，所以这个筛选不能用来推断源码中有没有等待调用。

|数据中的分类|原始入口|新共享版|本轮 JPF|
|---|---|---|---|
|`drf-candidate`|Java-Deadlocks ThreadCrazyness、CalFuzzer BoundedBuffer、NestedMonitor|3 项全局阻塞|3 项死锁|
|`drf-candidate`|CalFuzzer Philo|1 项 SMT 超时|搜索结束，未发现死锁|
|`no-notifier`|UCLA Infinite|1 项全局阻塞|1 项死锁|
|`conditional-drf`|CalFuzzer TestAtomicity3、TestRace8、TestRace9|3 项界限内未发现死锁|3 项未发现死锁|
|`sc-only`|CalFuzzer RAX START、JPF oldclassic|2 项全局阻塞|未纳入|
|`sc-only`|CalFuzzer TestAtomicity4、TestRace10、TestRace11|3 项界限内未发现死锁|未纳入|

分析采用顺序一致的共享内存，排除外部中断、超时唤醒和虚假唤醒，忽略打印的环境行为。`drf-candidate` 是人工检查源码得到的无数据竞争候选。`conditional-drf` 中的程序用 `if` 检查条件，排除虚假唤醒和中断后才能依赖通知者释放锁、等待者重新取得锁所建立的访问顺序。5 个 `sc-only` 样例中，前两项对共享事件计数器的读取与修改没有统一加锁，后三项的 `x++` 可能竞争。它们只作为 SC 压力测试，不能用其结果概括 Java 内存模型下的全部执行。

### 见证核对

- [ThreadCrazyness](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/ThreadCrazyness/src/deadlockExamples/Test.java) 的 `main` 只调用 `m1`。子线程先发出无接收者的通知并退出，主线程随后进入等待。[UCLA Infinite](https://github.com/ucla-pls/baseline/blob/9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91/src/edu/ucla/pls/baseline/Infinite.java) 只有一个线程，执行第一次等待后已没有通知者。
- [NestedMonitor](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/jpf_test_cases/nestedmonitors/NestedMonitor.java) 的消费者在 [`full.down()`](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/jpf_test_cases/nestedmonitors/Semaphore.java) 中等待。它释放 `full` 的监视器，仍持有外层 `Buffer`，两个生产者都进不了 `put`。见证包含 3 次普通循环进入和 1 次等待。
- [BoundedBuffer](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/jpf_test_cases/boundedbuffer) 的容量为 1。两个生产者各生产两次，一个消费者只消费两次。此次见证包含 6 次普通循环进入、3 次等待、5 次 `notify` 和 2 次重新获取监视器。最终缓冲区已满，最后一个生产者等不到消费者。JPF 也报告一个生产者停在 `Buffer.put`。
- [Philo](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks/philo/Philo.java) 在普通循环预算 12、纯等待深度 1 时，切片后仍有 355 个潜在事件。分析器报告 SMT 超过 30 秒，整次调用耗时 32.13 秒。JPF 搜索了 7,831 个新状态后正常结束。表中保留分析器自己的 `UNKNOWN`。

同一份 ThreadCrazyness 源码另测了 4 个静态方法。`m2` 由主线程过早通知，`m3` 先持锁再启动通知者，`m4` 不调用等待或通知。`m3_1` 尤其值得注意，源码注释将它标为安全，但主线程在第 93 行对 `a` 等待时仍持有 `b`，通知者在第 84 行进不了 `synchronized (b)`。JPF 给出了相同的两处阻塞位置。新共享版对 `m2`、`m3_1` 报告全局阻塞，对 `m3`、`m4` 在界限内未发现死锁。旧共享版和两次轻量版均仅能确定 `m4`。

## JPF 对照的范围

`jpf_source` 区分三批测量。主表中共有 76 个入口能取得明确的默认 JPF 结论，72 个同时有明确的共享版结果，二者在这 72 项上一致。仅看本次新增的对照，8 个原始入口中有 7 个双方都给出了明确结论且一致，剩余 1 个为 Philo。4 个附加方法全部一致。**不能由此推算所有 146 个入口的准确率。**

|`jpf_source`|主表数量|来源|
|---|---:|---|
|`wait`|8|本轮独立验证，另有 4 个 `kind=method`，复跑两次结论和新状态数相同|
|`heap`|5|[上次共享堆实验](../results/heap-external.tsv)保留的结果|
|`historical`|67|更早外部实验的默认 JPF 搜索，含 3 个 `UNKNOWN` 和 1 个 `TIMEOUT`|
|`-`|66|没有可用的默认搜索结果|

`jpf_guided` 另列历史定制搜索，未替换默认输出。只在计算 `shared_jpf_match` 时把等待环和全局阻塞都对应到 JPF 的死锁。`jpf_new_states` 为访问的新状态数，找到反例可以提前结束。JPF 未使用本工具的普通循环预算。`-` 表示未测量或不适用。

## 复现方法

### 源码和编译

使用 Windows、Temurin 17.0.20.1+1、Python 3.10.11。本轮复用上次已编译的类目录，目标源码和字节码没有改写。复建时取以下公开提交，按 `source_paths` 查找相对路径。`|` 分隔多个文件，`id` 区分不同项目中的同名类。

|来源|原始 main|固定提交|
|---|---:|---|
|Java-Deadlocks|54|[a6a2435](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062)|
|CalFuzzer test|54|[4cab1bc](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b/test/benchmarks/testcases)|
|CalFuzzer src|15|[4cab1bc](https://github.com/ksen007/calfuzzer/tree/4cab1bc162faf17e950027937071a3c19c318a9b/src/benchmarks)|
|UCLA baseline|13|[9bebeb7](https://github.com/ucla-pls/baseline/tree/9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91)|
|JPF examples|10|[c517709](https://github.com/javapathfinder/jpf-core/tree/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/examples)|

原编译选项为 `javac -proc:none -g --release 17 -encoding UTF-8`。给 `-sourcepath` 传对应项目的 `src`、CalFuzzer 的 `test` 或 JPF 的 `src/examples`。Java-Deadlocks、CalFuzzer test 与 UCLA 共 121 个入口分别编译到独立目录，避免同名类覆盖。CalFuzzer 的 `CyclicDemo` 和 `TestRace12` 编译时需要上游 `lib/junit-4.7.jar` 和 `classes` 来解析导入。CalFuzzer src 与 JPF examples 各自共用一份类目录，两组共 25 个入口。

### 静态分析

旧版为 [f338378](https://github.com/cyh-toby/SAproject/tree/f3383781bbdba721bc83aa143dd68f2873c9be4f)。旧版 146 项沿用同批测量，已逐行核对参数、入口和状态。旧版 4 个附加方法使用该版冻结的分析器重新查询。本轮新版两模式全部重跑。测量时含依赖 JAR 的 SHA-256 为 `676d9fddd8f91be5cf3a491d7675429e694e494e18061f0c89f8d988db38433a`。此后仅更新了命令行和分析注册表的说明文字，重新打包的散列值会改变。

下列 PowerShell 从仓库根目录复测一个条目。先把 `$classes` 设为该条目的编译目录。`$row.id` 可换成表中其他编号，方法入口采用完整签名。两个模式的差别是共享版传入 `--shared`。

```powershell
.\gradlew.bat fatJar
$table = Import-Csv benchmarks/results/wait-external.tsv -Delimiter "`t"
$row = $table | Where-Object id -eq 'cal-src-NestedMonitor'
$entry = $row.entry
if ($row.kind -eq 'method') {
    $entry = "<$($row.entry): void $($row.method)()>"
}
$vm = @('-Xmx768m', '-XX:TieredStopAtLevel=1', '-XX:ActiveProcessorCount=2',
        '-Duser.language=en', '-Dfile.encoding=UTF-8',
        '-Djava.library.path=analyzer/build/smt-native',
        '-cp', 'analyzer/build/tai-e-deadlock.jar', 'deadlock.Main')
$query = @('analyze', $classes, $entry, '--arg-count', $row.argc,
           '--max-iterations', '12', '--max-call-depth', $row.depth,
           '--timeout-ms', '30000')
java @vm @query
java @vm @query --shared
```

`depth` 为普通调用深度，取 4、8 或 10。线程深度和线程数上限分别为 3 和 16。143 个原始入口用零个参数，2 个用一个，1 个用两个。文件驱动等超出假设的入口只做覆盖回归。总普通循环预算为 12，纯等待循环按需加深。`ring` 和 `blocked` 为新版共享版的环长、全局阻塞时的活线程数。`wait`、`notify`、`notify_all`、`reacquire`、`iterations_used` 对应实际重放前缀中的事件数。没有见证时这些列填 0。

本次批量测量对 `deadlock.Main.main` 用 `System.nanoTime` 包围计时，包含前端加载和生成报告，排除 JVM 启动。BoundedBuffer、NestedMonitor、Philo、START、oldclassic 分别使用独立进程，各有 75 秒外层保护，其余同模式的 141 项共用一个进程，附加方法另起进程。本次无外层进程超时。旧版主要共用 JVM，预热情况不同。`*_ms` 为单次测量，只用于定位开销。环见证需有非空 `Cycle`，全局阻塞见证需有正数个活线程和等待通知的线程，两者都要求 `replay OK`。

### 本轮独立对照

仅对 `jpf_source=wait` 的 12 个入口做本轮 JPF 搜索。它们经过人工源码检查，在给定假设下状态有限。使用 [jpf-core 的 java-17 版 6964d9b](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)，按 [`build_jpf`](../jpf/compare.py) 构建，`$jpf` 指向生成了 `site.properties` 的目录。`$target` 为目标类名。对额外的方法，先编译仅含 `public static void main(String[] argv) throws Exception { deadlockExamples.Test.m3_1(); }` 这类转调的适配类，替换相应方法名，给 `$target` 传适配类名，将适配类目录附加到 `$classes`。目标字节码仅传给 JPF 的 `+classpath`，宿主 JVM 不直接运行目标程序。

```powershell
java -Xmx512m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -cp "$jpf/build/main" gov.nasa.jpf.JPF "+site=$jpf/site.properties" "+jpf-core.classpath=$jpf/build/classes;$jpf/build/classes/modules" "+classpath=$classes" $target
```

JPF 采用默认搜索和 45 秒进程保护。核对 `search finished`、`constraints=0`、新状态数为正，并要求 `NotDeadlockedProperty` 明确报告死锁，或无错误且存在正常终态。`jpf_process_ms` 为第二轮整个进程耗时，包含启动和退出，因此与分析器计时的口径不同。
