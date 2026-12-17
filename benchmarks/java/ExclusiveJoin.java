public class ExclusiveJoin {
    public static void main(int command, int token) throws InterruptedException {
        Thread owner = Thread.currentThread();
        Thread worker = new Thread(() -> {
            if (token + command == 541) {
                try {
                    owner.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        worker.start();
        switch (command) {
            case 25:
                return;
            case 125:
                if (token != 416) worker.join();
                break;
            default:
                break;
        }
    }
}
