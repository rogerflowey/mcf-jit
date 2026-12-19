// Shared Brigadier + Gson frontend (ADR-1 & ADR-8): ZERO net.minecraft.* imports!
// Consumes live Brigadier CommandNode graphs & Gson JsonElement predicates across MC 1.21.x & 26.x+.
tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

dependencies {
    api(project(":mcf-ir"))
    compileOnly("com.mojang:brigadier:1.3.10")
    compileOnly("com.google.code.gson:gson:2.11.0")

    testImplementation("com.mojang:brigadier:1.3.10")
    testImplementation("com.google.code.gson:gson:2.11.0")
}
