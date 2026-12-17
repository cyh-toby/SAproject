package deadlock.model;

import java.util.List;
import java.util.Map;

/** Normalized methods. Program counters are offsets in code, not source IR indices. */
public record Program(String entry, Map<String, Method> methods, JavaExpansion javaExpansion) {
    public Program(String entry, Map<String, Method> methods) {
        this(entry, methods, null);
    }

    /** Ordinary Java entries need the bounds before object and thread identities are assigned. */
    @FunctionalInterface
    public interface JavaExpansion {
        EventGraph build(Bounds bounds, Map<Integer, Integer> fixed);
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
