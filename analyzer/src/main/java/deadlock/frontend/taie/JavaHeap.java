package deadlock.frontend.taie;

import pascal.taie.World;
import pascal.taie.ir.exp.ClassLiteral;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.exp.Literal;
import pascal.taie.ir.exp.LongLiteral;
import pascal.taie.ir.exp.NullLiteral;
import pascal.taie.ir.exp.StringLiteral;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ReferenceType;
import pascal.taie.language.type.Type;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-analysis allocation identities. Only values whose contents do not depend on
 * the interleaving can be read while building independent local traces.
 */
final class JavaHeap {
    enum Null { VALUE }
    record Target(JMethod method, Ref receiver, List<Object> args) {}

    static final class Ref {
        final int id;
        final Type type;
        private final Map<Object, Object> fields = new HashMap<>();
        private boolean published;
        int length = -1;
        Target lambda;
        Ref runnable;
        final int creator;

        private Ref(int id, Type type, int creator) {
            this.id = id;
            this.type = type;
            this.creator = creator;
        }

        Object read(Object key, Type type) {
            Object value = fields.get(key);
            if (value != null) return value;
            if (type instanceof ReferenceType) return Null.VALUE;
            return switch (type.getName()) {
                case "boolean", "byte", "short", "char", "int" -> 0;
                case "long" -> 0L;
                default -> throw unsupported("field type " + type);
            };
        }

        void write(int tid, Object key, Object value) {
            if (published || creator != tid) throw unsupported("write to shared object #" + id + " at " + key);
            fields.put(key, value);
        }

        void checkIndex(int index) {
            if (index < 0 || index >= length) throw unsupported("array bounds at index " + index);
        }
    }

    private int next = 1;
    private final Map<Type, Ref> classes = new HashMap<>();
    private final Map<String, Ref> strings = new HashMap<>();
    private final Map<String, Ref> streams = new HashMap<>();

    Ref stream(String name) {
        return streams.computeIfAbsent(name, k -> allocate(
                World.get().getTypeSystem().getClassType("java.io.PrintStream"), 0));
    }

    Ref allocate(Type type, int tid) {
        return new Ref(next++, type, tid);
    }

    Ref array(ArrayType type, int length, int tid) {
        if (length < 0) throw unsupported("negative array size");
        var ref = allocate(type, tid);
        ref.length = length;
        return ref;
    }

    Ref classObject(Type type) {
        return classes.computeIfAbsent(type, t -> allocate(
                World.get().getTypeSystem().getClassType("java.lang.Class"), 0));
    }

    Object literal(Literal value) {
        if (value instanceof IntLiteral i) return i.getValue();
        if (value instanceof LongLiteral l) return l.getValue();
        if (value instanceof NullLiteral) return Null.VALUE;
        if (value instanceof ClassLiteral c) return classObject(c.getTypeValue());
        if (value instanceof StringLiteral s) {
            return strings.computeIfAbsent(s.getString(), k -> allocate(s.getType(), 0));
        }
        throw unsupported("literal " + value);
    }

    // Freeze the entire reachable object graph, not just final references.
    // The new worker can see its Thread, its Runnable, captures and statics.
    void publish(Ref thread) {
        var pending = new ArrayDeque<Object>();
        pending.add(thread);
        pending.addAll(classes.values());
        while (!pending.isEmpty()) {
            if (!(pending.remove() instanceof Ref r) || r.published) continue;
            r.published = true;
            pending.addAll(r.fields.values());
            if (r.runnable != null) pending.add(r.runnable);
            if (r.lambda != null) {
                pending.addAll(r.lambda.args());
                if (r.lambda.receiver() != null) pending.add(r.lambda.receiver());
            }
        }
    }

    static Ref ref(Object value) {
        if (value instanceof Ref r) return r;
        throw unsupported("null or invalid receiver");
    }

    static int integer(Object value) {
        if (value instanceof Integer i) return i;
        throw unsupported("expected int");
    }

    static UnsupportedOperationException unsupported(String reason) {
        return new UnsupportedOperationException(reason);
    }
}
