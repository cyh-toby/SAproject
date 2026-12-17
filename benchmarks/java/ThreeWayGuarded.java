public class ThreeWayGuarded {
    private static synchronized void move(Object source, Object destination) {
        synchronized (source) {
            synchronized (destination) {}
        }
    }

    public static void main(int x, int y, int z) {
        Object a = new Object(), b = new Object(), c = new Object();
        new Thread(() -> {
            if (x - y == 50) move(a, b);
        }).start();
        new Thread(() -> {
            if (y + z == 41) move(b, c);
        }).start();
        new Thread(() -> {
            if (z == 38) move(c, a);
        }).start();
    }
}
