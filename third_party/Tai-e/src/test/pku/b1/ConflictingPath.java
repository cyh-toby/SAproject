package b1;

import benchmark.internal.Benchmark;

public class ConflictingPath {
    public static int ConflictingPath(int x, int y) {
        if (x > y) {
            if (x - y <= 0) {
                Benchmark.reach(1);
            }
            if (x - y == 1 && y == 2) {
                Benchmark.reach(2);
            }
        } else {
            if (x - y > 0) {
                Benchmark.reach(3);
            }
            if (x - y == -1 && x == -2) {
                Benchmark.reach(4);
            }
        }
        return x - y;
    }
}
