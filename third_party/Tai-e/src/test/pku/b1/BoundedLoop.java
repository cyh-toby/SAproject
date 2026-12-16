package b1;

import benchmark.internal.Benchmark;

public class BoundedLoop {
    public static int BoundedLoop(int x, int n) {
        int limit = 0;
        if (n > 0) limit = n;
        if (limit > 6) limit = 6;
        int sum = 0;
        for (int i = 0; i < limit; i = i + 1) {
            sum = sum + x + i;
            if (i == 2 && x == 3 && n == 5) Benchmark.reach(1);
        }
        if (n == 5 && sum == 25) Benchmark.reach(2);
        if (limit == 5 && sum == 26) Benchmark.reach(3);
        if (limit == 0 && sum != 0) Benchmark.reach(4);
        return sum;
    }
}
