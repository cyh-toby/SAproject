public class SiblingPublication {
    private Item latest;

    private static class Item {
        final int key;
        Item(int key) { this.key = key; }
    }

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        SiblingPublication box = new SiblingPublication();
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            Item item;
            synchronized (box) { item = box.latest; }
            if (item != null && item.key == -9) synchronized (gate) {}
        });
        Thread writer = new Thread(() -> {
            synchronized (box) { box.latest = new Item(x); }
        });
        synchronized (gate) {
            reader.start();
            writer.start();
            reader.join();
        }
        writer.join();
    }
}
