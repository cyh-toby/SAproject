package deadlock.model;

/** A CUT never completes. Only cuts marked unknown represent gaps inside the bounds. */
public record Event(int id, int tid, Kind kind, SourceSite site,
                    Expr guard, Expr arg, boolean unknown, String reason) {
    public enum Kind { REQUIRE, RELEASE, CREATE, JOIN, READ, WRITE, ITER, EXIT, CUT }
}
