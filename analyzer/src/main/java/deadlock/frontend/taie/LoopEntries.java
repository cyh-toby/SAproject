package deadlock.frontend.taie;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.stmt.Goto;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.util.graph.Dominators;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Recover loop body entries from the normal CFG produced for javac bytecode. */
final class LoopEntries {
    private final CFG<Stmt> cfg;
    private final Dominators<Stmt> dom;
    private final Map<CFGEdge<Stmt>, Integer> counts = new HashMap<>();

    LoopEntries(CFG<Stmt> cfg) {
        this.cfg = cfg;
        dom = new Dominators<>(cfg);
        var loops = new HashMap<Stmt, List<Stmt>>();
        for (var tail : dom.getReversePostOrder()) {
            for (var head : cfg.getSuccsOf(tail)) {
                if (dom.dominates(head, tail)) {
                    loops.computeIfAbsent(head, ignored -> new ArrayList<>()).add(tail);
                }
            }
        }
        loops.forEach(this::mark);
        checkAcyclicRemainder();
    }

    int count(CFGEdge<Stmt> edge) {
        return counts.getOrDefault(edge, 0);
    }

    private void mark(Stmt head, List<Stmt> tails) {
        // javac can also emit a conditional back edge for a final
        // "if (...) break/continue" or a guard around the last statement.
        // The other successor is then a goto or remains inside this loop.
        Set<Stmt> loop = naturalLoop(head, tails);
        var bottomTests = tails.stream().filter(tail -> tail instanceof If
                && !(fallThrough(tail) instanceof Goto)
                && !loop.contains(fallThrough(tail))).toList();
        if (bottomTests.size() > 1) {
            // A short-circuit condition and two nested do-loops can compile
            // to the same pair of branches back to one header.
            throw new UnsupportedOperationException("ambiguous loop latches at IR " + head.getIndex());
        }
        if (!bottomTests.isEmpty()) {
            // Also count the first entry, including paths that take a break.
            for (var edge : cfg.getInEdgesOf(head)) {
                if (!dom.dominates(head, edge.source()) || bottomTests.contains(edge.source())) {
                    counts.merge(edge, 1, Integer::sum);
                }
            }
            // A do-loop can start with a while-loop at the very same header.
            tails = tails.stream().filter(t -> !bottomTests.contains(t)).toList();
            if (tails.isEmpty()) return;
        }
        Stmt body = topTestBody(head, bottomTests.isEmpty() ? loop : naturalLoop(head, tails));
        if (body == head && !bottomTests.isEmpty()) {
            throw new UnsupportedOperationException("ambiguous loop latches at IR " + head.getIndex());
        }
        for (var edge : cfg.getInEdgesOf(body)) {
            // An inner loop can start at this same statement. Its back edges
            // do not start another iteration of the surrounding loop.
            if (body == head || !dom.dominates(body, edge.source())) {
                counts.merge(edge, 1, Integer::sum);
            }
        }
    }

    private Set<Stmt> naturalLoop(Stmt head, List<Stmt> tails) {
        var loop = new HashSet<Stmt>();
        loop.add(head);
        var pending = new ArrayDeque<>(tails);
        while (!pending.isEmpty()) {
            var node = pending.remove();
            if (loop.add(node)) pending.addAll(cfg.getPredsOf(node));
        }

        return loop;
    }

    private Stmt fallThrough(Stmt stmt) {
        return cfg.getOutEdgesOf(stmt).stream()
                .filter(e -> e.getKind() == CFGEdge.Kind.FALL_THROUGH
                        || e.getKind() == CFGEdge.Kind.IF_FALSE)
                .findFirst().map(CFGEdge::target).orElse(null);
    }

    private Stmt topTestBody(Stmt head, Set<Stmt> loop) {
        // javac emits a forward jump out on a failed while/for condition.
        // Skip its computations and any short-circuit tests to the same exit.
        // An unconditional loop has no such test and starts at its header.
        Stmt exit = null;
        int testLine = -1;
        Stmt body = head;
        Stmt curr = head;
        Set<Stmt> visited = new HashSet<>();
        while (loop.contains(curr) && visited.add(curr) && !(curr instanceof Goto)) {
            Stmt next = fallThrough(curr);
            if (curr instanceof If branch) {
                if (!loop.contains(branch.getTarget())) {
                    if (exit != null && exit != branch.getTarget()) break;
                    // The first disjunct of a source-level "if (a || b) break"
                    // may jump directly to the loop exit from a new source line.
                    if (exit != null && testLine != curr.getLineNumber() && next instanceof If
                            && fallThrough(next) instanceof Goto jump && jump.getTarget() == exit) break;
                    exit = branch.getTarget();
                    testLine = branch.getLineNumber();
                    body = next;
                } else if (exit != null && !shortCircuitsToBody(branch, exit)) {
                    break;
                }
            }
            curr = next;
        }
        return body;
    }

    // In A && (B || C), B can jump past C directly into the body. C's
    // false edge in the IR falls through to that same point, while its
    // true edge exits the loop. Only those two successful edges earn ITER.
    private boolean shortCircuitsToBody(If branch, Stmt exit) {
        for (var edge : cfg.getInEdgesOf(branch.getTarget())) {
            if (edge.getKind() == CFGEdge.Kind.IF_FALSE && edge.source() instanceof If last
                    && last.getTarget() == exit && dom.dominates(branch, last)) {
                return true;
            }
        }
        return false;
    }

    // Every cycle must pass an ITER. Otherwise a finite expansion budget
    // would not guarantee termination, e.g. for an irreducible CFG.
    private void checkAcyclicRemainder() {
        var incoming = new HashMap<Stmt, Integer>();
        var ready = new ArrayDeque<Stmt>();
        for (var node : dom.getReversePostOrder()) {
            incoming.putIfAbsent(node, 0);
            for (var edge : cfg.getOutEdgesOf(node)) {
                if (count(edge) == 0) incoming.merge(edge.target(), 1, Integer::sum);
            }
        }
        incoming.forEach((node, degree) -> { if (degree == 0) ready.add(node); });
        int remaining = incoming.size();
        while (!ready.isEmpty()) {
            remaining--;
            for (var edge : cfg.getOutEdgesOf(ready.remove())) {
                if (count(edge) == 0 && incoming.merge(edge.target(), -1, Integer::sum) == 0) {
                    ready.add(edge.target());
                }
            }
        }
        if (remaining != 0) throw new UnsupportedOperationException("unresolved loop structure");
    }
}
