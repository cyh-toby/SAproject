package pascal.taie.frontend.java;

import org.objectweb.asm.ClassReader;
import pascal.taie.World;
import pascal.taie.config.Options;
import pascal.taie.frontend.java.classes.AsmClassSource;
import pascal.taie.frontend.java.classes.BytecodeClassBuilder;
import pascal.taie.frontend.java.classes.PhantomClassBuilder;
import pascal.taie.frontend.java.classes.PhantomClassSource;
import pascal.taie.frontend.java.ir.FastIRBuilder;
import pascal.taie.language.classes.ClassHierarchyImpl;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JClassLoader;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.ModuleFinder;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * For the standalone deadlock frontend only. All application classes are
 * present before analysis. It dispatches on concrete receiver types and
 * never enumerates JDK subclasses, so JDK metadata can be loaded on demand.
 * The package gives access to the course frontend's type system constructor.
 */
public final class DeadlockWorldBuilder extends JavaWorldBuilder {
    @Override
    public void build(Options options) {
        if (options.isUseCurrentJRE() && options.getAppClassPath().size() == 1
                && options.getClassPath().isEmpty() && options.getMainClass() == null
                && options.getAnalyses().isEmpty() && options.getPlanFile() == null
                && !options.isPreBuildIR() && !options.isWorldCacheMode() && !options.isAndroidMode()) {
            try {
                var sources = directory(Path.of(options.getAppClassPath().get(0)));
                if (!sources.isEmpty() && sources.keySet().containsAll(options.getInputClasses())) {
                    buildDirectory(options, sources);
                    return;
                }
            } catch (IOException | RuntimeException ignored) {
                // Preserve the course frontend's resolution and diagnostics
                // for inputs outside the standalone directory convention.
            }
        }
        super.build(options);
    }

    private static Map<String, AsmClassSource> directory(Path root) throws IOException {
        if (!Files.isDirectory(root)) return Map.of();
        var sources = new HashMap<String, AsmClassSource>();
        try (var paths = Files.walk(root)) {
            for (var it = paths.iterator(); it.hasNext();) {
                var file = it.next();
                if (Files.isSymbolicLink(file)) return Map.of();
                if (Files.isDirectory(file)) continue;
                String name = file.getFileName().toString();
                if (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".java")
                        || name.equals("module-info.class")) return Map.of();
                if (!name.endsWith(".class")) continue;
                var reader = new ClassReader(Files.readAllBytes(file));
                String resource = reader.getClassName() + ".class";
                var source = new AsmClassSource(reader, true, reader.readShort(6));
                if (!root.resolve(resource).toString().equals(file.toString())
                        || systemFile(source.className()) != null) return Map.of();
                if (sources.put(source.className(), source) != null) return Map.of();
            }
        }
        return sources;
    }

    private static void buildDirectory(Options options, Map<String, AsmClassSource> sources) {
        World.reset();
        var world = new World();
        World.set(world);
        world.setOptions(options);
        var loader = new Loader(sources);
        var types = loader.types;
        var hierarchy = new ClassHierarchyImpl(loader);
        loader.hierarchy = hierarchy;
        types.setHierarchy(hierarchy);
        world.setClassHierarchy(hierarchy);
        world.setTypeSystem(types);
        world.setImplicitEntries(implicitEntries.stream().map(hierarchy::getJREMethod)
                .filter(Objects::nonNull).toList());
        world.setNativeModel(getNativeModel(types, hierarchy, options));
        world.setIRBuilder(new FastIRBuilder(types));
    }

    // Only the running JDK's package index is shared. PlatformClassLoader
    // misses some system modules, and the host class path is not an input.
    private static final Map<String, List<Path>> MODULES = modules();

    private static Map<String, List<Path>> modules() {
        var modules = new HashMap<String, List<Path>>();
        var root = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules");
        for (var module : ModuleFinder.ofSystem().findAll()) {
            var dir = root.resolve(module.descriptor().name());
            for (String pkg : module.descriptor().packages()) {
                modules.computeIfAbsent(pkg, k -> new ArrayList<>()).add(dir);
            }
        }
        return modules;
    }

    private static Path systemFile(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return null;
        for (var dir : MODULES.getOrDefault(name.substring(0, dot), List.of())) {
            var path = dir.resolve(name.replace('.', '/') + ".class");
            if (Files.isRegularFile(path)) return path;
        }
        return null;
    }

    private static final class Loader implements JClassLoader {
        private final Map<String, JClass> loaded = new HashMap<>();
        private final FrontendTypeSystem types;
        private ClassHierarchyImpl hierarchy;

        Loader(Map<String, AsmClassSource> sources) {
            types = new FrontendTypeSystem(this);
            // Install every application identity before resolving relationships,
            // just as the course frontend does, including for very deep hierarchies.
            sources.forEach((name, source) -> loaded.put(name, new JClass(this, name, source)));
            sources.forEach((name, source) -> {
                var cls = loaded.get(name);
                new BytecodeClassBuilder(types, this, source, cls).build(cls);
            });
        }

        @Override public Collection<JClass> getLoadedClasses() { return loaded.values(); }

        @Override public JClass loadClass(String name) { return loadClass(name, true); }

        @Override public synchronized JClass loadClass(String name, boolean allowPhantom) {
            var existing = loaded.get(name);
            if (existing != null) return existing;
            var source = systemClass(name);
            if (source == null && !allowPhantom) return null;
            // Register before resolving parents, interfaces and outer classes.
            var phantom = source == null ? new PhantomClassSource(name, true) : null;
            var cls = new JClass(this, name, source != null ? source : phantom);
            loaded.put(name, cls);
            try {
                if (source != null) {
                    new BytecodeClassBuilder(types, this, source, cls).build(cls);
                } else {
                    new PhantomClassBuilder(types, phantom).build(cls);
                }
                if (hierarchy != null) hierarchy.addClass(cls);
                return cls;
            } catch (RuntimeException | LinkageError ex) {
                loaded.remove(name);
                throw ex;
            }
        }

        private static AsmClassSource systemClass(String name) {
            var file = systemFile(name);
            if (file == null) return null;
            try {
                var reader = new ClassReader(Files.readAllBytes(file));
                return new AsmClassSource(reader, false, reader.readShort(6));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
