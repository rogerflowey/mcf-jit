plugins {
    id("net.fabricmc.fabric-loom")
    id("dev.kikugie.stonecutter")
}

val mcVersion = stonecutter.current.version
val is264Plus = stonecutter.eval(mcVersion, ">=26.4")
group = "com.mcfjit.fabric"

val fabricApiVersion = when (mcVersion) {
    "26.1.2" -> "0.155.5+26.1.2"
    "26.3" -> "0.170.0+26.3"
    "26.4.1" -> "0.170.0+26.4.1"
    else -> error("Unsupported MC 26.x version for fabric: $mcVersion")
}

val minecraftDependency = when (mcVersion) {
    "26.1.2" -> ">=26.1 <=26.1.2"
    "26.3" -> "26.3"
    "26.4.1" -> ">=26.4 <=26.4.1"
    else -> mcVersion
}

base {
    archivesName.set("mcf-jit-fabric-$mcVersion")
}

if (!is264Plus) {
    tasks.named<JavaCompile>("compileJava") {
        exclude("com/mcfjit/fabric12111/mixin/AccessorCommandBox.java")
        exclude("com/mcfjit/fabric12111/mixin/AccessorValidationWrapper.java")
    }
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")

    implementation(project(":mcf-ir"))
    implementation(project(":mcf-brigadier-frontend")) {
        exclude(group = "com.mojang", module = "brigadier")
        exclude(group = "com.google.code.gson", module = "gson")
    }
    implementation(project(":mcf-jit-codegen")) {
        exclude(group = "org.ow2.asm")
    }
    implementation(project(":mcf-jit-runtime")) {
        exclude(group = "org.ow2.asm")
    }
    implementation(project(":datapack-turbo:$mcVersion"))

    // Jar-in-Jar bundle of version-independent IR v2, Brigadier frontend, JIT codegen,
    // shared tiered runtime, and matching standalone datapack-turbo
    // (Fabric Loader supplies OW2 ASM; Minecraft supplies Brigadier & Gson)
    include(project(":mcf-ir"))
    include(project(":mcf-brigadier-frontend"))
    include(project(":mcf-jit-codegen"))
    include(project(":mcf-jit-runtime"))
    include(project(":datapack-turbo:$mcVersion"))

    testImplementation(testFixtures(project(":mcf-ir")))
    testImplementation(testFixtures(project(":mcf-jit-codegen")))
    testImplementation(project(path = ":datapack-turbo:$mcVersion", configuration = "harnessElements"))
}

tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("minecraft_dependency", minecraftDependency)
    filesMatching("fabric.mod.json") {
        expand(
            "version" to project.version,
            "minecraft_dependency" to minecraftDependency
        )
    }
}

loom {
    runs {
        named("server") {
            source(sourceSets.test.get())
            val conformanceJvmArgsProp = findProperty("conformanceJvmArgs")?.toString()
            if (!conformanceJvmArgsProp.isNullOrBlank()) {
                conformanceJvmArgsProp.split(" ").filter { it.isNotBlank() }.forEach { vmArg(it) }
            }
        }
    }
}
