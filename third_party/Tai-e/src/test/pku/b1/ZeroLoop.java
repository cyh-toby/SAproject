package b1;

import benchmark.internal.Benchmark;

public class ZeroLoop {
    public static int ZeroLoop(int x) {
        return helper(x);
    }

    static int helper(int x) {
        int i = 0;
        while (i < 0) {
            Benchmark.reach(1);
            i = i + 1;
        }
        if (x == 2) Benchmark.reach(2);
        return x;
    }
}
