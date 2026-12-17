package deadlock.frontend.taie;

import deadlock.model.Program.Insn;
import deadlock.model.Program.Method;
import deadlock.model.Program.Op;
import deadlock.model.Program.Param;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.Exps;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.MethodHandle;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Goto;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Nop;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.type.BooleanType;
import pascal.taie.language.type.IntType;
import pascal.taie.language.type.VoidType;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/** A single method, with frame-local slots and explicit control-flow successors. */
final class MethodLowering {
    private static final String LOOP_MARKER = "<deadlock.markers.LoopBody: void enter()>";
    private final CFG<Stmt> cfg;
    private final ToIntFunction<CFGEdge<Stmt>> inferredEntries;
    private final int[] pc;

    static Method lower(JMethod method) {
        var params = new ArrayList<Param>();
        try {
            IR ir = method.getIR();
            for (var param : ir.getParams()) {
                params.add(new Param(param.getIndex(), param.getName(),
                        param.getType() instanceof BooleanType));
            }
            if (Modifier.hasSynchronized(method.getModifiers())) {
                throw new UnsupportedOperationException("synchronized method");
            }
            if (!ir.getExceptionEntries().isEmpty()) {
                throw new UnsupportedOperationException("exception handler");
            }
            if (method.getDeclaringClass().getClinit() != null) {
                throw new UnsupportedOperationException("class initialization");
            }
            if (method.getParamTypes().stream().anyMatch(t -> !(t instanceof IntType || t instanceof BooleanType))
                    || !(method.getReturnType() instanceof VoidType || method.getReturnType() instanceof IntType
                    || method.getReturnType() instanceof BooleanType)) {
                throw new UnsupportedOperationException("unsupported method signature");
            }
            var lowering = new MethodLowering(TaiEFrontend.normalCfg(ir));
            return new Method(method.getSignature(), params, lowering.code());
        } catch (UnsupportedOperationException e) {
            return new Method(method.getSignature(), params,
                    List.of(new Insn(-1, -1, Op.UNSUPPORTED, -1, List.of(), 0, e.getMessage(), -1, -1)));
        }
    }

    private MethodLowering(CFG<Stmt> cfg) {
        this.cfg = cfg;
        // MarkLoops compiles an explicit ITER at every source body, including
        // bodies without a back edge. Never count both the marker and its edge.
        boolean marked = cfg.getIR().invokes(false).anyMatch(i -> i.isStatic()
                && LOOP_MARKER.equals(i.getMethodRef().toString())
                && classify(i.getMethodRef().resolveNullable()) == Op.ITER);
        inferredEntries = marked ? edge -> 0 : new LoopEntries(cfg)::count;
        pc = new int[cfg.getIR().getStmts().size()];
        int offset = 0;
        for (var stmt : cfg.getIR()) {
            // Prepend markers at a body entry. Nested loops may share the
            // same first statement, so a given edge can enter several bodies.
            offset += cfg.getInEdgesOf(stmt).stream().mapToInt(inferredEntries).max().orElse(0);
            pc[stmt.getIndex()] = offset++;
        }
    }

    private List<Insn> code() {
        var result = new ArrayList<Insn>();
        for (var stmt : cfg.getIR()) {
            while (result.size() < pc[stmt.getIndex()]) {
                result.add(new Insn(stmt.getIndex(), stmt.getLineNumber(), Op.ITER,
                        -1, List.of(), 0, "", result.size() + 1, -1));
            }
            result.add(lower(stmt));
        }
        return result;
    }

    private Insn lower(Stmt stmt) {
        int next = -1, jump = -1;
        for (var edge : cfg.getOutEdgesOf(stmt)) {
            if (cfg.isExit(edge.target())) continue;
            int target = pc[edge.target().getIndex()] - inferredEntries.applyAsInt(edge);
            if (edge.getKind() == CFGEdge.Kind.IF_TRUE) jump = target;
            else next = target;
        }
        int dst = stmt.getDef().filter(Var.class::isInstance)
                .map(v -> ((Var) v).getIndex()).orElse(-1);
        String target = "";
        Op op;
        int value = 0;
        List<Integer> args = List.of();
        if (stmt instanceof AssignLiteral assign && assign.getRValue() instanceof IntLiteral n) {
            op = Op.CONST;
            value = n.getValue();
        } else if (stmt instanceof Copy copy) {
            op = Op.COPY;
            args = List.of(copy.getRValue().getIndex());
        } else if (stmt instanceof Binary binary && integers(binary.getRValue())) {
            var exp = binary.getRValue();
            op = Op.valueOf(((Enum<?>) exp.getOperator()).name());
            args = operands(exp);
        } else if (stmt instanceof Unary unary && unary.getRValue() instanceof NegExp neg
                && Exps.holdsInt(neg.getValue())) {
            op = Op.NEG;
            args = List.of(neg.getValue().getIndex());
        } else if (stmt instanceof Cast cast && Exps.holdsInt(cast.getRValue().getValue())) {
            op = switch (cast.getRValue().getCastType().getName()) {
                case "byte" -> Op.I2B;
                case "char" -> Op.I2C;
                case "short" -> Op.I2S;
                case "int" -> Op.COPY;
                default -> Op.UNSUPPORTED;
            };
            args = List.of(cast.getRValue().getValue().getIndex());
        } else if (stmt instanceof If branch && integers(branch.getCondition())) {
            op = Op.valueOf("IF_" + branch.getCondition().getOperator().name());
            args = operands(branch.getCondition());
        } else if (stmt instanceof Return ret) {
            op = Op.RETURN;
            if (ret.getValue() != null) args = List.of(ret.getValue().getIndex());
        } else if (stmt instanceof Goto || stmt instanceof Nop) {
            op = Op.GOTO;
        } else if (stmt instanceof Invoke invoke) {
            args = invoke.getInvokeExp().getArgs().stream().map(Var::getIndex).toList();
            if (invoke.getInvokeExp() instanceof InvokeDynamic dynamic) {
                var implementation = lambdaTarget(dynamic);
                op = implementation == null ? Op.UNSUPPORTED : Op.REF;
                if (implementation != null) target = implementation.getSignature();
            } else {
                var callee = invoke.isStatic() ? invoke.getMethodRef().resolveNullable() : null;
                op = classify(callee);
                if (callee != null) target = callee.getSignature();
            }
        } else {
            op = Op.UNSUPPORTED;
        }
        if (op == Op.UNSUPPORTED) {
            target = "unsupported " + stmt.getClass().getSimpleName() + ": " + stmt;
            next = jump = -1;
            args = List.of();
        }
        return new Insn(stmt.getIndex(), stmt.getLineNumber(), op, dst, args, value, target, next, jump);
    }

    private static List<Integer> operands(BinaryExp op) {
        return List.of(op.getOperand1().getIndex(), op.getOperand2().getIndex());
    }

    private static boolean integers(BinaryExp op) {
        return Exps.holdsInt(op.getOperand1()) && Exps.holdsInt(op.getOperand2());
    }

    private static JMethod lambdaTarget(InvokeDynamic dynamic) {
        var bootstrap = dynamic.getBootstrapMethodRef();
        var args = dynamic.getBootstrapArgs();
        if (!bootstrap.getDeclaringClass().getName().equals("java.lang.invoke.LambdaMetafactory")
                || !bootstrap.getName().equals("metafactory")
                || !dynamic.getMethodName().equals("run") || args.size() != 3
                || !(args.get(1) instanceof MethodHandle handle)
                || handle.getKind() != MethodHandle.Kind.REF_invokeStatic) return null;
        var method = handle.getMethodRef().resolveNullable();
        if (classify(method) != Op.CALL || method.getParamCount() != dynamic.getArgCount() + 1
                || !(method.getParamType(method.getParamCount() - 1) instanceof IntType)) return null;
        return method;
    }

    static boolean isMarker(JMethod method) {
        return method != null && LOOP_MARKER.equals(method.getSignature()) && classify(method) == Op.ITER;
    }

    static boolean isSyncPrimitive(JMethod method) {
        return switch (classify(method)) {
            case CREATE, JOIN, REQUIRE, RELEASE -> true;
            default -> false;
        };
    }

    private static Op classify(JMethod method) {
        if (method == null || !method.isStatic() || !method.isApplication()) return Op.UNSUPPORTED;
        if (!method.isNative()) return Op.CALL;
        var owner = method.getDeclaringClass();
        var name = owner.getName();
        if (owner.getClinit() != null || Modifier.hasSynchronized(method.getModifiers())) {
            return Op.UNSUPPORTED;
        }
        if (LOOP_MARKER.equals(method.getSignature())) return Op.ITER;
        if (!(name.equals("Sync") || name.endsWith(".Sync"))) return Op.UNSUPPORTED;
        String signature = method.getSubsignature().toString();
        if (signature.equals("int thread_create(" + name + "$Target,int)")) return Op.CREATE;
        return switch (signature) {
            case "void lock_require(int)" -> Op.REQUIRE;
            case "void lock_release(int)" -> Op.RELEASE;
            case "void thread_join(int)" -> Op.JOIN;
            default -> Op.UNSUPPORTED;
        };
    }
}
