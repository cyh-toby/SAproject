public class StartedParentJoin {
    public static void main(String[] args) {
        int x = Integer.parseInt(args[0]);
        int y = Integer.parseInt(args[1]);
        Thread parent = Thread.currentThread();
        Thread worker = new Thread(() -> {
            if (3 * x == 153) {
                try {
                    parent.join();
                } catch (InterruptedException ignored) {}
            }
        });
        if ((x ^ y) == 204) worker.start();
    }
}
