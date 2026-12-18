package deadlock.model;

/** A CUT never completes. Only cuts marked unknown represent gaps inside the bounds. */
public record Event(int id, int tid, Kind kind, SourceSite site,
                    Expr guard, Expr arg, boolean unknown, String reason) {
    public static final String WAIT_DEPTH = "more wait-loop iterations needed";

    public enum Kind {
        REQUIRE, RELEASE, CREATE, JOIN, READ, WRITE, ITER, EXIT, CUT,
        WAIT, REACQUIRE, NOTIFY, NOTIFY_ALL;

        public boolean acquires() { return this == REQUIRE || this == REACQUIRE; }
        public boolean releases() { return this == RELEASE || this == WAIT; }
        public boolean signals() { return this == NOTIFY || this == NOTIFY_ALL; }
    }
}
