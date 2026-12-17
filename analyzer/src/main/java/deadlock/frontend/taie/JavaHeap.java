package deadlock.frontend.taie;

import deadlock.model.Expr;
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
import java.util.ArrayList;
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
    record Element(Expr index, Object value) {}

    static final class Ref {
        final int id;
        final Type type;
        private final Map<Object, Object> fields = new HashMap<>();
        private boolean published;
        Expr length;
        Expr decimal;
        boolean commandLine;
        private final List<Element> elements = new ArrayList<>();
        List<Element> initialArguments() { return List.copyOf(elements); }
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
            return defaultValue(type);
        }

        private Object defaultValue(Type type) {
            if (type instanceof ReferenceType) return Null.VALUE;
            return switch (type.getName()) {
                case "boolean", "byte", "short", "char", "int" -> Expr.ZERO;
                case "long" -> 0L;
                default -> throw unsupported("field type " + type);
            };
        }

        void write(int tid, Object key, Object value) {
            if (published || creator != tid) throw unsupported("write to shared object #" + id + " at " + key);
            fields.put(key, value);
        }

        void checkIndex(Expr index, JavaDecisions path) {
            path.require(Expr.and(Expr.of(Expr.Op.GE, index, Expr.ZERO), Expr.of(Expr.Op.LT, index, length)),
                    "array index out of bounds");
        }

        // A sparse array is a sequence of writes. Split only on bounds and
        // aliases, even if a valid index can take billions of distinct values.
        Object load(Expr index, JavaDecisions path) {
            checkIndex(index, path);
            for (int i = elements.size() - 1; i >= 0; i--) {
                var element = elements.get(i);
                if (path.test(Expr.of(Expr.Op.EQ, index, element.index))) return element.value;
            }
            if (commandLine) throw unsupported("unknown command-line slot; set arg-count");
            return defaultValue(((ArrayType) type).elementType());
        }

        void store(int tid, Expr index, Object value) {
            if (published || creator != tid) throw unsupported("write to shared array #" + id);
            elements.add(new Element(index, value));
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

    Ref array(ArrayType type, Expr length, int tid) {
        var ref = allocate(type, tid);
        ref.length = length;
        return ref;
    }

    Ref classObject(Type type) {
        return classes.computeIfAbsent(type, t -> allocate(
                World.get().getTypeSystem().getClassType("java.lang.Class"), 0));
    }

    Object literal(Literal value) {
        if (value instanceof IntLiteral i) return Expr.constant(i.getValue());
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
            for (var element : r.elements) pending.add(element.value);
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

    static Expr integer(Object value) {
        if (value instanceof Expr i) return i;
        throw unsupported("expected int");
    }

    static UnsupportedOperationException unsupported(String reason) {
        return new UnsupportedOperationException(reason);
    }
}
