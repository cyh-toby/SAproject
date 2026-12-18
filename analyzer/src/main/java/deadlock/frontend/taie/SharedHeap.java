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
 * A persistent snapshot of the NON-shared Java state. Frames can share a snapshot
 * until a local store, thread construction, publication or array promotion.
 * Scalar snapshots contain only speculative pre-start initializer values.
 * All concurrent modifications are represented by guarded events.
 */
final class SharedHeap {
    record Field(Ref owner, String signature) {}
    record Element(Expr index, Object value) {}

    final Map<Field, Object> fields;
    final Map<Ref, List<Element>> elements;
    final Map<Ref, Ref> runnables;
    final Set<Ref> published;
    final Set<Ref> staticRoots;
    final Map<Ref, String> globals;

    SharedHeap() {
        fields = new HashMap<>();
        elements = new HashMap<>();
        runnables = new HashMap<>();
        published = new HashSet<>();
        staticRoots = new HashSet<>();
        globals = new HashMap<>();
    }

    private SharedHeap(SharedHeap source) {
        fields = new HashMap<>(source.fields);
        elements = new HashMap<>(source.elements);
        runnables = new HashMap<>(source.runnables);
        published = new HashSet<>(source.published);
        staticRoots = new HashSet<>(source.staticRoots);
        globals = new HashMap<>(source.globals);
    }

    SharedHeap bind(Ref thread, Ref target) {
        var next = new SharedHeap(this);
        next.runnables.put(thread, target);
        return next;
    }

    boolean shared(int tid, Ref owner) {
        return published.contains(owner) || owner.creator != tid;
    }

    SharedHeap put(int tid, Field field, Object value, boolean isStatic) {
        if (!isStatic && shared(tid, field.owner)) {
            throw unsupported("write to shared instance field " + field.signature);
        }
        var next = new SharedHeap(this);
        next.fields.put(field, value);
        if (isStatic) {
            next.staticRoots.add(field.owner);
            if (value instanceof Ref r && r.type instanceof ArrayType array && scalar(array.elementType().getName())) {
                next.globals.putIfAbsent(r, field.signature + "#" + r.id);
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

    SharedHeap store(int tid, Ref ref, Expr index, Object value) {
        if (published.contains(ref) || ref.creator != tid) throw unsupported("write to shared non-global array");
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

    SharedHeap publish(Ref thread) {
        var next = new SharedHeap(this);
        var todo = new ArrayDeque<Object>();
        todo.add(thread);
        todo.addAll(staticRoots);
        while (!todo.isEmpty()) {
            if (!(todo.remove() instanceof Ref r) || !next.published.add(r)) continue;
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
