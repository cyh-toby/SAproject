package deadlock.frontend.taie;

import deadlock.model.Expr;
import deadlock.model.PathContext;
import deadlock.model.SourceSite;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Per-analysis identities. Mutable values belong to the individual pass's memory model. */
final class JavaHeap {
    enum Null { VALUE }
    record Target(JMethod method, Ref receiver, List<Object> args) {}
    record Element(Expr index, Object value) {}

    static final class Ref {
        final int id;
        final Type type;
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

        void checkIndex(Expr index, JavaDecisions path) {
            path.require(Expr.and(Expr.of(Expr.Op.GE, index, Expr.ZERO), Expr.of(Expr.Op.LT, index, length)),
                    "array index out of bounds");
        }

        Object argument(Expr index, JavaDecisions path) {
            for (int i = elements.size() - 1; i >= 0; i--) {
                var element = elements.get(i);
                if (path.test(Expr.of(Expr.Op.EQ, index, element.index))) return element.value;
            }
            throw unsupported("unknown command-line slot; set arg-count");
        }

        void addArgument(Expr index, Object value) {
            elements.add(new Element(index, value));
        }
    }

    static Object defaultValue(Type type) {
        if (type instanceof ReferenceType) return Null.VALUE;
        return switch (type.getName()) {
            case "boolean", "byte", "short", "char", "int" -> Expr.ZERO;
            case "long" -> 0L;
            default -> throw unsupported("field type " + type);
        };
    }

    private int next = 1;
    PathContext context;
    java.util.function.Supplier<SourceSite> site;
    private final Map<Type, Ref> classes = new HashMap<>();
    private final Map<String, Ref> strings = new HashMap<>();
    private final Map<String, Ref> streams = new HashMap<>();

    Ref stream(String name) {
        return streams.computeIfAbsent(name, k -> singleton(
                World.get().getTypeSystem().getClassType("java.io.PrintStream"), "stream:" + k));
    }

    Ref allocate(Type type, int tid) {
        if (context != null) context.allocate(tid, site.get(), type.getName());
        return new Ref(next++, type, tid);
    }

    private Ref singleton(Type type, String key) {
        if (context != null) context.singleton(key);
        return new Ref(next++, type, 0);
    }

    Ref array(ArrayType type, Expr length, int tid) {
        var ref = allocate(type, tid);
        ref.length = length;
        return ref;
    }

    Ref classObject(Type type) {
        return classes.computeIfAbsent(type, t -> singleton(
                World.get().getTypeSystem().getClassType("java.lang.Class"), "class:" + t.getName()));
    }

    Object literal(Literal value) {
        if (value instanceof IntLiteral i) return Expr.constant(i.getValue());
        if (value instanceof LongLiteral l) return l.getValue();
        if (value instanceof NullLiteral) return Null.VALUE;
        if (value instanceof ClassLiteral c) return classObject(c.getTypeValue());
        if (value instanceof StringLiteral s) {
            return strings.computeIfAbsent(s.getString(), k -> singleton(s.getType(), "literal:" + k));
        }
        throw unsupported("literal " + value);
    }

    static Ref ref(Object value) {
        if (LightMemory.use(value) instanceof Ref r) return r;
        throw unsupported("null or invalid receiver");
    }

    static Expr integer(Object value) {
        if (LightMemory.use(value) instanceof Expr i) return i;
        throw unsupported("expected int");
    }

    static UnsupportedOperationException unsupported(String reason) {
        return new UnsupportedOperationException(reason);
    }
}
