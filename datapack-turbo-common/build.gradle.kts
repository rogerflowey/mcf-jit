// Pure Java 21+ standalone zero-JIT shared core for Datapack Turbo (ADR-4, ADR-6, ADR-7).
// Strictly ZERO net.minecraft.* and ZERO JIT/ASM imports!
tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

dependencies {
}
