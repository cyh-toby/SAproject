# 同一组输入，四组 Java 正反例

8 个独立程序都从标准 `main(String[] args)` 读取两个十进制 `int`。每个正例只有一组输入存在死锁调度。对照程序保留算术条件，只改变线程启动顺序、对象身份、执行线程或最后一条锁边。正例和对照都可以同时用轻量版和共享版分析。

## 建议演示

[RecursiveTriangle](RecursiveTriangle.java) 中的三个线程调用同一个递归方法。每个线程先进入自己的监视器，再重入两次，最后尝试获取下一个线程的监视器。输入 `23 -9` 下存在一个顺序让三者先各自拿到第一把锁，再同时等待下一把锁，构成 A → B → C → A。

[RecursiveFold](RecursiveFold.java) 只将最后一条边从 C → A 改成 C → C。同一线程可以继续重入 C，退出递归后释放它，B 和 A 也能依次继续。测试检查每个线程都有独立身份，同时同一线程的三层重入只产生一次对外的成功取锁。

```powershell
.\gradlew.bat :analyzer:installDist
$cli = '.\analyzer\build\install\analyzer\bin\analyzer.bat'
& $cli analyze benchmarks/paired/RecursiveTriangle.java
& $cli analyze benchmarks/paired/RecursiveTriangle.java --shared --input 0=23
& $cli analyze benchmarks/paired/RecursiveFold.java --shared --input '0=23,1=-9'
```

前两条分析都应给出 `23 -9` 和三线程环，最后一条应报告 `NO_DEADLOCK_WITHIN_BOUNDS`。直接运行正例有可能永久阻塞，演示时只运行分析器。

## 独立推导预期结果

| 正例与对照 | 唯一触发输入 | 预期环长 | 为什么对照没有环 |
|---|---|---:|---|
| [RotatedOverlap](RotatedOverlap.java) / [RotatedSerial](RotatedSerial.java) | `-2147483647 -1` | 2 | 等待首个线程退出后才启动逆序线程，两者持锁区间无法重叠。 |
| [DivisionAlias](DivisionAlias.java) / [DivisionDistinct](DivisionDistinct.java) | `-2147483648 -11` | 2 | 主线程持槽 0 的锁等待子线程，子线程只需槽 1 的锁。两个槽在对照中指向不同对象。 |
| [InlineSelfJoin](InlineSelfJoin.java) / [StartedParentJoin](StartedParentJoin.java) | `51 255` | 1 | 调用 `start()` 后由子线程等待主线程，主线程可以正常退出。直接调用 `run()` 则是主线程等待自身。 |
| [RecursiveTriangle](RecursiveTriangle.java) / [RecursiveFold](RecursiveFold.java) | `23 -9` | 3 | 最后一条边只涉及当前线程重入，缺少闭合三线程环的申请。 |

1. **移位距离。** 第二个线程需要 `shift + 1 == 0`，所以 `shift = -1`。Java 的 32 位移位只取距离的低 5 位。第一个线程检查循环左移 31 位后等于 `0xc0000000`，逆向旋转得到 `0x80000001`。把距离换成 31 时，旋转结果相同，第二个线程却不会锁定对象。
2. **整数除法。** `x / -1 == x` 对非零 `int` 只能在最小值溢出时成立。商为 −2、余数为 −3 且除数为 4 时，由商余关系得 `y = -11`。两者最低位分别是 0 和 1，正例利用同一对象的两个别名构成锁与 join 的环。
3. **执行上下文。** 3 与 2³² 互素，所以 `3 * x == 153` 在 32 位整数域上唯一确定 `x = 51`。再解 `x ^ y == 204` 得 `y = 255`。此时正例中没有任何线程创建事件，等待者和目标都是主线程。
4. **模运算与递归。** 把 `x + y == 14` 和 `x - y == 32` 相加得 `2x ≡ 46 (mod 2³²)`，即 `x ≡ 23 (mod 2³¹)`。第三个线程的 `x >= 0` 排除了另一组解 `-2147483625 2147483639`，剩下 `x = 23`、`y = -9`。定值测试专门覆盖了这组因溢出满足前两个条件的反例。

## 检查范围

[测试驱动](../../analyzer/src/test/java/deadlock/PairedCorrectnessTest.java) 用上述唯一解独立导出每个查询的预期值，逐项验证两版的结果、输入、环长、等待边与调用历史。若固定值与唯一解不相容，应当排除整个剩余输入域内的死锁。任何 `UNKNOWN` 都会使测试失败。

| 每版查询 | 数量 | 预期检出 | 预期界内未发现 |
|---|---:|---:|---:|
| [两个参数都未知](cases.tsv) | 8 | 4 | 4 |
| [两个参数都固定](fixed.tsv) | 26 | 4 | 22 |
| 只固定一个参数，分别固定正确值或翻转其最低位 | 32 | 8 | 24 |
| 每版合计 | 66 | 16 | 50 |

共 132 次分析。JPF 只对照同一份 [26 个定值查询](fixed.tsv)，两版重复使用该组输入。不能把这些具体输入的对照结果推广到全部符号输入。准备好 [JPF](../jpf/README.md) 和分析器后可执行以下命令。

```powershell
.\gradlew.bat :analyzer:test --tests deadlock.PairedCorrectnessTest
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --paired
python -B benchmarks/jpf/compare.py --jpf build/jpf-java17 --paired-shared
```
