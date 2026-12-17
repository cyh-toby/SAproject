package deadlock.model;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

/**
 * Shared expression nodes with identity equality. All values have Java int semantics.
 * Comparisons and logical operators produce 0 or 1. Short-circuit guards are
 * distinct from the program's bitwise operators so skipped divisions stay unevaluated.
 */
public final class Expr {
    public enum Op {
        CONST, INPUT, ADD, SUB, MUL, DIV, REM, NEG, AND, OR, XOR, SHL, SHR, USHR,
        I2B, I2C, I2S, EQ, NE, LT, LE, GT, GE, NOT, LAND, LOR, ITE
    }

    public static final Expr ZERO = new Expr(Op.CONST, 0, List.of());
    public static final Expr ONE = new Expr(Op.CONST, 1, List.of());

    private final Op op;
    private final int value;
    private final List<Expr> args;

    private Expr(Op op, int value, List<Expr> args) {
        this.op = op;
        this.value = value;
        this.args = args;
    }

    public Op op() { return op; }
    public int value() { return value; }
    public List<Expr> args() { return args; }

    public static Expr constant(int n) {
        return switch (n) {
            case 0 -> ZERO;
            case 1 -> ONE;
            default -> new Expr(Op.CONST, n, List.of());
        };
    }

    public static Expr input(int index) {
        return new Expr(Op.INPUT, index, List.of());
    }

    /** Decode a model, evaluating only the selected arm of each conditional. */
    public int evaluate(List<Integer> inputs, Map<Expr, Integer> cache) {
        var stack = new ArrayDeque<Expr>();
        stack.push(this);
        while (!stack.isEmpty()) {
            var e = stack.pop();
            if (cache.containsKey(e)) continue;
            if (e.args.isEmpty()) {
                Integer n = e.op == Op.INPUT ? inputs.get(e.value) : Integer.valueOf(e.value);
                if (n == null) throw new IllegalArgumentException("Unbound symbolic slot " + e.value);
                cache.put(e, n);
                continue;
            }
            var first = e.args.get(0);
            Integer a = cache.get(first);
            if (a == null) {
                stack.push(e);
                stack.push(first);
                continue;
            }
            if ((e.op == Op.LAND && a == 0) || (e.op == Op.LOR && a != 0)) {
                cache.put(e, a);
            } else if (e.args.size() == 1) {
                cache.put(e, fold(e.op, a, 0));
            } else {
                var next = e.args.get(e.op == Op.ITE && a == 0 ? 2 : 1);
                Integer b = cache.get(next);
                if (b == null) {
                    stack.push(e);
                    stack.push(next);
                } else {
                    cache.put(e, e.op == Op.ITE ? b : fold(e.op, a, b));
                }
            }
        }
        return cache.get(this);
    }

    public static Expr of(Op op, Expr... args) {
        Expr a = args[0];
        Expr b = args.length > 1 ? args[1] : ZERO;
        if (op == Op.ITE) {
            if (a.op == Op.CONST) return a.value != 0 ? b : args[2];
            if (b == args[2]) return b;
        } else if (a.op == Op.CONST && b.op == Op.CONST
                && !((op == Op.DIV || op == Op.REM) && b.value == 0)) {
            return constant(fold(op, a.value, b.value));
        } else if (a == b) {
            switch (op) {
                case SUB, XOR, NE, LT, GT -> { return ZERO; }
                case EQ, LE, GE -> { return ONE; }
                case OR, AND, LAND, LOR -> { return a; }
            }
        }
        return new Expr(op, 0, List.of(args));
    }

    public static Expr not(Expr guard) {
        return guard.op == Op.NOT ? guard.args.get(0) : of(Op.NOT, guard);
    }

    public static Expr and(Expr a, Expr b) {
        if (a == ZERO || b == ZERO || opposite(a, b)) return ZERO;
        if (a == ONE) return b;
        if (b == ONE) return a;
        return of(Op.LAND, a, b);
    }

    public static Expr or(Expr a, Expr b) {
        if (a == ONE || b == ONE || opposite(a, b)) return ONE;
        if (a == ZERO) return b;
        if (b == ZERO) return a;
        return of(Op.LOR, a, b);
    }

    private static boolean opposite(Expr a, Expr b) {
        return a.op == Op.NOT && a.args.get(0) == b || b.op == Op.NOT && b.args.get(0) == a;
    }

    private static int fold(Op op, int a, int b) {
        return switch (op) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            case DIV -> a / b;
            case REM -> a % b;
            case NEG -> -a;
            case AND, LAND -> a & b;
            case OR, LOR -> a | b;
            case XOR -> a ^ b;
            case SHL -> a << b;
            case SHR -> a >> b;
            case USHR -> a >>> b;
            case I2B -> (byte) a;
            case I2C -> (char) a;
            case I2S -> (short) a;
            case EQ -> a == b ? 1 : 0;
            case NE -> a != b ? 1 : 0;
            case LT -> a < b ? 1 : 0;
            case LE -> a <= b ? 1 : 0;
            case GT -> a > b ? 1 : 0;
            case GE -> a >= b ? 1 : 0;
            case NOT -> a == 0 ? 1 : 0;
            default -> throw new IllegalArgumentException("Cannot fold " + op);
        };
    }
}
