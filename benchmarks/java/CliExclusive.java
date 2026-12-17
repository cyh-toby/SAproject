public class CliExclusive {
    public static void main(String[] args) {
        final int x = Integer.parseInt(args[0]);
        final int y = Integer.parseInt(args[1]);
        final Object a = new Object(), b = new Object();
        new Thread() {
            @Override public void run() {
                if (x + y == 29) {
                    synchronized (a) {
                        synchronized (b) {}
                    }
                }
            }
        }.start();
        if (x == 37 && y != -8) {
            synchronized (b) {
                synchronized (a) {}
            }
        }
    }
}
