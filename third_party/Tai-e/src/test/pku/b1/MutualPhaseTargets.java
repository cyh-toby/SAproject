package b1;

import benchmark.internal.Benchmark;

public class MutualPhaseTargets {
    static int first(int n) {
        if (n <= 0) return 0;
        if (n == 1) Benchmark.reach(1);
        return second(n - 1);
    }

    static int second(int n) {
        if (n <= 0) return 0;
        if (n == 2) Benchmark.reach(2);
        return first(n - 1);
    }

    public static int MutualPhaseTargets(int x) {
        if (x < -5 || x > 5) return 0;
        if (x < 0) x = 0;
        if (x > 3) x = 3;
        int r = first(x);
        if (r != 0) Benchmark.reach(3);
        return r;
    }
}
