public class LoopSerial {
    public static void main(int clients, int command) throws InterruptedException {
        if (clients < 1 || clients > 4) return;
        Object[] slots = {new Object(), new Object(), new Object(), new Object()};
        for (int i = 0; i < clients; ++i) {
            int slot = i;
            Thread worker = new Thread(() -> {
                synchronized (slots[slot]) {
                    if (command == 419) {
                        synchronized (slots[(slot + 1) % slots.length]) {}
                    }
                }
            });
            worker.start();
            worker.join();
        }
    }
}
