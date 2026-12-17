public class FlagOrder {
    private static volatile int flag;

    public static void main(int x, int y) {
        Object a = new Object(), b = new Object();
        new Thread(() -> {
            synchronized (a) {
                flag = x + y;
                synchronized (b) {}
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
