/** Three atomic operations. The chosen reference and stamp must come from one history. */
public class VersionedRoute {
    private final Object idle = new Object();
    private final Object[] slots = {idle, idle};
    private int stamp;

    private synchronized void put(int at, Object target) {
        slots[at] = target;
        stamp = 1;
    }

    private synchronized void copy(int to) {
        slots[to] = slots[1 - to];
        stamp = 2;
    }

    private synchronized Object choose(int at, int expected) {
        return stamp == expected ? slots[at] : idle;
    }

    public static void main(String[] args) throws InterruptedException {
        int order = Integer.parseInt(args[0]);
        int mask = Integer.parseInt(args[1]);
        int version = Integer.parseInt(args[2]);
        if (order < 0 || order > 4 || mask < 0 || mask > 7 || version < 0 || version > 2) return;

        Object target = new Object();
        VersionedRoute route = new VersionedRoute();
        Thread writer = new Thread(() -> route.put(mask & 1, target));
        Thread copier = new Thread(() -> route.copy((mask >> 1) & 1));
        Thread reader = new Thread(() -> {
            Object lock = route.choose(mask >> 2, version);
            synchronized (lock) {}
        });
        if (order == 2) {
            copier.start();
            copier.join();
            writer.start();
            writer.join();
        } else if (order != 3) {
            writer.start();
            if (order == 1) writer.join();
            copier.start();
            if (order == 4) writer.join();
            if (order != 0) copier.join();
        }
        synchronized (target) {
            reader.start();
            reader.join();
        }
        if (order == 3) {
            writer.start();
            copier.start();
        }
    }
}
