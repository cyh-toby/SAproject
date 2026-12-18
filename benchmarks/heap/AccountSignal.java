public class AccountSignal {
    private int balance = 11;

    public static void main(String[] args) throws InterruptedException {
        int delta = Integer.parseInt(args[0]);
        AccountSignal account = new AccountSignal();
        AccountSignal alias = account;
        Object gate = new Object();
        Thread reader = new Thread(() -> {
            int amount;
            synchronized (account) { amount = account.balance; }
            if (amount == 84) synchronized (gate) {}
        });
        synchronized (gate) {
            synchronized (account) {
                reader.start();
                alias.balance += delta;
            }
            reader.join();
        }
    }
}
