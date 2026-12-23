// Shared MC-version-independent Tiered JIT CallSite Runtime (ADR-4 & ADR-7).
// Strictly ZERO net.minecraft.* imports! Unifies TieredJitEngine & ServerJitManager state machines.
tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

dependencies {
    api(project(":mcf-ir"))
    api(project(":mcf-jit-codegen"))

    testImplementation(testFixtures(project(":mcf-ir")))
    testImplementation(testFixtures(project(":mcf-jit-codegen")))
}
