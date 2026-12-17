package deadlock.frontend.taie;

import deadlock.model.Expr;
import deadlock.model.SourceSite;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Goto;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.Nop;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.StoreArray;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ReferenceType;
import pascal.taie.language.type.Type;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static deadlock.frontend.taie.JavaHeap.*;

/** One ordinary Java invocation. Local execution is deterministic for fixed arguments. */
final class JavaFrame {
    record Code(CFG<Stmt> cfg, LoopEntries loops) {
        static Code of(JMethod method) {
            var cfg = TaiEFrontend.normalCfg(method.getIR());
            boolean marked = cfg.getIR().invokes(false).anyMatch(call -> call.isStatic()
                    && MethodLowering.isMarker(call.getMethodRef().resolveNullable()));
            return new Code(cfg, marked ? null : new LoopEntries(cfg));
        }
    }

    final Code code;
    final List<Integer> calls;
    final Map<Var, Object> locals = new HashMap<>();
    private Stmt previous;
    Stmt stmt;

    JavaFrame(Code code, Target target, List<Integer> calls) {
        this.code = code;
        this.calls = calls;
        var ir = code.cfg.getIR();
        if (ir.getParams().size() != target.args().size()) throw unsupported("mismatched invocation");
        if (!target.method().isStatic()) locals.put(ir.getThis(), ref(target.receiver()));
        for (int i = 0; i < ir.getParams().size(); i++) locals.put(ir.getParams().get(i), target.args().get(i));
        previous = code.cfg.getEntry();
        stmt = ir.getStmt(0);
    }

    Object value(Var v) {
        var result = locals.get(v);
        if (result == null) throw unsupported("unbound Java local " + v);
        return result;
    }

    SourceSite site(int iterations) {
        return new SourceSite(code.cfg.getMethod().getSignature(), stmt.getIndex(),
                stmt.getLineNumber(), calls, iterations);
    }

    int entries() {
        if (code.loops == null) return 0;
        for (var edge : code.cfg.getInEdgesOf(stmt)) {
            if (edge.source() == previous) return code.loops.count(edge);
        }
        throw unsupported("missing normal edge to " + stmt);
    }

    void advance() {
        boolean branch = stmt instanceof If test && binary(test.getCondition()) != 0;
        for (var edge : code.cfg.getOutEdgesOf(stmt)) {
            if (code.cfg.isExit(edge.target()) || (edge.getKind() == CFGEdge.Kind.IF_TRUE) != branch) continue;
            previous = stmt;
            stmt = edge.target();
            return;
        }
        throw unsupported("missing normal successor of " + stmt);
    }

    private int binary(BinaryExp exp) {
        Object a = value(exp.getOperand1()), b = value(exp.getOperand2());
        var op = Expr.Op.valueOf(((Enum<?>) exp.getOperator()).name());
        if ((a instanceof Ref || a == Null.VALUE) && (b instanceof Ref || b == Null.VALUE)) {
            if ((a instanceof Ref x && x.lambda != null) || (b instanceof Ref y && y.lambda != null)) {
                throw unsupported("identity comparison of a lambda");
            }
            return switch (op) {
                case EQ -> a == b ? 1 : 0;
                case NE -> a != b ? 1 : 0;
                default -> throw unsupported("object comparison " + exp);
            };
        }
        int x = integer(a), y = integer(b);
        if ((op == Expr.Op.DIV || op == Expr.Op.REM) && y == 0) throw unsupported("division by zero");
        return Expr.of(op, Expr.constant(x), Expr.constant(y)).value();
    }

    static Object checked(Type type, Object value) {
        if (type instanceof ReferenceType) {
            if (value == Null.VALUE || World.get().getTypeSystem().isSubtype(type, ref(value).type)) return value;
            throw unsupported("invalid reference conversion to " + type);
        }
        return switch (type.getName()) {
            case "int" -> integer(value);
            case "boolean" -> integer(value) & 1;
            case "byte" -> (int) (byte) integer(value);
            case "short" -> (int) (short) integer(value);
            case "char" -> (int) (char) integer(value);
            default -> throw unsupported("primitive conversion to " + type);
        };
    }

    void local(JavaHeap heap, int tid) {
        if (stmt instanceof AssignLiteral assign) {
            locals.put(assign.getLValue(), heap.literal(assign.getRValue()));
        } else if (stmt instanceof Copy copy) {
            locals.put(copy.getLValue(), value(copy.getRValue()));
        } else if (stmt instanceof Binary bin) {
            locals.put(bin.getLValue(), binary(bin.getRValue()));
        } else if (stmt instanceof Unary unary && unary.getRValue() instanceof NegExp neg) {
            locals.put(unary.getLValue(), -integer(value(neg.getOperand())));
        } else if (stmt instanceof Unary unary && unary.getRValue() instanceof ArrayLengthExp array) {
            locals.put(unary.getLValue(), ref(value(array.getBase())).length);
        } else if (stmt instanceof Cast cast) {
            locals.put(cast.getLValue(), checked(cast.getRValue().getCastType(), value(cast.getRValue().getValue())));
        } else if (stmt instanceof LoadArray load) {
            var access = load.getArrayAccess();
            var array = ref(value(access.getBase()));
            int index = integer(value(access.getIndex()));
            array.checkIndex(index);
            locals.put(load.getLValue(), array.read(index, ((ArrayType) array.type).elementType()));
        } else if (stmt instanceof StoreArray store) {
            var access = store.getArrayAccess();
            var array = ref(value(access.getBase()));
            int index = integer(value(access.getIndex()));
            array.checkIndex(index);
            array.write(tid, index, checked(((ArrayType) array.type).elementType(), value(store.getRValue())));
        } else if (!(stmt instanceof If || stmt instanceof Goto || stmt instanceof Nop)) {
            throw unsupported("unsupported Java instruction " + stmt);
        }
    }
}
