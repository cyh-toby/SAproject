public class LockOrder {
    public static void main(String[] args) {
        Object left = new Object();
        Object right = new Object();

        new Thread(() -> {
            synchronized (left) {
                synchronized (right) {}
            }
        }).start();

        new Thread(() -> {
            synchronized (right) {
                synchronized (left) {}
            }
        }).start();
    }
}
