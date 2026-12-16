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

tasks.test {
    useJUnitPlatform()
    inputs.dir(subjectClasses)
    inputs.dir(nativeDir)
    systemProperty("subjects.dir", subjectClasses.get().asFile.absolutePath)
    systemProperty("java.library.path", nativeDir.absolutePath)
}

tasks.withType<JavaExec>().configureEach {
    workingDir(rootProject.projectDir)
    systemProperty("java.library.path", nativeDir.absolutePath)
}

tasks.register<JavaExec>("demo") {
    group = "application"
    description = "Find and replay the J1 lock/join deadlock."
    inputs.dir(subjectClasses)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    args("analyze", subjectClasses.get().asFile.absolutePath, "<Demo: void main(int)>")
}
