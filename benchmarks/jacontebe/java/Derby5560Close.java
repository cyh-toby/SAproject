// DERBY-5560. Closing either view of a connection reaches the other.
public class Derby5560Close {
    static final class Logical {
        synchronized void close(Pooled pool, int closed, int pending) {
            if (closed == 0 && pending == 0) pool.recycle();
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
