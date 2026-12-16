package b1;

import benchmark.internal.Benchmark;

public class ShortCircuitGuard {
    public static int ShortCircuitGuard(int x, int d) {
        if (d != 0 && d > x + 2 && x >= 1 && d <= 10) {
            Benchmark.reach(1);
        }
        if ((d == 0 && x == -2) || (d > x + 2 && x == 2 && d <= 10)) {
            Benchmark.reach(2);
        }
        if (!(d != 0 || x <= 1 || x > 5)) {
            Benchmark.reach(3);
        }
        if (d != 0 && d == 0) {
            Benchmark.reach(4);
        }
        return x + d;
    }
}
