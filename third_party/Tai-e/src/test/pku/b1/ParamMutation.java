package b1;

import benchmark.internal.Benchmark;

public class ParamMutation {
    public static int ParamMutation(int x, int y) {
        int origin = x;
        int step = 0;
        while (step < 2) {
            if (y > 0) {
                x = x + 3;
            } else {
                x = x - 2;
            }
            step = step + 1;
        }
        int negY = -y;
        if (y == 2 && x == 7) {
            Benchmark.reach(1);
        }
        if (y == -1 && x == 1) {
            Benchmark.reach(2);
        }
        if (x + negY == 8 && negY == 3) {
            Benchmark.reach(3);
        }
        if (negY > 0 && x > origin - 3) {
            Benchmark.reach(4);
        }
        return x - negY;
    }
}
