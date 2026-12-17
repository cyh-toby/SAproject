// DBCP-65. The pool invokes a callback on the owner of an idle statement.
public class Dbcp65EvictionSafe {
    static final class Statement {
        final Connection owner;

        Statement(Connection owner) {
            this.owner = owner;
        }

        void passivate() {
            owner.removeTrace();
        }
    }

    static final class Pool {
        synchronized void borrow() {}

        void evict(Statement candidate) {
            Statement idle;
            synchronized (this) {
                idle = candidate;
            }
            idle.passivate();
        }
    }

    static final class Connection {
        synchronized void prepare(Pool pool) {
            pool.borrow();
        }

        synchronized void removeTrace() {}
    }

    public static void main(int request, int eviction) {
        Pool pool = new Pool();
        Connection[] owners = {new Connection(), new Connection()};
        Statement idle = new Statement(owners[eviction & 1]);
        new Thread(() -> owners[request & 1].prepare(pool)).start();
        new Thread(() -> pool.evict(idle)).start();
    }
}
