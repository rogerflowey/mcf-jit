// Pure Java 21+ JVM Bytecode JIT Codegen module (P0: Design Forward).
// Strictly ZERO net.minecraft.* imports!
plugins {
    `java-test-fixtures`
}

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
    api(project(":mcf-brigadier-frontend"))
    implementation("org.ow2.asm:asm:9.7.1")
    implementation("org.ow2.asm:asm-util:9.7.1")
    implementation("org.ow2.asm:asm-tree:9.7.1")
    implementation("org.ow2.asm:asm-analysis:9.7.1")
    compileOnly("com.mojang:brigadier:1.3.10")
    compileOnly("com.google.code.gson:gson:2.11.0")

    testImplementation(testFixtures(project(":mcf-brigadier-frontend")))
    testImplementation("com.mojang:brigadier:1.3.10")
    testImplementation("com.google.code.gson:gson:2.11.0")

    testFixturesApi(testFixtures(project(":mcf-ir")))
    testFixturesApi("com.mojang:brigadier:1.3.10")
    testFixturesImplementation("org.ow2.asm:asm:9.7.1")
}
