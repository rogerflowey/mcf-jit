// Pure Java 21+ JVM Bytecode JIT Codegen module (P0: Design Forward).
// Strictly ZERO net.minecraft.* imports!
tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

val testJavaVersion = findProperty("testJavaVersion")?.toString()?.toIntOrNull()
if (testJavaVersion != null) {
    tasks.withType<Test>().configureEach {
        javaLauncher.set(javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(testJavaVersion))
        })
    }
}

dependencies {
    api(project(":mcf-ir"))
    implementation("org.ow2.asm:asm:9.7.1")
    implementation("org.ow2.asm:asm-util:9.7.1")
    implementation("org.ow2.asm:asm-tree:9.7.1")
    implementation("org.ow2.asm:asm-analysis:9.7.1")
}
