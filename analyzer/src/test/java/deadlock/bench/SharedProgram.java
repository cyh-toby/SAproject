package deadlock.bench;

import java.util.ArrayList;
import java.util.List;

import static deadlock.bench.SharedProgram.Op.*;

/**
 * Finite, loop-free Java programs for differential testing. Each program can
 * distinguish x == 73 from x != 73 and no other partition of the int domain.
 * The count family never stores x itself. It uses the input only as a guard.
 */
record SharedProgram(String name, String family, List<List<Op>> threads) {
    enum Op {
        A("synchronized (a) {"), B("synchronized (b) {"), UNLOCK_A("}"), UNLOCK_B("}"),
        START("first.start();"), START_HELPER("helper.start();"),
        JOIN("try { first.join(); } catch (InterruptedException e) { throw new AssertionError(e); }"),
        JOIN_HELPER("helper.join();"),
        WRITE("data = x;"), ZERO("data = 0;"), SEED("data = 73;"),
        SIGNAL("ready = x == 73;"), CLEAR("ready = false;"), SET("ready = true;"),
        SNAPSHOT("int saved = data;"), INCREMENT("data = saved + 1;"),
        IF_INPUT("if (x == 73) {"), IF_DATA("if (data == 73) {"),
        IF_OTHER("if (data != 73) {"), IF_SAVED("if (saved == 73) {"),
        IF_READY("if (ready) {"), IF_NOT_READY("if (!ready) {"),
        IF_RISE("if (saved != 73 && data == 73) {"), IF_FALL("if (saved == 73 && data != 73) {"),
        IF_ZERO("if (data == 0) {"), IF_ONE("if (data == 1) {"), IF_TWO("if (data == 2) {"),
        END_IF("}"), EXIT(""); // EXIT is implicit on return.

        final String source;
        Op(String source) { this.source = source; }
    }

    static List<SharedProgram> generate() {
        var out = new ArrayList<SharedProgram>();
        // An overwrite may happen before start, between the two requests, or after
        // an acquisition that cannot complete when the supposed cycle is reached.
        var order = List.of(START, A, B, UNLOCK_B, UNLOCK_A);
        for (var reader : List.of(
                List.of(B, IF_DATA, A, UNLOCK_A, END_IF, UNLOCK_B),
                List.of(B, IF_OTHER, A, UNLOCK_A, END_IF, UNLOCK_B),
                List.of(SNAPSHOT, B, IF_SAVED, A, UNLOCK_A, END_IF, UNLOCK_B))) {
            insertWrites(out, "order", order, WRITE, ZERO, reader);
        }
        for (var gate : List.of(IF_READY, IF_NOT_READY)) {
            insertWrites(out, "join", List.of(A, START, JOIN, UNLOCK_A), SIGNAL, CLEAR,
                    List.of(gate, A, UNLOCK_A, END_IF));
        }

        // The helper can enable a cycle between two other threads, or a join
        // can force its signal to be overwritten before the consumer starts.
        for (var main : List.of(
                List.of(START_HELPER, START, A, B, UNLOCK_B, UNLOCK_A),
                List.of(START_HELPER, JOIN_HELPER, START, A, B, UNLOCK_B, UNLOCK_A),
                List.of(START_HELPER, JOIN_HELPER, CLEAR, START, A, B, UNLOCK_B, UNLOCK_A))) {
            for (int i = 0; i <= main.size(); i++) {
                var row = new ArrayList<>(main);
                row.add(i, WRITE);
                add(out, "relay", row, List.of(B, IF_READY, A, UNLOCK_A, END_IF, UNLOCK_B),
                        List.of(IF_DATA, SET, END_IF));
            }
        }

        // With neither seed, a speculative true/true solution would require a
        // cyclic read-from order. No thread can execute either enabling write.
        for (var seed : List.of(List.<Op>of(), List.of(SET), List.of(SEED), List.of(SET, SEED))) {
            var main = new ArrayList<>(seed);
            main.addAll(List.of(START, A, IF_READY, WRITE, B, UNLOCK_B, END_IF, UNLOCK_A));
            add(out, "mutual", main, List.of(B, IF_DATA, SET, A, UNLOCK_A, END_IF, UNLOCK_B), List.of());
        }

        // A plain increment is a read and a write. With no lock around the
        // pair, two concurrent increments can produce either one or two.
        for (var mode : List.of("parallel", "serial", "protected")) {
            var increment = mode.equals("protected")
                    ? List.of(B, SNAPSHOT, INCREMENT, UNLOCK_B) : List.of(SNAPSHOT, INCREMENT);
            var main = new ArrayList<>(List.of(START));
            if (mode.equals("serial")) main.add(JOIN);
            main.add(IF_INPUT);
            main.addAll(increment);
            main.add(END_IF);
            if (!mode.equals("serial")) main.add(JOIN);
            main.addAll(List.of(A, START_HELPER, JOIN_HELPER, UNLOCK_A));
            for (var gate : List.of(IF_ZERO, IF_ONE, IF_TWO)) {
                add(out, "count", main, increment, List.of(gate, A, UNLOCK_A, END_IF));
            }
        }

        // Two distinct loads must observe a realizable time-ordered pair of values.
        for (var writes : List.of(List.of(WRITE), List.of(WRITE, ZERO))) {
            var main = new ArrayList<>(List.of(START, A));
            main.addAll(writes);
            main.addAll(List.of(B, UNLOCK_B, UNLOCK_A));
            for (var gate : List.of(IF_RISE, IF_FALL)) {
                for (var first : List.of(List.of(SNAPSHOT, B), List.of(B, SNAPSHOT))) {
                    var worker = new ArrayList<>(first);
                    worker.addAll(List.of(gate, A, UNLOCK_A, END_IF, UNLOCK_B));
                    add(out, "twice", main, worker, List.of());
                }
            }
        }

        // T0 -> helper -> first -> T0. A signal after helper.join() is too late.
        var chain = List.of(A, START, START_HELPER, JOIN_HELPER, UNLOCK_A);
        for (int i = 0; i <= chain.size(); i++) {
            var main = new ArrayList<>(chain);
            main.add(i, SET);
            main.add(0, WRITE);
            add(out, "chain", main, List.of(IF_DATA, A, UNLOCK_A, END_IF),
                    List.of(IF_READY, JOIN, END_IF));
        }
        return List.copyOf(out);
    }

    private static void insertWrites(List<SharedProgram> out, String family, List<Op> main,
                                     Op write, Op clear, List<Op> worker) {
        for (int i = 0; i <= main.size(); i++) {
            var row = new ArrayList<>(main);
            row.add(i, write);
            add(out, family, row, worker, List.of());
            for (int j = i + 1; j <= row.size(); j++) {
                var overwritten = new ArrayList<>(row);
                overwritten.add(j, clear);
                add(out, family, overwritten, worker, List.of());
            }
        }
    }

    private static void add(List<SharedProgram> out, String family, List<Op> main,
                            List<Op> first, List<Op> helper) {
        out.add(new SharedProgram("Shared_" + family + "_" + out.size(), family,
                List.of(List.copyOf(main), List.copyOf(first), List.copyOf(helper))));
    }

    String source() {
        var out = new StringBuilder("public class " + name + " {\n");
        out.append("    static int data;\n    static volatile boolean ready;\n")
                .append("    public static void main(int x) throws InterruptedException {\n")
                .append("        Object a = new Object(), b = new Object();\n");
        for (int tid = 1; tid < threads.size(); tid++) {
            if (threads.get(tid).isEmpty()) continue;
            out.append("        Thread ").append(tid == 1 ? "first" : "helper").append(" = new Thread(() -> {\n");
            emit(out, threads.get(tid), 3);
            out.append("        });\n");
        }
        emit(out, threads.get(0), 2);
        return out.append("    }\n}\n").toString();
    }

    private static void emit(StringBuilder out, List<Op> row, int indent) {
        for (var op : row) {
            if (op.source.equals("}")) indent--;
            out.append("    ".repeat(indent)).append(op.source).append('\n');
            if (op.source.endsWith("{")) indent++;
        }
    }
}
