// Six classes of values for each of two independent three-bit chunks.
// Each worker has 36 paths. Every child follows the same lock order.
public class ContextGrid {
    private int saved;

    private static int digit(int x) {
        switch (x) {
            case 0: return 0;
            case 1: return 1;
            case 2: return 2;
            case 3: return 3;
            case 4: return 4;
            default: return 5;
        }
    }

    private static void parent(int x, Object a, Object b) {
        ContextGrid box = new ContextGrid();
        box.saved = digit(x & 7);
        int high = digit((x >>> 3) & 7);
        if (box.saved == high) {
            new Thread(() -> {
                synchronized (a) {
                    synchronized (b) {}
                }
            }).start();
        }
    }

    public static void main(int x, int y) {
        Object a = new Object(), b = new Object();
        new Thread(() -> parent(x, a, b)).start();
        new Thread(() -> parent(y, a, b)).start();
    }
}
