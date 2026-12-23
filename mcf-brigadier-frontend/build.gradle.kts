// Shared Brigadier + Gson frontend (ADR-1 & ADR-8): ZERO net.minecraft.* imports!
// Consumes live Brigadier CommandNode graphs & Gson JsonElement predicates across MC 1.21.x & 26.x+.
plugins {
    `java-test-fixtures`
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

dependencies {
    api(project(":mcf-ir"))
    compileOnly("com.mojang:brigadier:1.3.10")
    compileOnly("com.google.code.gson:gson:2.11.0")

    testFixturesApi(project(":mcf-ir"))
    testFixturesApi(testFixtures(project(":mcf-ir")))
    testFixturesApi("com.mojang:brigadier:1.3.10")
    testFixturesApi("com.google.code.gson:gson:2.11.0")

    testImplementation(testFixtures(project(":mcf-ir")))
    testImplementation("com.mojang:brigadier:1.3.10")
    testImplementation("com.google.code.gson:gson:2.11.0")
}
