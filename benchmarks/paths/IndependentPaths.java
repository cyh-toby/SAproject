// Ten possible values for each nibble after clamping: 100 paths per worker.
public class IndependentPaths {
    static int digit(int n) {
        switch (n) {
            case 0: return 0;
            case 1: return 1;
            case 2: return 2;
            case 3: return 3;
            case 4: return 4;
            case 5: return 5;
            case 6: return 6;
            case 7: return 7;
            case 8: return 8;
            default: return 9;
        }
    }

    static void worker(int x, Object a, Object b) {
        if (digit(x & 15) == digit((x >>> 4) & 15)) {
            synchronized (a) {
                synchronized (b) {}
            }
        }
    }

    public static void main(int x, int y) {
        Object a = new Object(), b = new Object();
        new Thread(() -> worker(x, a, b)).start();
        new Thread(() -> worker(y, a, b)).start();
    }
}
