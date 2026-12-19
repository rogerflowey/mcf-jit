// Pure Java 17+ MC-version-independent IR module.
// Strictly ZERO external compile dependencies and ZERO net.minecraft.* imports!
tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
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
