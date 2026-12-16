package b1;

import benchmark.internal.Benchmark;

public class RecursiveBaseTargets {
    static int descend(int n) {
        if (n <= 0) {
            if (n == 0) Benchmark.reach(1);
            if (n < 0) Benchmark.reach(3);
            return 0;
        }
        if (n == 3) Benchmark.reach(2);
        return descend(n - 1);
    }

    public static int RecursiveBaseTargets(int x) {
        if (x < -5 || x > 5) return 0;
        if (x < 0) x = 0;
        if (x > 3) x = 3;
        return descend(x);
    }
}
