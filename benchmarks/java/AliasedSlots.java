public class AliasedSlots implements Runnable {
    private final Object[] buckets;
    private final int shard;
    private final int ticket;

    private AliasedSlots(Object[] buckets, int shard, int ticket) {
        this.buckets = buckets;
        this.shard = shard;
        this.ticket = ticket;
    }

    @Override public void run() {
        if (ticket == shard + 17) {
            synchronized (buckets[shard]) {}
        }
    }

    public static void main(int shard, int ticket) throws InterruptedException {
        if (shard < 0 || shard >= 4) return;
        Object[] buckets = {new Object(), new Object(), new Object(), new Object()};
        Thread worker = new Thread(new AliasedSlots(buckets, shard, ticket));
        synchronized (buckets[(ticket ^ shard) & 3]) {
            worker.start();
            worker.join();
        }
    }
}
