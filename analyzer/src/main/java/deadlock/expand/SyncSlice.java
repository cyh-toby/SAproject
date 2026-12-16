package deadlock.expand;

import deadlock.model.Program.Method;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Backward liveness for the local symbolic state. Keep every control edge, call,
 * budget marker and potentially trapping operation. Unsupported operations remain
 * barriers even if their return values are dead. Only discard dead local bindings.
 */
public final class SyncSlice {
    private final BitSet[] liveIn;

    public SyncSlice(Method method) {
        var code = method.code();
        liveIn = new BitSet[code.size()];
        var predecessors = new ArrayList<List<Integer>>();
        var pending = new ArrayDeque<Integer>();
        for (int i = 0; i < code.size(); i++) {
            predecessors.add(new ArrayList<>());
            liveIn[i] = new BitSet();
            pending.push(i);
        }
        for (int i = 0; i < code.size(); i++) {
            var op = code.get(i);
            if (op.next() >= 0) predecessors.get(op.next()).add(i);
            if (op.jump() >= 0) predecessors.get(op.jump()).add(i);
        }
        while (!pending.isEmpty()) {
            int pc = pending.pop();
            var op = code.get(pc);
            var live = new BitSet();
            if (op.next() >= 0) live.or(liveIn[op.next()]);
            if (op.jump() >= 0) live.or(liveIn[op.jump()]);
            if (op.dst() >= 0) live.clear(op.dst());
            for (int slot : op.args()) live.set(slot);
            if (!live.equals(liveIn[pc])) {
                liveIn[pc] = live;
                pending.addAll(predecessors.get(pc));
            }
        }
    }

    public boolean needs(int pc, int slot) {
        return liveIn[pc].get(slot);
    }
}
