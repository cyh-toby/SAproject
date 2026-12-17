public class DiningRing {
    public static void main(String[] args) {
        final Object[] forks = {new Object(), new Object(), new Object()};
        for (int i = 0; i < forks.length; i++) {
            final int left = i;
            final int right = (i + 1) % forks.length;
            new Thread() {
                @Override public void run() {
                    synchronized (forks[left]) {
                        synchronized (forks[right]) {}
                    }
                }
            }.start();
        }
    }
}
