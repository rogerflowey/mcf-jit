plugins {
    id("fabric-loom") version "1.13.6"
}

base {
    archivesName.set("mcf-jit-fabric-1.20.1")
}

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
    minecraft("com.mojang:minecraft:1.20.1")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:0.92.13+1.20.1")

    implementation(project(":mcf-ir"))
    implementation(project(":mcf-jit-codegen")) {
        exclude(group = "org.ow2.asm")
    }
    implementation(project(path = ":datapack-turbo-1.20.1", configuration = "namedElements"))

    // Jar-in-Jar bundle of version-independent IR v2, JIT codegen, and standalone datapack-turbo
    // (Fabric Loader supplies OW2 ASM)
    include(project(":mcf-ir"))
    include(project(":mcf-jit-codegen"))
    include(project(":datapack-turbo-1.20.1"))
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}
