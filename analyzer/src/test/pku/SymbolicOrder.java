public class SymbolicOrder {
    private static void acquire(Object first, Object second) {
        synchronized (first) {
            synchronized (second) {}
        }
    }

    // Entry for the analyzer. Both workers must use the same x and y.
    public static void main(int x, int y) {
        Object a = new Object();
        Object b = new Object();
        new Thread(() -> {
            if (x + y == 42) acquire(a, b);
        }).start();
        new Thread(() -> {
            if (x == 73) acquire(b, a);
        }).start();
    }
}
