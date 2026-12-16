package b1;

import benchmark.internal.Benchmark;

public class RepeatedArguments {
    static int difference(int x, int y) {
        x = x - y;
        return x;
    }

    public static int RepeatedArguments(int x) {
        int a = difference(x, 1);
        int b = difference(x, -1);
        if (b - a == 2 && x == 4) Benchmark.reach(1);
        if (a == b) Benchmark.reach(2);
        return b;
    }
}
