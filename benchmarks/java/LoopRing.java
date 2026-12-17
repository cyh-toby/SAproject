public class LoopRing {
    public static void main(int clients, int command) {
        if (clients < 1 || clients > 4) return;
        Object[] slots = {new Object(), new Object(), new Object(), new Object()};
        for (int i = 0; i < clients; ++i) {
            int slot = i;
            new Thread(() -> {
                synchronized (slots[slot]) {
                    if (command == 419) {
                        synchronized (slots[(slot + 1) % slots.length]) {}
                    }
                }
            }).start();
        }
    }
}
