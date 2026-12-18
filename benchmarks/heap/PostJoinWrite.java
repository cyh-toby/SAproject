public class PostJoinWrite {
    private boolean ready;

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        PostJoinWrite box = new PostJoinWrite();
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            if (box.ready) synchronized (gate) {}
        });
        synchronized (gate) {
            reader.start();
            reader.join();
            // A write after the reader exits cannot enable the read that would block it.
            box.ready = x == -9;
        }
    }
}
