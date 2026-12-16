package b1;

import benchmark.internal.Benchmark;

public class VoidReturn {
    static void touch(int x) {
        if (x == 2) Benchmark.reach(1);
    }

    public static int VoidReturn(int x) {
        touch(x);
        if (x == 3) Benchmark.reach(2);
        if (x > 3 && x < 2) Benchmark.reach(3);
        return x;
    }
}
