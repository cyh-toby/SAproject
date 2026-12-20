import java.util.Properties

plugins {
    application
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
}

application {
    mainClass.set("deadlock.Main")
}

repositories {
    mavenCentral()
}

// Run the course build in its own settings. Its fatJar resolves runtimeClasspath
// during task creation, which cannot happen from a composite build's consumer.
val taie = rootProject.file("third_party/Tai-e")
val buildTaiE = tasks.register<GradleBuild>("buildTaiE") {
    dir = taie
    tasks = listOf("fatJar")
}
val metadata = Properties().apply {
    taie.resolve("gradle.properties").inputStream().use { load(it) }
}
val jarName = "${metadata.getProperty("projectArtifactId")}-all-${metadata.getProperty("projectVersion")}.jar"
val taieJar = files(taie.resolve("build/$jarName")).builtBy(buildTaiE)
val nativeDir = taie.resolve("build/smt-native")

// Tai-e reads a single classpath resource for all passes. Keep the original
// registry intact, appending the project entry during the build.
val registry = tasks.register("generateAnalysisRegistry") {
    val original = taie.resolve("src/main/resources/tai-e-analyses.yml")
    val extension = file("src/main/deadlock.yml")
    val merged = layout.buildDirectory.file("generated/registry/tai-e-analyses.yml")
    inputs.files(original, extension)
    outputs.file(merged)
    doLast {
        val output = merged.get().asFile
        output.parentFile.mkdirs()
        output.writeText(original.readText().trimEnd() + "\n\n" + extension.readText())
    }
}

tasks.processResources {
    from(registry)
}

val prepareSmt = tasks.register<Sync>("prepareSmt") {
    from(files(nativeDir).builtBy(buildTaiE))
    into(layout.buildDirectory.dir("smt-native"))
}

tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Build the course-style Tai-e launcher with the deadlock analysis."
    dependsOn(buildTaiE, prepareSmt)
    archiveFileName.set("tai-e-deadlock.jar")
    destinationDirectory.set(layout.buildDirectory)
    manifest { attributes["Main-Class"] = "deadlock.Main" }
    from(sourceSets.main.get().output)
    from(zipTree(taie.resolve("build/$jarName"))) {
        exclude("tai-e-analyses.yml", "META-INF/MANIFEST.MF")
    }
}

// JavaSMT also looks for the platform libraries alongside its JAR in a distribution.
distributions.main {
    contents {
        from(files(nativeDir).builtBy(buildTaiE)) { into("lib") }
    }
}

dependencies {
    implementation(taieJar)
    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}

// Input programs are bytecode to inspect. Keep them off the analyzer classpath.
val subjects = sourceSets.create("subjects")
val subjectClasses = tasks.named<JavaCompile>(subjects.compileJavaTaskName).flatMap {
    it.destinationDirectory
}

tasks.processTestResources {
    from(rootProject.file("benchmarks/catalog.tsv")) { into("benchmarks") }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    if (name != "benchmark") inputs.dir(subjectClasses)
    inputs.dir(nativeDir)
    inputs.files(rootProject.fileTree("benchmarks") {
        include("java/*.java", "java/*.tsv", "contexts/*.java",
            "jacontebe/java/*.java", "jacontebe/cases.tsv", "jacontebe/fixed.tsv")
    })
    systemProperty("benchmarks.dir", rootProject.file("benchmarks").absolutePath)
    inputs.dir(rootProject.file("benchmarks/shared"))
    if (name == "test") {
        for (suite in listOf("heap", "wait", "paired", "protocols", "routing", "paths")) {
            inputs.dir(rootProject.file("benchmarks/$suite"))
        }
    }
    systemProperty("shared.dir", rootProject.file("benchmarks/shared").absolutePath)
    if (name != "benchmark") systemProperty("subjects.dir", subjectClasses.get().asFile.absolutePath)
    inputs.dir(file("src/test/pku"))
    systemProperty("pku.dir", file("src/test/pku").absolutePath)
    systemProperty("java.library.path", nativeDir.absolutePath)
}

// check runs a small native sample. The historical protocol benchmarks are opt-in.
tasks.test {
    useJUnitPlatform { excludeTags("legacy-benchmark") }
    systemProperty("cli.classpath", sourceSets.main.get().runtimeClasspath.asPath)
}

fun registerBenchmark(name: String, legacy: Boolean, shared: Boolean = false) = tasks.register<Test>(name) {
    group = "verification"
    description = if (legacy) "Run the archived Sync schedule benchmarks." else
        "Analyze ordinary Java programs and compare their schedules with exhaustive search."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags(if (legacy) "legacy-benchmark" else "benchmark") }
    if (shared) filter { includeTestsMatching("deadlock.bench.JavaBenchmarkTest") }
    maxHeapSize = "1536m"
    val results = layout.buildDirectory.dir(when {
        legacy -> "benchmarks/schedules"
        shared -> "benchmarks/shared-regression"
        else -> "benchmarks/java"
    })
    systemProperty("deadlock.bench.shared", shared)
    outputs.dir(results)
    outputs.upToDateWhen { false }
    systemProperty("deadlock.bench.full", "true")
    systemProperty("deadlock.bench.output", results.get().asFile.absolutePath)
    systemProperty("deadlock.bench.extra", providers.gradleProperty("benchExtra").getOrElse("128"))
    systemProperty("deadlock.bench.seed", providers.gradleProperty("benchSeed").getOrElse("0x5a17"))
    shouldRunAfter(tasks.test)
}

registerBenchmark("benchmark", false)
registerBenchmark("sharedRegression", false, shared = true)
registerBenchmark("legacyBenchmark", true)

tasks.register<Test>("sharedBenchmark") {
    group = "verification"
    description = "Compare the full shared-memory SMT pass with exhaustive SC interleavings."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("shared-benchmark") }
    val results = layout.buildDirectory.dir("benchmarks/shared")
    outputs.dir(results)
    outputs.upToDateWhen { false }
    systemProperty("deadlock.bench.full", "true")
    systemProperty("deadlock.bench.output", results.get().asFile.absolutePath)
    shouldRunAfter(tasks.test)
}

tasks.withType<JavaExec>().configureEach {
    workingDir(rootProject.projectDir)
    systemProperty("java.library.path", nativeDir.absolutePath)
}

val loopBench = sourceSets.create("loopBench") {
    java.setSrcDirs(listOf(rootProject.file("benchmarks/loops")))
    compileClasspath += sourceSets.main.get().output + taieJar
    runtimeClasspath += sourceSets.main.get().output + taieJar
}

dependencies {
    testImplementation(loopBench.output)
}

fun registerLoopBenchmark(name: String, legacy: Boolean) = tasks.register<JavaExec>(name) {
    group = "verification"
    description = "Check bounded loop traces against instrumented JVM execution."
    classpath = loopBench.runtimeClasspath
    mainClass.set(if (legacy) "LoopBenchmark" else "JavaLoopBenchmark")
    val mode = providers.gradleProperty("loopMode").getOrElse("default")
    val source = if (providers.gradleProperty("markLoops").getOrElse("false").toBooleanStrict()) "marked" else "raw"
    require(mode in listOf("none", "default", "all"))
    val prefix = if (legacy) "loops" else "java-loops"
    val results = layout.buildDirectory.dir("benchmarks/$prefix-$source-$mode")
    args(mode, results.get().asFile.absolutePath, source)
    maxHeapSize = "512m"
}

registerLoopBenchmark("loopBenchmark", false)
registerLoopBenchmark("legacyLoopBenchmark", true)

tasks.register<JavaExec>("demo") {
    group = "application"
    description = "Solve for the two inputs and schedule that trigger a Java deadlock."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    args("-cp", file("src/test/pku").absolutePath, "--input-classes", "SymbolicOrder",
        "-a", "deadlock", "--output", layout.buildDirectory.file("demo.txt").get().asFile.absolutePath)
}

tasks.register<JavaExec>("demoSync") {
    group = "application"
    description = "Find and replay the J1 lock/join deadlock."
    inputs.dir(subjectClasses)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    args("analyze", subjectClasses.get().asFile.absolutePath, "<Demo: void main(int)>")
}
