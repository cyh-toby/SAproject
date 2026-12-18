public class DispatchSwitch {
    interface Plan { void execute(Object a, Object b); }

    static class Ordered implements Plan {
        public void execute(Object a, Object b) {
            synchronized (a) { synchronized (b) {} }
        }
    }

    static class Reversed implements Plan {
        public void execute(Object a, Object b) {
            synchronized (b) { synchronized (a) {} }
        }
    }

    private static Plan plan = new Ordered();

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        Object a = new Object(), b = new Object();
        Thread worker = new Thread(() -> {
            Plan target;
            synchronized (DispatchSwitch.class) { target = plan; }
            target.execute(a, b);
        });
        synchronized (DispatchSwitch.class) {
            worker.start();
            if (x == 42) plan = new Reversed();
        }
        synchronized (a) { synchronized (b) {} }
        worker.join();
    }
}
