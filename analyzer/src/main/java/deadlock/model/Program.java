package deadlock.model;

import java.util.List;
import java.util.Map;

/** Normalized methods. Program counters are offsets in code, not source IR indices. */
public record Program(String entry, Map<String, Method> methods, JavaExpansion javaExpansion) {
    public Program(String entry, Map<String, Method> methods) {
        this(entry, methods, null);
    }

    /** The seed selects one feasible path. Its guard covers all inputs with the same decisions. */
    public record JavaExpansion(List<EventGraph.Input> inputs, Expr domain, TraceBuilder builder,
                                SharedBuilder sharedBuilder) {
        public JavaExpansion(List<EventGraph.Input> inputs, Expr domain, TraceBuilder builder) {
            this(inputs, domain, builder, null);
        }
        public JavaExpansion {
            inputs = List.copyOf(inputs);
        }

        public Expr domainFor(Map<Integer, Integer> fixed) {
            int count = inputs.indexOf(EventGraph.Input.ARG_COUNT);
            if (count < 0 || fixed.isEmpty()) return domain;
            int last = java.util.Collections.max(fixed.keySet());
            if (last >= count) {
                throw new IllegalArgumentException("Argument " + last
                        + " was not inferred. Specify --arg-count to set the number of arguments");
            }
            // Fixing args[i] also requires the supplied argument to exist.
            return Expr.and(domain, Expr.of(Expr.Op.GT, Expr.input(count), Expr.constant(last)));
        }
    }

    /** The optional prefix before conflicting stores is for finding witnesses only. */
    public record JavaPath(EventGraph graph, Expr guard, EventGraph beforeWrites) {
        public JavaPath(EventGraph graph, Expr guard) {
            this(graph, guard, null);
        }
    }

    @FunctionalInterface
    public interface ExpansionCheck extends Runnable {
        /** Internal depth per dynamic pure wait loop, grown by the shared solver. */
        default int waitDepth() { return 1; }

        /** False only when the entry restrictions rule out this branch. */
        default boolean possible(Expr guard) { return true; }
    }

    @FunctionalInterface
    public interface SharedBuilder {
        SharedGraph build(Bounds bounds, Map<Integer, Integer> fixed, ExpansionCheck check);
    }

    @FunctionalInterface
    public interface TraceBuilder {
        JavaPath build(Bounds bounds, Map<Integer, Integer> fixed, List<Integer> seed);
    }

    /** Optional, query-local thread path collection. Replay always uses the uncached entry. */
    @FunctionalInterface
    public interface LocalTraceBuilder extends TraceBuilder {
        // A speculative extension may return null if the new seed cannot be composed safely.
        JavaPath build(Bounds bounds, Map<Integer, Integer> fixed, List<Integer> seed, ThreadPaths paths);

        @Override
        default JavaPath build(Bounds bounds, Map<Integer, Integer> fixed, List<Integer> seed) {
            return build(bounds, fixed, seed, null);
        }
    }

    public Program {
        methods = Map.copyOf(methods);
    }

    public record Method(String signature, List<Param> params, List<Insn> code) {
        public Method {
            params = List.copyOf(params);
            code = List.copyOf(code);
        }
    }

    public record Param(int slot, String name, boolean bool) {}

    /**
     * args and dst denote frame-local slots. A branch takes jump on true, next otherwise.
     * target names the callee, reference implementation or reason for an unsupported edge.
     */
    public record Insn(int index, int line, Op op, int dst, List<Integer> args,
                       int value, String target, int next, int jump) {
        public Insn {
            args = List.copyOf(args);
        }
    }

    public enum Op {
        CONST, COPY, ADD, SUB, MUL, DIV, REM, NEG, AND, OR, XOR, SHL, SHR, USHR,
        I2B, I2C, I2S, IF_EQ, IF_NE, IF_LT, IF_LE, IF_GT, IF_GE, GOTO, CALL,
        RETURN, REF, REQUIRE, RELEASE, CREATE, JOIN, ITER, UNSUPPORTED
    }
}
