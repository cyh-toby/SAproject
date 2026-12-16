/**
 * Run with JDK 17: java examples/MergeProbe.java
 * Four hand-written versions of a small Java API. The public operation is void.
 * Contract: a requested limit of zero means all rows, and 0 <= written <= available.
 * This is a synthetic case, not a reproduction of jsoup or a Git parser.
 */
public class MergeProbe {
    static class Request { int limit; }
    static class Report { int written; }

    // Each method models one independently editable location.
    static class Base {
        void configure(Request r, int requested) { r.limit = requested; }
        void write(Request r, Report out, int available) {
            out.written = r.limit <= 0 ? available : Math.min(r.limit, available);
        }
        public final void export(int requested, int available, Report out) {
            Request r = new Request();
            configure(r, requested);
            write(r, out, available);
        }
    }
    static class Left extends Base {
        @Override void configure(Request r, int requested) {
            r.limit = requested == 0 ? -1 : requested;
        }
    }
    static class Right extends Base {
        @Override void write(Request r, Report out, int available) {
            out.written = r.limit == 0 ? available : Math.min(r.limit, available);
        }
    }
    static class Merged extends Left {
        @Override void write(Request r, Report out, int available) {
            out.written = r.limit == 0 ? available : Math.min(r.limit, available);
        }
    }

    static int observe(Base version, int requested, int available) {
        var out = new Report();
        version.export(requested, available, out);
        return out.written;
    }

    public static void main(String[] args) {
        int total = 0, witnesses = 0;
        for (int requested = 0; requested <= 8; requested++) {
            for (int available = 1; available <= 8; available++) {
                int b = observe(new Base(), requested, available);
                int l = observe(new Left(), requested, available);
                int r = observe(new Right(), requested, available);
                int m = observe(new Merged(), requested, available);
                total++;
                int expected = requested == 0 ? available : Math.min(requested, available);
                if (b != expected || l != expected || r != expected) throw new AssertionError();
                if (l == b && r == b && m != b) {
                    if (witnesses++ == 0)
                        System.out.printf("requested=%d available=%d => B=%d L=%d R=%d M=%d%n",
                                requested, available, b, l, r, m);
                    if (m >= 0) throw new AssertionError("Expected a negative row count");
                }
            }
        }
        System.out.printf("inputs=%d mergeOnlyDifferences=%d%n", total, witnesses);
        if (witnesses != 8) throw new AssertionError();
    }
}
