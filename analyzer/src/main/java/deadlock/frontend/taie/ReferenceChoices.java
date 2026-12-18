package deadlock.frontend.taie;

import deadlock.model.Expr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static deadlock.frontend.taie.JavaHeap.*;

/**
 * Discover concrete receiver alternatives while building the guarded graph.
 * The scheduling formula, not this work list, decides which store supplied a
 * read. A writer visited later can even allocate a previously unknown object.
 */
final class ReferenceChoices {
    private record Write(Expr index, Object value) {}
    private record Reader(int slot, int tid, Expr index, Consumer<Object> resume, Set<Object> seen) {}

    private final Map<String, List<Write>> writes = new HashMap<>();
    private final Map<String, List<Reader>> readers = new HashMap<>();
    private final Map<Object, BitSet> dependencies = new HashMap<>();
    private final ArrayDeque<Runnable> work = new ArrayDeque<>();
    private final Runnable check;

    ReferenceChoices(Runnable check) {
        this.check = check;
    }

    // The allocation of a fresh identity is unique. Its prerequisites
    // survive copies through other fields. A particular store, in contrast,
    // is not a prerequisite when another store can supply the same identity.
    void allocated(Ref fresh, BitSet after) {
        if (!after.isEmpty()) dependencies.put(fresh, after);
    }

    BitSet prerequisites(BitSet before, int slot, Object value) {
        var after = (BitSet) before.clone();
        after.set(slot);
        var producer = dependencies.get(value);
        if (producer != null) after.or(producer);
        return after;
    }

    void store(String name, Expr index, int tid, Object value) {
        var write = new Write(index, value);
        writes.computeIfAbsent(name, k -> new ArrayList<>()).add(write);
        for (var reader : readers.getOrDefault(name, List.of())) {
            // A later store on this same local trace cannot precede the read.
            if (reader.tid != tid) offer(reader, write);
        }
    }

    void load(String name, Expr index, int tid, int slot, boolean initialNull, Consumer<Object> resume) {
        var reader = new Reader(slot, tid, index, resume, new HashSet<>());
        readers.computeIfAbsent(name, k -> new ArrayList<>()).add(reader);
        // A definite pre-publication assignment hides the default null.
        // Explicit null stores, including later ones, still use offer().
        if (initialNull) offer(reader, new Write(index, Null.VALUE));
        for (var write : writes.getOrDefault(name, List.of())) offer(reader, write);
    }

    private void offer(Reader reader, Write write) {
        check.run();
        if (reader.index != null && reader.index.op() == Expr.Op.CONST
                && write.index.op() == Expr.Op.CONST && reader.index.value() != write.index.value()) return;
        // Otherwise two readers that allocate and publish a replacement
        // could recursively instantiate one another without any SC execution.
        var producer = dependencies.get(write.value);
        if (producer != null && producer.get(reader.slot)) return;
        if (reader.seen.add(write.value)) {
            if (work.size() >= 200_000) throw new IllegalStateException("Shared Java reference expansion limit");
            work.add(() -> reader.resume.accept(write.value));
        }
    }

    boolean advance() {
        var next = work.poll();
        if (next == null) return false;
        check.run();
        next.run();
        return true;
    }
}
