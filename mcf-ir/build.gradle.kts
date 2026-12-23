// Pure Java 21+ MC-version-independent IR module (P0: Design Forward; 1.20.1 frozen on legacy/mc-1.20.1).
// Strictly ZERO external compile dependencies and ZERO net.minecraft.* imports!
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
}
