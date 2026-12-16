package b1;

import benchmark.internal.Benchmark;

public class NormalReturn {
    public static int NormalReturn(int x, int d) {
        if (x > 0 && d < x) {
            Benchmark.reach(1);
        }
        if (d < x && d >= x) {
            Benchmark.reach(2);
        }
        return x - d;
    }
}
