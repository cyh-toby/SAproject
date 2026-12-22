# 用 Java Pathfinder 独立核对具体输入

我们把 7 组原生 Java 基准编译成字节码，给本项目和 Java Pathfinder（JPF）传入相同的参数。对 292 个不同的程序与输入组合，分析器的判定全部符合预期，其中 291 项与 JPF 一致。唯一的分歧来自 `TwinWake(13)` 中对两名等待者连续调用 `notify()` 的处理。

[三方逐项结果](unified.tsv)在相同的 292 组输入上加入了 iGoodlock 的首条轨迹候选。[判定实验](../results/comparison.tsv)对每组输入单独启动 JVM，时限为 30 秒。[计时实验](../results/reused.tsv)复用各自的 JVM，测量从工具入口调用到报告输出的完整耗时。复现步骤见[三方实验说明](../results/public/README.md)。

## JPF 与本工具的分组核对

表中的有环、全局阻塞和无环分别对应分析器的 `DEADLOCK`、`GLOBAL_BLOCKED` 和 `NO_DEADLOCK_WITHIN_BOUNDS`。[汇总表](../results/jpf.tsv)同时记录了每组查询的数量、与预期一致的项数及分析器 JAR 的 SHA-256。每组的明细列出了具体参数、两边的结论和 JPF 探索的新状态数。

| 基准 | 有环 | 全局阻塞 | 无环 | 与 JPF 一致 | 新状态数 | 明细 |
|---|---:|---:|---:|---:|---:|---|
| [手写 Java 程序](../java/README.md) | 14 | 0 | 41 | 55 / 55 | 14,920 | [结果](results.tsv) |
| [全局变量](../shared/README.md) | 3 | 0 | 8 | 11 / 11 | 575 | [结果](shared.tsv) |
| [可变共享堆](../heap/README.md) | 8 | 0 | 24 | 32 / 32 | 613 | [结果](heap.tsv) |
| [等待与通知](../wait/README.md) | 3 | 5 | 24 | 32 / 32 | 1,024 | [结果](wait.tsv) |
| [双参数与成对反例](../paired/README.md) | 4 | 0 | 22 | 26 / 26 | 4,338 | [结果](paired.tsv) |
| [多轮监视器协议](../protocols/README.md) | 2 | 6 | 8 | 15 / 16 | 245 | [结果](protocols.tsv) |
| [版本与引用的联合取值](../routing/README.md) | 24 | 0 | 96 | 120 / 120 | 35,560 | [结果](routing.tsv) |
| **合计** | **58** | **11** | **223** | **291 / 292** | **57,275** | |

手写组覆盖 28 个类，包括 [10 个零参数入口](../java/cases.tsv)和 [45 项固定输入](../java/fixed.tsv)。全局变量组给正例和反例输入相同的触发值，再单独修改正例中的一个参数，检查相应的等待环是否消失。其余各组使用各自的 `fixed.tsv` 清单。这里每个程序与输入组合只计一次，和回归测试重叠的查询也按这一口径统计。

## 如何核对

[脚本](compare.py)为每个基准编译一次被测类。JPF 从 `main(String[])` 启动，对标量入口，脚本生成临时适配器来解析整数并调用原方法。分析器用 `--input` 固定相同的整数，保持默认分析界限。两者分别搜索这一组输入下的线程交错。

分析器先按原始标签核验。每份报告都应标明顺序一致性内存模型。阳性报告还要给出一致的输入、等待环长度或全局阻塞信息，以及重放成功的标记。全局变量、共享堆和版本路由组还检查重放中是否记录了读事件对应的写事件。

JPF 的 `NotDeadlockedProperty` 在整个程序无法推进时报告死锁。所选程序里，等待环外的线程可以结束或最终阻塞。因此与 JPF 对照时，把本项目的有环和全局阻塞都算作阳性。JPF 判为无环要求搜索结束、有终止状态、无错误且未触及搜索限制。未知、异常、超时和不一致都会使脚本返回非零状态。

## TwinWake 的分歧

[TwinWake](../protocols/TwinWake.java) 让两名线程在同一个监视器上等待，由第三名线程持锁发送通知。根据 [JLS §17.2.2](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.2)，每次 `notify()` 都会从非空等待集中选中并移除一名线程。通知者一直持锁，已移出的线程要等它释放锁后才能继续执行。

| 输入 | 通知次数 | 分析器与 JVM 实测 | JPF 终态 |
|---|---:|---|---|
| 12 | 1 | 仍有一名等待者，全局阻塞 | 仍有两名等待者，全局阻塞 |
| 13 | 2 | 等待集为空，全部结束 | 仍有两名等待者，全局阻塞 |

[监听器](NotifyAudit.java)记录了[固定版本的 JPF](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)在两次通知后的等待集。JPF 的[多等待者分支](https://github.com/javapathfinder/jpf-core/blob/6964d9b27065a778b988ebf619e8c66b9a797ec5/src/main/gov/nasa/jpf/vm/ElementInfo.java#L1860-L1912)使用当前线程选择器给出的线程。该版本[先执行通知，再尝试设置调度选择点](https://github.com/javapathfinder/jpf-core/blob/6964d9b27065a778b988ebf619e8c66b9a797ec5/src/peers/gov/nasa/jpf/vm/JPF_java_lang_Object.java#L155-L173)。实测中选择器始终指向通知者 T2，等待者 T0、T1 都留在等待集里。因此输入 12 的二元判定相同而终态不同，输入 13 的二元判定也不同。表中保留了这条分歧。

[独立 JVM 复核](TwinWakeAudit.java)对每个输入运行 500 轮，全部符合规范推导。[复核记录](notify-audit.txt)包括 JVM 统计和 JPF 的等待集轨迹。

## 运行方法

在仓库根目录运行以下命令。实测环境为 Windows x64、Temurin 17.0.20.1+1、Python 3 和 Git。请将同一套较新的 JDK 17 的 `java` 和 `javac` 放在 PATH 前面。JPF 用到了 JDK 内部接口，本机较早的 JDK 17.0.4.1 缺少 `JavaSecurityPropertiesAccess`。

```powershell
git clone --no-checkout --single-branch --branch java-17 https://github.com/javapathfinder/jpf-core.git build/jpf-java17
.\gradlew.bat :analyzer:installDist
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --all --jobs 2 --timeout 850
python -B benchmarks/jpf/audit_notify.py --jpf build/jpf-java17
```

已有包含固定提交的 JPF 仓库时可跳过克隆。脚本只编译一次 JPF，在临时目录内生成配置。[批处理入口](Batch.java)分别调用两套工具的公开命令行入口。每次分析仍由独立工作 JVM 执行，默认限时 30 秒。`--timeout` 单独控制每组中每套工具的批处理时限，默认 300 秒。`--jobs` 控制同时运行的组数，默认为 1。

全量运行在 `analyzer/build/benchmarks/jpf-all/` 下生成 `jpf.tsv`，各组子目录包含 `results.tsv`、`jpf.log` 和 `taie.log`。可用 `--out` 修改输出目录。由于协议组保留了上述分歧，全量运行会在写出汇总后以状态码 1 退出。

单独运行手写组时省略 `--all`。其余各组依次使用 `--memory`、`--heap`、`--wait`、`--paired`、`--protocols` 或 `--routing`。
