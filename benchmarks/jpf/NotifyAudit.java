import gov.nasa.jpf.ListenerAdapter;
import gov.nasa.jpf.vm.ElementInfo;
import gov.nasa.jpf.vm.ThreadChoiceGenerator;
import gov.nasa.jpf.vm.ThreadInfo;
import gov.nasa.jpf.vm.VM;

import java.util.Arrays;

/** Observe the pinned JPF run without changing its scheduler, state or search. */
public final class NotifyAudit extends ListenerAdapter {
    private static void record(VM vm, String event, ThreadInfo caller, ElementInfo monitor) {
        if (!monitor.getClassInfo().getName().equals("java.lang.Object")) return;
        var cg = vm.getSystemState().getCurrentChoiceGeneratorOfType(ThreadChoiceGenerator.class);
        var choice = cg == null ? null : cg.getNextChoice();
        var waiting = Arrays.stream(monitor.getWaitingThreads()).mapToInt(ThreadInfo::getId).sorted().toArray();
        System.out.printf("AUDIT %s monitor=%d caller=%d currentChoice=%s waitingAfter=%s%n",
                event, monitor.getObjectRef(), caller.getId(), choice == null ? "-" : choice.getId(),
                Arrays.toString(waiting));
    }

    @Override public void objectWait(VM vm, ThreadInfo caller, ElementInfo monitor) {
        record(vm, "wait", caller, monitor);
    }

    @Override public void objectNotify(VM vm, ThreadInfo caller, ElementInfo monitor) {
        record(vm, "notify", caller, monitor);
    }
}
