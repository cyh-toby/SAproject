package deadlock.frontend.taie;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.stmt.Goto;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.Nop;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Unary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Return;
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
    private final Map<Stmt, Stmt> waitRegions = new HashMap<>();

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

    boolean waitBody(Stmt stmt) { return waitRegions.get(stmt) == stmt; }

    boolean sameWaitLoop(Stmt from, Stmt to) {
        return waitRegions.get(from) == waitRegions.get(to);
    }

    private void mark(Stmt head, List<Stmt> tails) {
        // javac can also emit a conditional back edge for a final
        // "if (...) break/continue" or a guard around the last statement.
        // The other successor is then a goto or remains inside this loop.
        Set<Stmt> loop = naturalLoop(head, tails);
        var bottomTests = tails.stream().filter(tail -> tail instanceof If
                && !(fallThrough(tail) instanceof Goto)
                && !loop.contains(fallThrough(tail))
                && !endsInEarlyReturn(tail, loop)).toList();
        if (bottomTests.size() > 1) {
            // A short-circuit condition and two nested do-loops can compile
            // to the same pair of branches back to one header.
            throw new UnsupportedOperationException("ambiguous loop latches at IR " + head.getIndex());
        }
        if (!bottomTests.isEmpty()) {
            var tests = bottomEdges(head, loop, tails, bottomTests.get(0));
            // Also count the first entry, including paths that take a break.
            for (var edge : cfg.getInEdgesOf(head)) {
                if (!dom.dominates(head, edge.source()) || tests.contains(edge.source())) {
                    counts.merge(edge, 1, Integer::sum);
                }
            }
            // A do-loop can start with a while-loop at the very same header.
            tails = tails.stream().filter(t -> !tests.contains(t)).toList();
            if (tails.isEmpty()) return;
        }
        Stmt body = topTestBody(head, tails, bottomTests.isEmpty() ? loop : naturalLoop(head, tails));
        if (body == head && !bottomTests.isEmpty()) {
            throw new UnsupportedOperationException("ambiguous loop latches at IR " + head.getIndex());
        }
        if (bottomTests.isEmpty() && tails.size() == 1 && pureWait(loop, body, tails.get(0))) {
            loop.forEach(stmt -> waitRegions.put(stmt, body));
        }
        for (var edge : cfg.getInEdgesOf(body)) {
            // An inner loop can start at this same statement. Its back edges
            // do not start another iteration of the surrounding loop.
            if (body == head || !dom.dominates(body, edge.source())) {
                counts.merge(edge, 1, Integer::sum);
            }
        }
    }

    // A conservative bytecode pattern for while (test) monitor.wait().
    // Exactly one wait dominates the latch. No other calls, stores, monitor
    // operations or loop-carried local updates are allowed. Complex loops
    // keep the ordinary ITER semantics, including in the lightweight pass.
    private boolean pureWait(Set<Stmt> loop, Stmt body, Stmt tail) {
        Invoke wait = null;
        for (var stmt : loop) {
            // Each pass must return through this single latch. In particular
            // never reset a retry counter inside a nested cycle.
            if (stmt != tail && cfg.getSuccsOf(stmt).stream()
                    .anyMatch(next -> loop.contains(next) && dom.dominates(next, stmt))) return false;
            if (stmt instanceof Invoke call) {
                if (wait != null || !call.isVirtual()) return false;
                String signature = call.getMethodRef().getSubsignature().toString();
                if (!signature.equals("void wait()") && !signature.equals("void wait(long)")
                        && !signature.equals("void wait(long,int)")) return false;
                wait = call;
            }
        }
        if (wait == null || !dom.dominates(body, wait) || !dom.dominates(wait, tail)) return false;
        var definitions = new HashMap<Var, Stmt>();
        for (var stmt : loop) {
            if (stmt == wait || stmt instanceof Goto || stmt instanceof Nop) continue;
            if (stmt instanceof If) {
                if (dom.dominates(body, stmt)) return false;
                continue;
            }
            if (!(stmt instanceof LoadField || stmt instanceof LoadArray || stmt instanceof AssignLiteral
                    || stmt instanceof Copy || stmt instanceof Unary || stmt instanceof Binary
                    || stmt instanceof Cast) || dom.dominates(wait, stmt)) return false;
            if (!(stmt.getDef().orElse(null) instanceof Var v) || definitions.put(v, stmt) != null) return false;
        }
        for (var stmt : loop) {
            for (var use : stmt.getUses()) {
                var def = definitions.get(use);
                if (def == stmt || def != null && !dom.dominates(def, stmt)) return false;
            }
        }
        return true;
    }

    private boolean endsInEarlyReturn(Stmt tail, Set<Stmt> loop) {
        // while (condition) { ...; if (done) return; } has a conditional
        // back edge with a dedicated return on fall-through. The leading
        // guard exits elsewhere, bypassing that early return. A common
        // exit of a short-circuit bottom test would not be dominated by tail.
        var seen = new HashSet<Stmt>();
        Stmt after = fallThrough(tail);
        while (after != null && !loop.contains(after) && seen.add(after) && dom.dominates(tail, after)) {
            if (after instanceof Return) {
                return loop.stream().anyMatch(n -> n instanceof If test && !loop.contains(test.getTarget())
                        && !dom.dominates(tail, test.getTarget()));
            }
            if (after instanceof If) break;
            after = fallThrough(after);
        }
        return false;
    }

    private List<Stmt> bottomEdges(Stmt head, Set<Stmt> loop, List<Stmt> tails, Stmt latch) {
        var tests = tails.stream().filter(If.class::isInstance).toList();
        if (tests.size() == 1) return tests;
        // A && (B || C) can have several conditional back edges. A single
        // dominating failure test bypasses *all* alternatives, to the same
        // exit as the last test. Without it, A || B may also be a pair of
        // nested do-loops with a common header. Do not choose by source line.
        Stmt exit = fallThrough(latch);
        boolean commonGuard = loop.stream().anyMatch(n -> n instanceof If test
                && test.getTarget() == exit && tests.stream().allMatch(t -> dom.dominates(n, t))
                && cfg.getPredsOf(exit).stream().noneMatch(p -> p instanceof Goto && dom.dominates(n, p)));
        if (!commonGuard || tests.size() != tails.size()) {
            throw new UnsupportedOperationException("ambiguous loop latches at IR " + head.getIndex());
        }
        return tests;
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

    private Stmt topTestBody(Stmt head, List<Stmt> tails, Set<Stmt> loop) {
        // Follow javac's test until its first direct jump out. Ternary
        // expressions can contain a forward transfer to a common comparison.
        Stmt curr = head;
        var visited = new HashSet<Stmt>();
        while (loop.contains(curr) && visited.add(curr)) {
            if (curr instanceof If branch && !loop.contains(branch.getTarget())) {
                return successBoundary(loop, tails, branch.getTarget());
            }
            if (curr instanceof Goto jump) {
                if (dom.dominates(jump.getTarget(), curr)) break;
                curr = jump.getTarget();
            } else {
                curr = fallThrough(curr);
            }
        }
        // No conditional exit test: count entering the header itself.
        return head;
    }

    private Stmt successBoundary(Set<Stmt> loop, List<Stmt> tails, Stmt exit) {
        // Every latch passes through the body but need not pass through
        // each short-circuit test. Among successful edges to candidate body
        // entries choose the last common dominator of all the back edges.
        Set<Stmt> breaks = possibleBreaks(loop, exit);
        Stmt body = null;
        for (Stmt pred : cfg.getPredsOf(exit)) {
            if (!(pred instanceof If branch) || branch.getTarget() != exit
                    || !loop.contains(pred) || breaks.contains(pred)) continue;
            Stmt next = fallThrough(pred);
            if (!loop.contains(next) || !tails.stream().allMatch(t -> dom.dominates(next, t))) continue;
            if (body == null || dom.dominates(body, next)) body = next;
        }
        if (body == null) {
            throw new UnsupportedOperationException("ambiguous test and break before IR " + exit.getIndex());
        }
        return body;
    }

    private Set<Stmt> possibleBreaks(Set<Stmt> loop, Stmt exit) {
        // Disjuncts of an explicit break can jump straight to the loop's
        // exit. Start at the condition leading to the explicit goto: javac
        // may put the break itself on a different line from its condition.
        // Exclude the rest of the test region on the condition's line. If
        // javac attributed the guard and break to one line (or no debug
        // info exists), we may have no unambiguous entry and must stop.
        Set<Stmt> found = new HashSet<>();
        var work = new ArrayDeque<Stmt>();
        for (Stmt pred : cfg.getPredsOf(exit)) {
            if (pred instanceof Goto) work.add(pred);
        }
        while (!work.isEmpty()) {
            var here = work.remove();
            if (!found.add(here)) continue;
            for (var pred : cfg.getPredsOf(here)) {
                if (loop.contains(pred) && !dom.dominates(here, pred)
                        && (here instanceof Goto || pred.getLineNumber() <= 0 || here.getLineNumber() <= 0
                            || pred.getLineNumber() == here.getLineNumber())) {
                    work.add(pred);
                }
            }
        }
        return found;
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
