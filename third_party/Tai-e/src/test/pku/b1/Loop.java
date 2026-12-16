package b1;

import benchmark.internal.Benchmark;

public class Loop {
    public static int Loop(int x) {
        int sum = 0;
        for (int i = 0; i < 6; i = i + 1) {
            sum = add(sum, x);
        }
        if (sum == 12) Benchmark.reach(1);
        if (sum == 13) Benchmark.reach(2);
        return sum;
    }

    static int add(int sum, int x) {
        return sum + x;
    }
}
