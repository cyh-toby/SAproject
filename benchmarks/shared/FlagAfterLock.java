public class FlagAfterLock {
    private static volatile int flag;

    public static void main(int x, int y) {
        Object a = new Object(), b = new Object();
        new Thread(() -> {
            synchronized (a) {
                synchronized (b) {
                    // This write cannot have happened while this thread is waiting for b.
                    flag = x + y;
                }
            }
        }).start();
        new Thread(() -> {
            synchronized (b) {
                if (flag == 42 && x == 73) {
                    synchronized (a) {}
                }
            }
        }).start();
    }
}
