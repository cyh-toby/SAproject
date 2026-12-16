package b1;

import benchmark.internal.Benchmark;

public class Callers {
    public static void Callers(int x) {
        int a = inc(x);
        int b = inc(a);
        if (b == 2 * 2) Benchmark.reach(1);
        if (a == b) Benchmark.reach(2);
    }

    static int inc(int x) {
        return x + 2;
    }
}
