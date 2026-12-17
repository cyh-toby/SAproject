import java.util.ArrayList;
import java.util.List;

/** Source-level control flow shared by the Java and historical loop experiments. */
final class LoopTemplates {
    private LoopTemplates() {}

    // @ marks the exact start of the source-level body in the reference program.
    static List<String> templates() {
        var tests = List.of("i < x", "i < x && i < 4", "i < x || i < 2",
                "i < x && (i < 2 || i < 5)", "i < x && (i < 2 || i < 5) && i != 4",
                "i < x && (i < 2 || i == 2 || i == 3)", "(i < x || i == 5) && i < 4",
                "(i < x && i < 3) || (i < 6 && i < x - 1)", "cond(i,x)", "touchAnd(i) < x",
                "(i < 2 ? i : i+1) < x", "i < x && (i==0 ? 1 : 2) > 0");
        var bodies = List.of("i++;", "i++; touch(i);", "if(i==2) break; i++;",
                "if(i>=2 || x==1) break; i++;", "if(i>=2 || x==1 || x==3) break; i++;",
                "i++; if(i==2) break;", "i++; if(i>=2 || x==1) break;",
                "i++; if(i>=2 && x==1) break;", "i++; if(i==2) continue; touch(i);",
                "i++; if(i==2) return;", "i++; if(i==1) touch(i);",
                "i++; if(i==2) touch(i); else touch(-i);");
        var programs = new ArrayList<String>();
        for (var test : tests) for (var body : bodies) {
            programs.add("while (" + test + ") {\n    @" + body + "\n}");
        }
        for (var test : tests) for (var body : bodies) {
            programs.add("do {\n    @" + body + "\n} while (" + test + ");");
        }
        for (var outer : List.of("while(i<2) { @! }", "do { @! } while (i<2);", "for (; i<2;) { @! }")) {
            for (var inner : List.of("while(j<x) { @j++; }", "do { @j++; } while(j<x);",
                    "for(;j<x;j++) { @touch(j); }", "while(j<x) { @if (j==1) break; j++; }",
                    "while(j<x) { @j++; if (j==1) continue; }")) {
                for (var body : List.of(inner + " i++;", "i++; " + inner, "i++; j=0; " + inner, inner + " i++; j=0;")) {
                    programs.add(outer.replace("!", body));
                }
            }
        }
        for (var test : List.of("i>=x", "i==x || i>=6", "i>=6 || i==x", "i>=id(x)", "i>=x && i>0")) {
            for (var loop : List.of("while (true)", "for(;;)")) {
                programs.add(loop + " {\n    @if (" + test + ") break;\n    i++;\n}");
                programs.add(loop + " {\n    @i++;\n    if (" + test + ") break;\n}");
            }
        }
        for (var branch : List.of("continue", "break", "return")) {
            programs.add("while (i<x) {\n    @i++;\n    if (i==3) " + branch + ";\n}");
        }
        return programs;
    }
}
