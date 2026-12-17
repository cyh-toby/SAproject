// DERBY-5560. Closing either view of a connection reaches the other.
public class Derby5560CloseSafe {
    static final class Logical {
        void close(Pooled pool, int closed, int pending) {
            boolean recycle;
            synchronized (this) {
                recycle = closed == 0 && pending == 0;
            }
            if (recycle) pool.recycle();
        }

        synchronized void detach() {}
    }

    static class Pooled {
        synchronized void recycle() {}

        synchronized void close(Logical logical) {
            logical.detach();
        }
    }

    static final class XaPooled extends Pooled {
        @Override
        synchronized void close(Logical logical) {
            super.close(logical);
        }
    }

    public static void main(int closed, int pending) {
        Logical logical = new Logical();
        Pooled pool = new XaPooled();
        new Thread(() -> logical.close(pool, closed, pending)).start();
        new Thread(() -> pool.close(logical)).start();
    }
}
