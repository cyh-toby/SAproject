# Java 公开死锁基准对照

[逐项判定与来源](cases.csv) · [串行测量](paired.tsv) · [耗时统计](timing.csv) · [首条轨迹上的 iGoodlock 候选](igoodlock.tsv) · [实验解读](../../../docs/talk/experiments.md)

各表以 `id` 关联。`light`、`shared` 记录主实验，`light_default`、`shared_default` 记录当时的默认展开界限复查。当前版本的[默认预算 7 复测](../default-7.tsv)覆盖相同的 146 个入口，按 `id` 关联。空白或短横线表示未测或不适用。旧默认复查覆盖 40 个核心并发入口、8 个等待通知入口和 4 个压力入口，保留同一个零参数输入，只将普通循环总预算与调用深度都换回 4。`custom_jpf_prior` 仅供核对历史定制搜索。

## 复测对象

分析器采用 [1929f9d](https://github.com/cyh-toby/SAproject/tree/1929f9d9f03be2d87255d98ac0d2de71342f7130)，打包 JAR 的 SHA-256 为 c2ac61a8cc7aab9892a97779d1c4692a094c190615a274f6395fd9457ca8b79a。使用[已记录的上游版本和编译方式](https://github.com/cyh-toby/SAproject/blob/1929f9d9f03be2d87255d98ac0d2de71342f7130/benchmarks/wait/EXTERNAL.md)。固定的 146 个 main 来自 Java-Deadlocks 54、CalFuzzer 测试 54 与源码 15、UCLA 13、JPF 示例 10。只统计原始入口，不含同一类的附加方法和自建用例。上游所有程序的代表性和无数据竞争都未经证明。

主表沿用普通循环总预算 12，调用深度按案例为 4、8 或 10，创建深度 3，总线程数 16，时限 30 秒。Windows x64，Temurin 17.0.20.1+1，单 JVM 512 MiB 堆，C1 编译，ActiveProcessorCount=2。复测时对每个目标独立运行以下命令，轻量版去掉末尾的 --shared。

```text
java -Xmx512m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -Duser.language=en -Dfile.encoding=UTF-8 -Djava.library.path=analyzer/build/smt-native -jar analyzer/build/tai-e-deadlock.jar analyze <字节码目录> <entry> --arg-count <argc> --max-iterations 12 --max-call-depth <max_call_depth> --timeout-ms 30000 --shared
```

## 判定口径

两版输出由程序原有的重放器检查。JPF 默认搜索只使用已经筛选的 80 个零参数入口。同一入口使用同一份未修改的字节码。JPF 使用 [java-17 6964d9b](https://github.com/javapathfinder/jpf-core/tree/6964d9b27065a778b988ebf619e8c66b9a797ec5)，各例独立进程，外部 30 秒时限。证据要求正常退出、搜索完成、无搜索截断、存在有效状态。阳性要求 NotDeadlockedProperty 明确报告死锁。阴性要求无错误并存在正常结束状态。自定义启发式列来自此前对 4 个环形压力用例的验证，本次没有据此替换 JPF 默认结果。

JPF 关注全局停顿，本工具还能报告局部等待环。只在逐项比较二元结果时把 DEADLOCK 和 GLOBAL_BLOCKED 合并。界内没有找到死锁不代表无界安全。共享版采用顺序一致性，排除外部中断与虚假唤醒。scope_wait 仅记录上次等待通知专项的假设分类，non-target 不表示其他程序全都符合假设。

iGoodlock 首轨迹对照采用 [CalFuzzer GoodlockDS](https://github.com/ksen007/calfuzzer/blob/4cab1bc162faf17e950027937071a3c19c318a9b/src/javato/activetesting/igoodlock/GoodlockDS.java) 和重入过滤器，配合本项目的 JPF 首轨迹采集器，不限制环长。只记录监视器，不提供 join 边。仅比较是否有候选，未运行 DeadlockFuzzer 的主动触发阶段。igoodlock.tsv 记录候选与轨迹信息。该轮与覆盖测量有负载重叠，不用于性能排名。

## 耗时与局限

40 个固定的有限并发入口与 8 个等待通知入口另行串行测量。每项三种工具各一次，按预设次序轮换，包含 JVM 启动、加载和退出。当前分析器命令行使用独立工作 JVM。汇总仅依赖这次串行复测，不采用并行覆盖测量的时间。等待组表中包含 UNKNOWN 和超时，不可用来比较完成相同分析工作的速度。单轮数据未估计方差。公开输入里 143 个零参数，另 3 个带参数的入口均为 UNKNOWN。无法用这批结果评价反推符号输入的表现。
