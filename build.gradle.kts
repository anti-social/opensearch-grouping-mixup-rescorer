plugins {
    java
    idea
    id("opensearch.opensearchplugin")
    id("opensearch.java-agent")
    id("com.netflix.nebula.ospackage")
}

configure<JavaPluginExtension> {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

configureOpensearchPlugin(
    name = project.name,
    description = "Adds rescorer for mixing up search hits inside their groups",
    classname = "company.evo.opensearch.plugin.GroupingMixupPlugin",
    numberOfTestClusterNodes = 2,
    // Compatibility between MINOR update is not working at the moment:
    // https://github.com/opensearch-project/OpenSearch/issues/18787
    opensearchCompatibility = OpensearchCompatibility.REVISION,
)

version = Versions.project

// Test clusters run OpenSearch with an empty environment. On systems without /usr/bin tools
// (NixOS, see shell.nix) their shell scripts need an explicit PATH.
System.getenv("TEST_CLUSTER_PATH")?.let { testClusterPath ->
    configure<NamedDomainObjectContainer<org.opensearch.gradle.testclusters.OpenSearchCluster>> {
        named("integTest") {
            environment("PATH", testClusterPath)
        }
    }
}

// ---------------------------------------------------------------------------
// JMH micro-benchmarks: ./gradlew jmh [-Pjmh.include=<regex>] [-Pjmh.args="..."] [-Pjmh.results=<file.json>]
// They are not part of `check`, `assemble` or the plugin bundle.
// ---------------------------------------------------------------------------
val jmhVersion = "1.37"

val jmhSourceSet = sourceSets.create("jmh") {
    // test classpath brings the OpenSearch test framework
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output +
        configurations.testCompileClasspath.get()
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output +
        configurations.testRuntimeClasspath.get()
}

dependencies {
    "jmhImplementation"("org.openjdk.jmh:jmh-core:$jmhVersion")
    "jmhAnnotationProcessor"("org.openjdk.jmh:jmh-generator-annprocess:$jmhVersion")
}

// OpenSearch build-tools add `-proc:none` to every javac task, which disables the JMH generator
tasks.named<JavaCompile>("compileJmhJava") {
    doFirst {
        options.compilerArgs.removeAll { it == "-proc:none" }
    }
}

// OpenSearch precommit checks are meant for production code, not for benchmarks
tasks.matching { it.name.endsWith("Jmh") && it.name != "compileJmh" }.configureEach {
    if (name.startsWith("forbiddenApis") || name.startsWith("checkstyle") || name.startsWith("spotless")) {
        enabled = false
    }
}

tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    description = "Runs JMH benchmarks"
    dependsOn(tasks.named("jmhClasses"))
    classpath = jmhSourceSet.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    val include = (project.findProperty("jmh.include") as String?) ?: ".*"
    val extra = (project.findProperty("jmh.args") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
    val results = (project.findProperty("jmh.results") as String?)
        ?: layout.buildDirectory.file("jmh-result.json").get().asFile.path
    args = listOf(include, "-rf", "json", "-rff", results) + extra
}
