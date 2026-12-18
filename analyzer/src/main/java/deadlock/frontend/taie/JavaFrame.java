package deadlock.frontend.taie;

import deadlock.model.Expr;
import deadlock.model.SourceSite;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.ComparisonExp;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.NullLiteral;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Goto;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.JumpStmt;
import pascal.taie.ir.stmt.Nop;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.SwitchStmt;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ReferenceType;
import pascal.taie.language.type.Type;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static deadlock.frontend.taie.JavaHeap.*;
import static deadlock.model.Expr.Op.*;

/** One invocation along a symbolic path. Primitive inputs retain their original expressions. */
final class JavaFrame {
    record Code(CFG<Stmt> cfg, LoopEntries loops) {
        static Code of(JMethod method) {
            var ir = method.getIR();
            // The IR's transient result map shares read-only code across input
            // partitions and replay, scoped to this exact (possibly patched) IR.
            synchronized (ir) {
                return ir.<Code>getResult(Code.class.getName(), () -> build(ir));
            }
        }

        private static Code build(IR ir) {
            var cfg = TaiEFrontend.normalCfg(ir);
            boolean marked = ir.invokes(false).anyMatch(call -> call.isStatic()
                    && MethodLowering.isMarker(call.getMethodRef().resolveNullable()));
            // The normal CFG has only forward fall-through and return edges
            // unless the IR contains a goto, conditional or switch.
            boolean needsLoops = !marked && ir.stmts().anyMatch(JumpStmt.class::isInstance);
            return new Code(cfg, needsLoops ? new LoopEntries(cfg) : null);
        }
    }

    final Code code;
    final List<Integer> calls;
    final Map<Var, Object> locals = new HashMap<>();
    private final JavaDecisions path;
    private Stmt previous;
    Stmt stmt;
    // Only used by the shared pass. Retries belong to one dynamic loop,
    // not to the rest of this method or to later calls to the same code.
    int waitIterations;

    JavaFrame(Code code, Target target, List<Integer> calls, JavaDecisions path) {
        this.code = code;
        this.calls = calls;
        this.path = path;
        var ir = code.cfg.getIR();
        if (ir.getParams().size() != target.args().size()) throw unsupported("mismatched invocation");
        if (!target.method().isStatic()) locals.put(ir.getThis(), ref(target.receiver()));
        for (int i = 0; i < ir.getParams().size(); i++) locals.put(ir.getParams().get(i), target.args().get(i));
        previous = code.cfg.getEntry();
        stmt = ir.getStmt(0);
    }

    JavaFrame(JavaFrame source) {
        this.code = source.code;
        this.calls = source.calls;
        this.path = source.path;
        this.previous = source.previous;
        this.stmt = source.stmt;
        this.waitIterations = source.waitIterations;
        locals.putAll(source.locals);
    }

    void jump(Stmt destination) {
        if (waitIterations > 0 && !code.loops().sameWaitLoop(stmt, destination)) waitIterations = 0;
        previous = stmt;
        stmt = destination;
    }

    Object value(Var v) {
        // Tai-e uses a synthetic constant for ifnull/ifnonnull and null
        // arguments. It need not have a preceding AssignLiteral in this frame.
        if (v.isConst() && v.getConstValue() instanceof NullLiteral) return Null.VALUE;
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
        if (stmt instanceof SwitchStmt select) {
            var key = integer(value(select.getVar()));
            previous = stmt;
            stmt = select.getDefaultTarget();
            for (var arm : select.getCaseTargets()) {
                if (path.test(Expr.of(EQ, key, Expr.constant(arm.first())))) {
                    stmt = arm.second();
                    break;
                }
            }
            return;
        }
        boolean branch = stmt instanceof If test && path.test(binary(test.getCondition()));
        for (var edge : code.cfg.getOutEdgesOf(stmt)) {
            if (code.cfg.isExit(edge.target()) || (edge.getKind() == CFGEdge.Kind.IF_TRUE) != branch) continue;
            jump(edge.target());
            return;
        }
        throw unsupported("missing normal successor of " + stmt);
    }

    Expr binary(BinaryExp exp) {
        Object a = value(exp.getOperand1()), b = value(exp.getOperand2());
        return binary(exp, operator(exp), LightMemory.use(a), LightMemory.use(b));
    }

    private static Expr.Op operator(BinaryExp exp) {
        if (exp instanceof ComparisonExp) throw unsupported("long or floating point comparison " + exp);
        return Expr.Op.valueOf(((Enum<?>) exp.getOperator()).name());
    }

    private Expr binary(BinaryExp exp, Expr.Op op, Object a, Object b) {
        if ((a instanceof Ref || a == Null.VALUE) && (b instanceof Ref || b == Null.VALUE)) {
            if ((a instanceof Ref x && x.lambda != null) || (b instanceof Ref y && y.lambda != null)) {
                throw unsupported("identity comparison of a lambda");
            }
            if (a instanceof Ref l && b instanceof Ref r && a != b && (l.decimal != null || r.decimal != null)) {
                throw unsupported("reference equality of command-line strings");
            }
            return switch (op) {
                case EQ -> a == b ? Expr.ONE : Expr.ZERO;
                case NE -> a != b ? Expr.ONE : Expr.ZERO;
                default -> throw unsupported("object comparison " + exp);
            };
        }
        var x = integer(a);
        var y = integer(b);
        if (op == DIV || op == REM) path.require(Expr.of(NE, y, Expr.ZERO), "division by zero");
        return Expr.of(op, x, y);
    }

    Object convert(Type target, Var from) {
        var v = value(from);
        // A guaranteed upcast (including a store into Object[]) cannot
        // throw. Preserve the read provenance until the eventual consumer.
        if (target instanceof ReferenceType && from.getType() instanceof ReferenceType
                && World.get().getTypeSystem().isSubtype(target, from.getType())) return v;
        return checked(target, v);
    }

    static Object checked(Type type, Object value) {
        if (type instanceof ReferenceType) {
            value = LightMemory.use(value);
            if (value == Null.VALUE || World.get().getTypeSystem().isSubtype(type, ref(value).type)) return value;
            throw unsupported("invalid reference conversion to " + type);
        }
        var x = integer(LightMemory.raw(value));
        var converted = switch (type.getName()) {
            case "int" -> x;
            case "boolean" -> Expr.of(AND, x, Expr.ONE);
            case "byte" -> Expr.of(I2B, x);
            case "short" -> Expr.of(I2S, x);
            case "char" -> Expr.of(I2C, x);
            default -> throw unsupported("primitive conversion to " + type);
        };
        return LightMemory.derived(converted, value, null);
    }

    void local(JavaHeap heap) {
        if (stmt instanceof AssignLiteral assign) {
            locals.put(assign.getLValue(), heap.literal(assign.getRValue()));
        } else if (stmt instanceof Copy copy) {
            locals.put(copy.getLValue(), value(copy.getRValue()));
        } else if (stmt instanceof Binary bin) {
            var exp = bin.getRValue();
            var a = value(exp.getOperand1());
            var b = value(exp.getOperand2());
            var op = operator(exp);
            if (op == DIV || op == REM) LightMemory.use(b);
            var result = binary(exp, op, LightMemory.raw(a), LightMemory.raw(b));
            locals.put(bin.getLValue(), LightMemory.derived(result, a, b));
        } else if (stmt instanceof Unary unary && unary.getRValue() instanceof NegExp neg) {
            var arg = value(neg.getOperand());
            var result = Expr.of(NEG, integer(LightMemory.raw(arg)));
            locals.put(unary.getLValue(), LightMemory.derived(result, arg, null));
        } else if (stmt instanceof Unary unary && unary.getRValue() instanceof ArrayLengthExp array) {
            locals.put(unary.getLValue(), ref(value(array.getBase())).length);
        } else if (stmt instanceof Cast cast) {
            locals.put(cast.getLValue(), convert(cast.getRValue().getCastType(), cast.getRValue().getValue()));
        } else if (!(stmt instanceof If || stmt instanceof Goto || stmt instanceof Nop || stmt instanceof SwitchStmt)) {
            throw unsupported("unsupported Java instruction " + stmt);
        }
    }
}
