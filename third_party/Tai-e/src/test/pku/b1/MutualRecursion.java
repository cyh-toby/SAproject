package b1;

import benchmark.internal.Benchmark;

public class MutualRecursion {
    public static int MutualRecursion(int x) {
        int value = first(x);
        if (x == 2 && value == 3) Benchmark.reach(1);
        if (x == 0 && value == 0) Benchmark.reach(2);
        if (x <= 0 && value != 0) Benchmark.reach(3);
        return value;
    }

    static int first(int n) {
        if (n <= 0) return 0;
        return second(n - 1) + 2;
    }

    static int second(int n) {
        if (n <= 0) return 0;
        return first(n - 1) + 1;
    }
}
