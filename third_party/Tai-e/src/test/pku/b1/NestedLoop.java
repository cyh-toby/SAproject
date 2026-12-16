package b1;

import benchmark.internal.Benchmark;

public class NestedLoop {
    public static int NestedLoop(int x) {
        int sum = 0;
        for (int i = 0; i < 6; i = i + 1) {
            int j = 0;
            while (j < 6 + 1) {
                sum = sum + x;
                j = j + 1;
            }
        }
        if (sum == 84) Benchmark.reach(1);
        if (sum == 85) Benchmark.reach(2);
        return sum;
    }
}
