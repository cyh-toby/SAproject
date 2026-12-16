package b1;

import benchmark.internal.Benchmark;

public class Arithmetic {
    public static int Arithmetic(int x, int y) {
        int z = 3 * x - y;
        if (z == 250 && x < -100 && y >= -1000) {
            Benchmark.reach(1);
        }
        if (x >= -100 && x <= 100 && y >= -100 && y <= 100 && z > 400) {
            Benchmark.reach(2);
        }
        if (2 * x + y == 135 && x + 2 * y == -85) {
            Benchmark.reach(3);
        }
        if (x >= -100 && x <= 100 && y >= -100 && y <= 100 && z == 400) {
            Benchmark.reach(4);
        }
        return z;
    }
}
