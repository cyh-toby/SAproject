# 直接分析原版 Java 程序

使用项目的 Tai-e 分析 [pku.DeadlockAnalysis](../analyzer/src/main/java/pku/DeadlockAnalysis.java) 对 [Java-Deadlocks](https://github.com/abelunibo/Java-Deadlocks/tree/a6a24359e7a337c870400dfa3a7bf000e399f062) 的 14 个入口和 [JPF DiningPhil](https://github.com/javapathfinder/jpf-core/blob/c517709377c52fc91f04544fa8e3c2eaed9b3341/src/examples/DiningPhil.java) 做了直接测试。每个源文件单独放入与包名一致的目录。只编译和分析，未执行被测程序，未改源码或插入任何同步标记。

[逐例结果](results/java-upstream.tsv)中的 Git 版本、路径、原始文件 SHA-256 和入口签名均与[上次兼容性测试](results/upstream.tsv)的 15 个 original 记录一致。这批小程序在引入 Java 前端前全部为 UNKNOWN。本次有 **11 个可重放的等待环，4 个界内无环**。这是对指定入口的运行记录，不能推导出对任意 Java 并发程序的准确率。

| 入口标识 | 结果 | 关键行为 |
|---|---|---|
| classic、chord、arrayLoop、network | 两线程环 | 对象别名、静态字段、数组循环、递归分配 |
| arrayJoin、lockJoin | 两线程环 | 父线程持锁并等待需要该锁的子线程 |
| classLock | 两线程环 | 静态同步方法的类锁与对象锁顺序相反 |
| phases、threeForks | 三线程环 | 不同阶段交错、三个哲学家首轮竞争 |
| joinSelf | 单线程环 | 入口线程调用 `Thread.currentThread().join()` |
| sixForks | 六线程环 | 默认六席，每个工人持有左叉并等待右叉 |
| guard、serial、reentrant、startInside | 界内无环 | 外锁保护、先等待再启动、同一监视器重入、持有两锁后才启动 |

## 实验边界

- 为保持与历史记录相同的测试条件，脚本对 14 个标准 `main(String[])` 显式指定 `arg-count:0`，其中 DiningPhil 使用默认六席。直接使用分析器时可以让参数保持符号化。startInside 沿用 [ThreadCrazyness.Test.m4](https://github.com/abelunibo/Java-Deadlocks/blob/a6a24359e7a337c870400dfa3a7bf000e399f062/ThreadCrazyness/src/deadlockExamples/Test.java) 静态入口。该类的 main 调用另一个涉及 wait/notify 的方法，不包含在这 15 次运行内。
- 调用深度 4、线程深度 3、最多 16 个线程，统一设置全局循环预算 12，求解器会话限时 30 秒。DiningPhil 先用 6 次入体创建餐叉，再用 6 次启动线程。默认预算 7 无法看见全部工人。
- 采用 [README 中的 Java 语义](../README.md#支持范围)，包括正常控制台输出、无异步中断和可确定对象身份。报告的环经过独立的并发事件重放，重放以静态前端展开的局部轨迹为依据。
- [原生 Java 基准](README.md)另用独立穷举器检查生成程序，并用 JPF 对照手写程序的给定输入。本文的上游兼容性数据单独记录。

## 复现

在项目根目录运行下列 PowerShell 命令。两个 Git 仓库只需包含 [probe.py](probe.py) 指定版本的对象，已有本地仓库时直接换成对应路径。

```powershell
git clone --no-checkout https://github.com/abelunibo/Java-Deadlocks.git build/java-deadlocks
git clone --no-checkout https://github.com/javapathfinder/jpf-core.git build/jpf-core
.\gradlew.bat fatJar
python benchmarks/probe.py --jd build/java-deadlocks --jpf build/jpf-core --lab-jar analyzer/build/tai-e-deadlock.jar --max-iterations 12
```

[脚本](probe.py) 使用 `-a "deadlock=max-iterations:12;arg-count:0"`，对特殊入口改用 `-a "deadlock=max-iterations:12;entry:m4"`，并校验实际入口、预算和阳性重放。生成文件位于 `analyzer/build/benchmarks/java-upstream.tsv`。只想试用检测器时，直接使用[项目自带的输入](../analyzer/src/test/pku/)即可。

## 共享版复测

对上面的 15 个原始入口使用相同源码、预算和命令行设置，在 `probe.py` 命令末尾附加 `--shared` 可以改用 `-a deadlock-shared`。

```powershell
python -B benchmarks/probe.py --jd build/java-deadlocks --jpf build/jpf-core --lab-jar analyzer/build/tai-e-deadlock.jar --max-iterations 12 --shared
```

本次生成的 `analyzer/build/benchmarks/shared-java-upstream.tsv` 与[原版记录](results/java-upstream.tsv)逐字节一致，含 11 个可重放的等待环和 4 个界内无环。六席 DiningPhil 用静态字段存放人数，共享版在没有并发改写时传播其初始化值。这组是兼容性复测。针对共享状态本身的差分结果见[专项验证](shared/README.md)。

## 从原版 DiningPhil 求出触发输入

另做一项独立实验。对同一版本的 `DiningPhil.java` 只指定有一个命令行参数，让程序通过 `Integer.parseInt(args[0])` 读取哲学家人数。显式采用历史全局循环预算 4，SMT 求得 **`args[0]=2`**。两次入体分配餐叉，另两次创建线程。两个线程可以各自持有左叉并等待对方的叉，报告给出两线程等待环且重放通过。固定输入为 1 时只有一个线程，两次进入同一个监视器可重入，结果为界内无环。固定为 2 时再次得到两线程环。

使用前面克隆的仓库，从指定提交中单独取出源文件即可复现。

```powershell
git -C build/jpf-core archive --format=zip --output=../dining.zip c517709377c52fc91f04544fa8e3c2eaed9b3341 src/examples/DiningPhil.java
Expand-Archive build/dining.zip build/dining -Force
.\gradlew.bat installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
$file = 'build/dining/src/examples/DiningPhil.java'
& $cli analyze $file --max-iterations 4 --arg-count 1
& $cli analyze $file --max-iterations 4 --arg-count 1 --input 0=1
& $cli analyze $file --max-iterations 4 --arg-count 1 --input 0=2
& $cli analyze $file --shared --max-iterations 4 --arg-count 1
```

共享版同样求得 `args[0]=2`。它将线程启动前的标量赋值传播到建表循环和取叉下标，对引用数组的各个候选下标增量检查可行性。在循环预算 4 下，这个例子从 35 个潜在线程、309 个事件缩减为 5 个潜在线程、68 个事件。潜在线程包含互斥分支，见证中只有两个哲学家进入等待环。
