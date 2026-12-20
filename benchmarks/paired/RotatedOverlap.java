public class RotatedOverlap {
    private static Thread mover(Object first, Object second, int code) {
        return new Thread(() -> {
            if (code == 0) {
                synchronized (first) {
                    synchronized (second) {}
                }
            }
        });
    }

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        int shift = Integer.parseInt(args[1]);
        Object a = new Object(), b = new Object();
        int rotated = (x << shift) | (x >>> -shift);
        Thread forward = mover(a, b, rotated ^ 0xc0000000);
        Thread reverse = mover(b, a, shift + 1);
        forward.start();
        reverse.start();
        forward.join();
        reverse.join();
    }
}
