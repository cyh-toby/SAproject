package contexts;

public class RecursiveOrder implements Runnable {
    private final Object first, second;
    RecursiveOrder(Object first, Object second) {
        this.first = first;
        this.second = second;
    }
    static void enter(Object lock, Object next) {
        // Both levels run the very same monitorenter, but with different receivers.
        synchronized (lock) {
            if (next != null) enter(next, null);
        }
    }
    @Override public void run() { enter(first, second); }
    public static void main(int reverse) {
        Object a = new Object(), b = new Object();
        new Thread(new RecursiveOrder(a, b)).start();
        new Thread(new RecursiveOrder(reverse == 1 ? b : a, reverse == 1 ? a : b)).start();
    }
}
