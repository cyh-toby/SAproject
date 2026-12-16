package b1;

import benchmark.internal.Benchmark;

public class Recursive {
    public static int Recursive(int x) {
        int value = descend(x);
        if (x == 2 && value == 4) Benchmark.reach(1);
        if (x <= 0 && value != 0) Benchmark.reach(2);
        return value;
    }

    static int descend(int n) {
        if (n <= 0) return 0;
        return descend(n - 1) + 2;
    }
}
