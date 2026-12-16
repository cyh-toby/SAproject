package b1;

import benchmark.internal.Benchmark;

public class Contradiction {
    public static void Contradiction(int x) {
        if (x > 0 && x < 0) {
            Benchmark.reach(1);
        }
        if (x <= 0 && x >= 0) {
            Benchmark.reach(2);
        }
        if (x != 0 && 2 * x == 3) {
            Benchmark.reach(3);
        }
        if (x < 0 && 2 * x == -6) {
            Benchmark.reach(4);
        }
    }
}
