package b1;

import benchmark.internal.Benchmark;

public class LinearRelations {
    public static int LinearRelations(int x, int y) {
        int u = 5 * x + 3 * y;
        int v = 2 * x - 7 * y;
        if (u == 510 && v == 860) {
            Benchmark.reach(1);
        }
        if (x < 0 && y < 0 && u > 0) {
            Benchmark.reach(2);
        }
        if (2 * u + 4 * v == 101) {
            Benchmark.reach(3);
        }
        if (u == -810 && v == 660) {
            Benchmark.reach(4);
        }
        return u - v;
    }
}
