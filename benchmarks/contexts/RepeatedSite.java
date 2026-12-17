package contexts;

public class RepeatedSite implements Runnable {
    private final Object shared = fresh();
    static Object fresh() { return new Object(); }
    static void take(Object gate) { synchronized (gate) {} }
    static void forward(Object gate) { take(gate); }
    @Override public void run() {
        // Two call sites share one object. The loop reuses one site with fresh objects.
        forward(shared); forward(shared);
        for (int i = 0; i < 2; i++) forward(fresh());
    }
    static void launch(Runnable task) { new Thread(task).start(); }
    public static void main(String[] args) {
        Runnable task = new RepeatedSite();
        launch(task); launch(task);
    }
}
