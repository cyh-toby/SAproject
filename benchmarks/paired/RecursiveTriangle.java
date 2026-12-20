public class RecursiveTriangle {
    private static void enter(Object first, Object second, int depth) {
        synchronized (first) {
            if (depth == 0) {
                synchronized (second) {}
            } else {
                enter(first, second, depth - 1);
            }
        }
    }

    private static void launch(Object first, Object second, boolean enabled) {
        new Thread(() -> {
            if (enabled) enter(first, second, 2);
        }).start();
    }

    public static void main(String[] args) {
        int x = Integer.parseInt(args[0]);
        int y = Integer.parseInt(args[1]);
        Object a = new Object(), b = new Object(), c = new Object();
        launch(a, b, x + y == 14);
        launch(b, c, x - y == 32);
        launch(c, a, x >= 0);
    }
}
