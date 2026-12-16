package b1;

import benchmark.internal.Benchmark;

public class NestedCounterExit {
    public static int NestedCounterExit(int x) {
        int count = 0;
        for (int i = 0; i < 4; i = i + 1) {
            if (i == 1) continue;
            for (int j = 0; j < 4; j = j + 1) {
                if (j == 2) break;
                count = count + 1;
            }
        }
        if (count == 6 && x == 3) Benchmark.reach(1);
        if (count != 6) Benchmark.reach(2);
        return count;
    }
}
