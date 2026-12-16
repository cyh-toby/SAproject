package b1;

import benchmark.internal.Benchmark;

public class DeepCall {
    public static int DeepCall(int x) {
        return first(x);
    }

    static int first(int x) {
        return second(x + 1);
    }

    static int second(int x) {
        return third(x + 2);
    }

    static int third(int x) {
        if (x == 5) Benchmark.reach(1);
        if (x > 5 && x < 5) Benchmark.reach(2);
        return x;
    }
}
