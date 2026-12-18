public class DispatchOverride {
    static class Reversed {
        void execute(Object a, Object b) {
            synchronized (b) { synchronized (a) {} }
        }
    }

    static class Ordered extends Reversed {
        @Override void execute(Object a, Object b) {
            synchronized (a) { synchronized (b) {} }
        }
    }

    private static Reversed plan = new Reversed();

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        Object a = new Object(), b = new Object();
        Thread worker = new Thread(() -> {
            Reversed target;
            synchronized (DispatchOverride.class) { target = plan; }
            target.execute(a, b);
        });
        synchronized (DispatchOverride.class) {
            worker.start();
            if (x == 42) plan = new Reversed();
            plan = new Ordered();
        }
        synchronized (a) { synchronized (b) {} }
        worker.join();
    }
}
