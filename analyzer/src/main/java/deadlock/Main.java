package deadlock;

import deadlock.frontend.taie.TaiEFrontend;

import java.nio.file.Path;

public final class Main {
    public static void main(String[] args) {
        if (args.length != 3 || !args[0].equals("inspect")) {
            System.err.println("Usage: deadlock.Main inspect <classes-dir> \"<Demo: void main(int)>\"");
            System.exit(2);
        }

        var method = TaiEFrontend.inspect(Path.of(args[1]), args[2]);
        System.out.printf("%s  |  normal CFG: %d nodes%n", method.signature(), method.cfgNodes());
        for (var call : method.calls()) {
            System.out.printf("  IR %d  line %d  %s%n", call.irIndex(), call.line(), call.description());
        }
    }
}
