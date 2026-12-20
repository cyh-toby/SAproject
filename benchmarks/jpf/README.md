# 用 Java Pathfinder 独立检查原生 Java 基准

对[手写基准](../java/README.md)的 28 个类做了 55 次具体输入对照。两套工具与预期标签 **55/55 一致**，JPF 各次搜索累计报告 14,920 个新状态。[逐项结果](results.tsv)包括具体输入、预期标签、两套工具的判定和每次搜索的新状态数。

| 被测入口 | 查询 | 有环 | 无环 | 未知或不一致 |
|---|---:|---:|---:|---:|
| 标准主方法，零参数 | 10 | 5 | 5 | 0 |
| 标准主方法，两个命令行参数 | 5 | 1 | 4 | 0 |
| 标量主方法，两个或三个整数 | 40 | 8 | 32 | 0 |
| 合计 | 55 | 14 | 41 | 0 |

这 55 项由 [cases.tsv](../java/cases.tsv) 中的 10 项零参数入口和 [fixed.tsv](../java/fixed.tsv) 中的全部 45 项定值查询组成。它们与日常回归重叠。例如 `ThreeWayCycle(53,3,38)` 可成环，换成 `53,3,39` 则无环。JPF 只验证给定的参数组合，符号域里其他输入的结论仍需单独验证。

## 全局共享变量

另用 `--shared` 分析[共享变量样例](../shared/README.md)中的 6 个类。[11 组定值结果](shared.tsv)均与 JPF 和预期一致，JPF 累计报告 575 个新状态。3 组触发输入形成两线程等待环。将同样的输入用于对应反例，或改变正例的输入使其中一个条件不成立，其余 8 组都无环。

| 正例 | 有环输入 | 同输入无环对照 | 正例的无环输入 |
|---|---|---|---|
| `FlagOrder` | `73,-31` | `FlagAfterLock` | `73,-30`、`72,-30` |
| `ReadyJoin` | `17,18` | `ReadyAfterJoin` | `16,18`、`17,19` |
| `ArrayJoin` | `42` | `ArrayOverwrite` | `41` |

共享版的核验还要求每次报告标明顺序一致性模型，且阳性重放中能找到共享读对应的写事件。数组样例都访问下标 1，只检验写入和覆盖的顺序。

## 可变共享堆

[共享堆基准](../heap/README.md)的 16 个标准入口各测试两组具体输入。[32 次对照](heap.tsv)全部一致，8 次有环、24 次无环。JPF 共报告 613 个新状态。所有有环输入都是共享版符号查询得到的触发值。JPF 检查这批给定输入的线程交错，不能由 32 次检查推出整个整数域的完备性。

## 等待与通知

[16 个等待与通知程序](../wait/README.md)各测两个具体参数，[32/32 次结果](wait.tsv)都与预期相符。JPF 给出 8 次死锁和 24 次正常完成。在这批程序上，8 次死锁分别对应共享版 5 次 `GLOBAL_BLOCKED` 和 3 次 `DEADLOCK`。脚本分别校验两种标签，只有在与 JPF 对照时合并。对一般程序，JPF 的全局停顿和分析器的局部锁环可以不同。

## 新增的正确性对照

| 样例 | 分析模式 | 判定一致 / 定值查询 | 结果表 |
|---|---|---:|---|
| [双参数与成对反例](../paired/README.md) | 轻量版 | 26 / 26 | [轻量](paired.tsv) |
| 同一组双参数反例 | 共享版 | 26 / 26 | [共享](paired-shared.tsv) |
| [多轮监视器协议](../protocols/README.md) | 共享版 | 15 / 16 | [协议](protocols.tsv) |
| [版本与引用的联合取值](../routing/README.md) | 共享版 | 120 / 120 | [路由](routing.tsv) |

新增 162 个不同的程序和输入组合，形成 188 次比较。计入前四组的 130 次比较，总共 292 个不同组合、318 次比较，317 次一致。这里没有计入上游公开基准。符号输入和部分固定参数的正确性还由各测试自己的数学推导和枚举检查。

### 为什么保留 TwinWake 的分歧

[TwinWake](../protocols/TwinWake.java) 让两名线程在同一监视器上先后进入等待，第三名线程持锁连续发出通知。根据 [JLS §17.2.2](https://docs.oracle.com/javase/specs/jls/se17/html/jls-17.html#jls-17.2.2)，每次单播必须从非空等待集中选中并移除一名线程。在两次通知之间，已移出的线程不能重新取得锁。输入 12 仅通知一次，预期剩一人。输入 13 通知两次，预期无人等待。

[只读监听器](NotifyAudit.java)记录到[固定版本的 JPF](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)在两个输入上都保留了两名等待者。检查[多等待者分支](https://github.com/javapathfinder/jpf-core/blob/6964d9b27065a778b988ebf619e8c66b9a797ec5/src/main/gov/nasa/jpf/vm/ElementInfo.java#L1860-L1912)时可以看到，该分支使用当前线程选择器的选择。实测两次通知时它都指向正在发出通知的 T2，而等待者是 T0、T1。该版本[先调用通知逻辑，再尝试设置调度选择点](https://github.com/javapathfinder/jpf-core/blob/6964d9b27065a778b988ebf619e8c66b9a797ec5/src/peers/gov/nasa/jpf/vm/JPF_java_lang_Object.java#L155-L173)。这解释了本次执行中等待集没有缩小的现象。

因此，12 的**二元判定相同，但终态不同**。13 的二元判定也不同。保留原程序、清单与原始 `false` 行，[复核记录](notify-audit.txt)包含两个输入的等待集轨迹及[真实 JVM 采样](TwinWakeAudit.java)。后者在记录观察结果之后才中断并回收残留线程。观察 500 轮均符合规范推导，不能由此证明所有 Java 程序的正确性。

## 如何运行

在仓库根目录执行下列命令。实测环境为 Windows x64、Temurin 17.0.20.1+1、Python 3 和 Git。请将同一套较新的 JDK 17 的 `java` 和 `javac` 放在 PATH 前面。JPF 使用 JDK 内部接口，在本机旧版 JDK 17.0.4.1 上因缺少 `JavaSecurityPropertiesAccess` 无法编译。

```powershell
git clone --no-checkout --single-branch --branch java-17 https://github.com/javapathfinder/jpf-core.git build/jpf-java17
.\gradlew.bat :analyzer:installDist
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17
```

已有含[固定提交](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)的仓库时可复用。脚本从 Git 对象提取并编译该版本的 JPF，仅在临时目录内生成配置。默认结果目录为 `analyzer/build/benchmarks/jpf/`，包含 `results.tsv`、`jpf.log` 和 `taie.log`。可用 `--out` 改路径，用 `--timeout` 调整每套工具的批处理限时，默认 300 秒。

单独运行共享版对照时，脚本会向分析器传递 `--shared`，结果保存在 `analyzer/build/benchmarks/jpf-shared/`。

```powershell
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --shared-demos
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --heap
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --wait
```

第二条命令读取 [heap/fixed.tsv](../heap/fixed.tsv)，输出在 `analyzer/build/benchmarks/jpf-heap/`。第三条读取 [wait/fixed.tsv](../wait/fixed.tsv)，输出在 `analyzer/build/benchmarks/jpf-wait/`。

新增四次比较可以分别执行。协议组会因上述 1 个已复核分歧返回非零状态，脚本没有豁免任何不一致。最后一条独立记录通知轨迹，运行原始 `TwinWake` 的两个输入，并在独立 JVM 中设置超时。

```powershell
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --paired
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --paired-shared
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --routing --timeout 650
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --protocols
python -B benchmarks/jpf/audit_notify.py --jpf build/jpf-java17
```

## 判定方法和边界

- [脚本](compare.py) 用 JDK 17 将被测类编译一次。两套工具读取同一份字节码。对于标量入口，JPF 通过临时生成的 `main(String[])` 解析整数并直接调用被测方法，Tai-e 通过 `--input` 绑定相同整数。[批处理入口](Batch.java) 分别调用两套工具的命令行入口。项目启动器为每次分析创建一个工作 JVM，单次分析的 30 秒时限与脚本的整批时限独立。
- JPF 使用默认深度优先搜索。只认 `NotDeadlockedProperty` 报告的死锁。判无环要求搜索完成、有终止状态、无错误且没有触及搜索限制。异常、超时和报告不完整均使核验失败。Tai-e 保持默认界限，阳性还核对输入、等待环长度与重放标记。任何未知或不一致都会令脚本以非零状态退出。
- JPF 检查全局无法推进的死锁，Tai-e 搜索局部循环等待。这里选取的有限程序中，环外线程可以结束或最终阻塞，所有给定输入都在默认展开界限内。表中将 JPF 正常搜索完成且无死锁统一记录为 `NO_DEADLOCK_WITHIN_BOUNDS`，以便比较这批特定输入。
