package deadlock.frontend.taie;

import deadlock.model.EventGraph.Input;
import deadlock.model.Expr;
import deadlock.model.Program;
import pascal.taie.World;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.BooleanType;
import pascal.taie.language.type.IntType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static deadlock.model.Expr.*;
import static deadlock.model.Expr.Op.*;

/** A single shared input vector for the entire Java execution, including spawned threads. */
record JavaParameters(List<Input> inputs, Expr domain, int stringSlots, boolean variableLength) {
    private static final int MAX_ARGS = 256;

    static JavaParameters of(JMethod method, int argCount) {
        if (argCount < -1 || argCount > MAX_ARGS) {
            throw new IllegalArgumentException("arg-count must be -1 (auto) or 0.." + MAX_ARGS);
        }
        var kind = JavaEntry.classify(method);
        if (kind == JavaEntry.Kind.STANDARD_MAIN) {
            return commandLine(method, argCount);
        }
        if (argCount != -1) throw new IllegalArgumentException("arg-count only applies to main(String[])");
        var inputs = new ArrayList<Input>();
        Expr domain = ONE;
        // The course's class-named B1 entries have a specified input range.
        boolean b1 = kind == JavaEntry.Kind.LAB;
        for (int i = 0; i < method.getParamCount(); i++) {
            var type = method.getParamType(i);
            boolean bool = type instanceof BooleanType;
            if (!bool && !(type instanceof IntType)) {
                throw new IllegalArgumentException("Unsupported Java input type " + type);
            }
            String name = method.getIR().getParam(i).getName();
            inputs.add(new Input(name == null ? "arg" + i : name, bool));
            if (b1 && !bool) {
                var value = input(i);
                domain = and(domain, and(Expr.of(GE, value, constant(-10000)), Expr.of(LE, value, constant(10000))));
            }
        }
        return new JavaParameters(List.copyOf(inputs), domain, -1, false);
    }

    // Follow common static helpers such as parse(String[] args) without
    // confusing their other array parameters with command-line arguments.
    private record ArrayUse(JMethod method, int parameter) {}

    private static JavaParameters commandLine(JMethod method, int count) {
        boolean variable = false;
        if (count == -1) {
            count = 0;
            var work = new ArrayDeque<ArrayUse>();
            var seen = new HashSet<ArrayUse>();
            work.add(new ArrayUse(method, 0));
            while (!work.isEmpty()) {
                var use = work.remove();
                if (!seen.add(use)) continue;
                var ir = use.method().getIR();
                var arg = ir.getParam(use.parameter());
                for (var stmt : ir) {
                    if (stmt instanceof LoadArray read && read.getArrayAccess().getBase() == arg) {
                        var index = read.getArrayAccess().getIndex();
                        if (index.isConst() && index.getConstValue() instanceof IntLiteral n
                                && n.getValue() >= 0 && n.getValue() < MAX_ARGS) {
                            count = Math.max(count, n.getValue() + 1);
                        } else variable = true;
                    } else if (stmt.getUses().contains(arg)) {
                        variable = true;
                        if (!(stmt instanceof Invoke call) || !call.isStatic()) continue;
                        var target = call.getMethodRef().resolveNullable();
                        if (target == null || !target.isApplication() || target.isNative() || target.isAbstract()) continue;
                        var args = call.getInvokeExp().getArgs();
                        for (int i = 0; i < args.size(); i++) {
                            if (args.get(i) == arg) work.add(new ArrayUse(target, i));
                        }
                    }
                }
            }
        }
        var inputs = new ArrayList<Input>();
        for (int i = 0; i < count; i++) inputs.add(new Input("args[" + i + "]", false));
        if (variable) inputs.add(Input.ARG_COUNT);
        Expr domain = variable ? Expr.of(GE, input(count), ZERO) : ONE;
        return new JavaParameters(List.copyOf(inputs), domain, count, variable);
    }

    Program.JavaExpansion expansion(Program.LocalTraceBuilder builder, Program.SharedBuilder shared) {
        return new Program.JavaExpansion(inputs, domain, builder, shared);
    }

    List<Object> arguments(JavaHeap heap, JMethod entry, Map<Integer, Integer> fixed) {
        var values = new ArrayList<Object>();
        for (int i = 0; i < inputs.size(); i++) {
            values.add(fixed.containsKey(i) ? constant(fixed.get(i)) : input(i));
        }
        if (stringSlots < 0) return values;
        Expr length = variableLength ? (Expr) values.get(stringSlots) : constant(stringSlots);
        var args = heap.array((ArrayType) entry.getParamType(0), length, 0);
        args.commandLine = true;
        for (int i = 0; i < stringSlots; i++) {
            var str = heap.allocate(World.get().getTypeSystem().getClassType("java.lang.String"), 0);
            str.decimal = (Expr) values.get(i);
            args.addArgument(constant(i), str);
        }
        return List.of(args);
    }
}
