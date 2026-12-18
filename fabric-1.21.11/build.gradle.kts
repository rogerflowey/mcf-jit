plugins {
    id("fabric-loom") version "1.13.6"
}

base {
    archivesName.set("mcf-jit-fabric-1.21.11")
}

dependencies {
    minecraft("com.mojang:minecraft:1.21.11")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:0.141.7+1.21.11")

    implementation(project(":mcf-ir"))
    implementation(project(":mcf-jit-codegen")) {
        exclude(group = "org.ow2.asm")
    }
    implementation(project(path = ":datapack-turbo-1.21.11", configuration = "namedElements"))

    // Jar-in-Jar bundle of version-independent IR v2, JIT codegen, and standalone datapack-turbo
    // (Fabric Loader supplies OW2 ASM)
    include(project(":mcf-ir"))
    include(project(":mcf-jit-codegen"))
    include(project(":datapack-turbo-1.21.11"))
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}
