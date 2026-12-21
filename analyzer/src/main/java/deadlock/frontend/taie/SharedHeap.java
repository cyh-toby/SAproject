package deadlock.frontend.taie;

import deadlock.model.Expr;
import pascal.taie.language.type.ArrayType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static deadlock.frontend.taie.JavaHeap.*;

/**
 * Persistent private heap and publication snapshots. Concurrent stores go
 * through events, never into another thread's snapshot.
 */
final class SharedHeap {
    record Field(Ref owner, String signature) {}
    record Element(Expr index, Object value) {}

    final Map<Field, Object> fields;
    final Map<Ref, List<Element>> elements;
    final Map<Ref, Ref> runnables;
    final Set<Ref> published;
    final Set<Ref> staticRoots;
    final Set<Ref> globals;

    SharedHeap() {
        fields = new HashMap<>();
        elements = new HashMap<>();
        runnables = new HashMap<>();
        published = new HashSet<>();
        staticRoots = new HashSet<>();
        globals = new HashSet<>();
    }

    private SharedHeap(SharedHeap source) {
        fields = new HashMap<>(source.fields);
        elements = new HashMap<>(source.elements);
        runnables = new HashMap<>(source.runnables);
        published = new HashSet<>(source.published);
        staticRoots = new HashSet<>(source.staticRoots);
        globals = new HashSet<>(source.globals);
    }

    /**
     * Join two mutually exclusive snapshots. Shared writes remain guarded
     * events. Only scalar bindings in an otherwise identical heap can differ.
     */
    SharedHeap merge(Expr guard, SharedHeap previous) {
        if (this == previous) return this;
        if (fields.size() != previous.fields.size() || !published.equals(previous.published)
                || !staticRoots.equals(previous.staticRoots) || !globals.equals(previous.globals)
                || !runnables.equals(previous.runnables) || !elements.equals(previous.elements)) return null;
        var result = this;
        for (var entry : fields.entrySet()) {
            var value = entry.getValue();
            var old = previous.fields.get(entry.getKey());
            if (value == old) continue;
            if (!(value instanceof Expr x) || !(old instanceof Expr y)) return null;
            if (x.op() == Expr.Op.CONST && y.op() == Expr.Op.CONST && x.value() == y.value()) continue;
            if (result == this) result = new SharedHeap(this);
            result.fields.put(entry.getKey(), Expr.of(Expr.Op.ITE, guard, x, y));
        }
        return result;
    }

    SharedHeap bind(Ref thread, Ref target) {
        var next = new SharedHeap(this);
        next.runnables.put(thread, target);
        return next;
    }

    boolean shared(int tid, Ref owner) {
        return published.contains(owner) || owner.creator != tid;
    }

    SharedHeap put(Field field, Object value, boolean isStatic) {
        var next = new SharedHeap(this);
        next.fields.put(field, value);
        if (isStatic) {
            next.staticRoots.add(field.owner);
            if (value instanceof Ref r && r.type instanceof ArrayType array && scalar(array.elementType().getName())) {
                next.globals.add(r);
            }
        }
        return next;
    }

    static boolean scalar(String type) {
        return switch (type) {
            case "boolean", "byte", "char", "short", "int" -> true;
            default -> false;
        };
    }

    SharedHeap store(Ref ref, Expr index, Object value) {
        var next = new SharedHeap(this);
        // A private overwrite kills the old reference, including for publication.
        // Keep possible aliases, dropping only proven matches.
        var writes = new ArrayList<>(elements.getOrDefault(ref, List.of()));
        writes.removeIf(e -> index == e.index || (index.op() == Expr.Op.CONST
                && e.index.op() == Expr.Op.CONST && index.value() == e.index.value()));
        writes.add(new Element(index, value));
        next.elements.put(ref, List.copyOf(writes));
        return next;
    }

    SharedHeap publish(int tid, Ref root, boolean start) {
        if (!start && shared(tid, root)) return this;
        var next = new SharedHeap(this);
        var todo = new ArrayDeque<Object>();
        todo.add(root);
        if (start) todo.addAll(staticRoots);
        while (!todo.isEmpty()) {
            // Only the creator can promote a private snapshot. A forwarded
            // object from another worker is already shared, but its fields
            // may be missing here. Never bless an empty snapshot as initial.
            if (!(todo.remove() instanceof Ref r) || r.creator != tid || !next.published.add(r)) continue;
            fields.forEach((k, v) -> { if (k.owner == r) todo.add(v); });
            for (var e : elements.getOrDefault(r, List.of())) todo.add(e.value);
            if (runnables.get(r) != null) todo.add(runnables.get(r));
            if (r.lambda != null) {
                todo.addAll(r.lambda.args());
                if (r.lambda.receiver() != null) todo.add(r.lambda.receiver());
            }
        }
        return next;
    }
}
