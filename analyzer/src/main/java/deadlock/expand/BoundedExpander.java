package deadlock.expand;

import deadlock.model.Program.Insn;
import deadlock.model.Program.Method;
import deadlock.model.Program.Op;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Lifts a method into a DAG of (local iteration count, instruction) points.
 * Every cycle must pass through an ITER. Edges out of ITER go to the next layer.
 * Only the immutable order is cached, never a caller's execution state.
 */
public final class BoundedExpander {
    private final Map<String, int[]> orders = new HashMap<>();

    public record Point(int iterations, int rank, int pc) implements Comparable<Point> {
        @Override
        public int compareTo(Point other) {
            int cmp = Integer.compare(iterations, other.iterations);
            return cmp == 0 ? Integer.compare(rank, other.rank) : cmp;
        }
    }

    public Point point(Method method, int iterations, int pc) {
        int[] order = orders.computeIfAbsent(method.signature(), k -> order(method));
        return new Point(iterations, order[pc], pc);
    }

    private static int[] order(Method method) {
        int n = method.code().size();
        int[] degree = new int[n];
        for (Insn insn : method.code()) {
            if (insn.op() == Op.ITER) continue;
            if (insn.next() >= 0) degree[insn.next()]++;
            if (insn.jump() >= 0) degree[insn.jump()]++;
        }
        var ready = new ArrayDeque<Integer>();
        for (int i = 0; i < n; i++) {
            if (degree[i] == 0) ready.add(i);
        }
        int[] rank = new int[n];
        int count = 0;
        while (!ready.isEmpty()) {
            int pc = ready.remove();
            rank[pc] = count++;
            Insn insn = method.code().get(pc);
            if (insn.op() == Op.ITER) continue;
            if (insn.next() >= 0 && --degree[insn.next()] == 0) ready.add(insn.next());
            if (insn.jump() >= 0 && --degree[insn.jump()] == 0) ready.add(insn.jump());
        }
        if (count != n) throw new IllegalArgumentException("Unmarked cycle in " + method.signature());
        return rank;
    }
}
