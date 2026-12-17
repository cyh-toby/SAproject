public class OrderedForks {
    public static void main(String[] args) {
        final Object[] forks = {new Object(), new Object(), new Object()};
        for (int i = 0; i < forks.length; i++) {
            int neighbor = (i + 1) % forks.length;
            final int first = i < neighbor ? i : neighbor;
            final int second = i < neighbor ? neighbor : i;
            new Thread() {
                @Override public void run() {
                    synchronized (forks[first]) {
                        synchronized (forks[second]) {}
                    }
                }
            }.start();
        }
    }
}
