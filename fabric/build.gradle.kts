plugins {
    id("fabric-loom")
    id("dev.kikugie.stonecutter")
}

val mcVersion = stonecutter.current.version
val isPre1205 = stonecutter.eval(mcVersion, "<1.20.5")
group = "com.mcfjit.fabric"

val fabricApiVersion = when (mcVersion) {
    "1.20.4" -> "0.97.3+1.20.4"
    "1.21.1" -> "0.116.19+1.21.1"
    "1.21.4" -> "0.119.4+1.21.4"
    "1.21.8" -> "0.136.1+1.21.8"
    "1.21.11" -> "0.141.7+1.21.11"
    else -> error("Unsupported MC version for fabric: $mcVersion")
}

val minecraftDependency = when (mcVersion) {
    "1.20.4" -> "1.20.4"
    "1.21.1" -> ">=1.21 <=1.21.1"
    "1.21.4" -> "1.21.4"
    "1.21.8" -> "1.21.8"
    "1.21.11" -> "1.21.11"
    else -> mcVersion
}

base {
    archivesName.set("mcf-jit-fabric-$mcVersion")
}

if (isPre1205) {
    sourceSets.named("main") {
        java.srcDir(rootProject.file("fabric/src/mc1204/java"))
    }
    tasks.named<JavaCompile>("compileJava") {
        exclude("com/mcfjit/fabric12111/mixin/AccessorCustomData.java")
    }
} else {
    val mc121plus = sourceSets.create("mc121plus")
    sourceSets.named("main") {
        java.srcDir(mc121plus.java.sourceDirectories)
    }
    if (!stonecutter.current.isActive) {
        tasks.named("compileJava") {
            dependsOn(stonecutter.tasks.generateTaskName(mc121plus))
        }
    }
    tasks.named("compileMc121plusJava") { enabled = false }
    tasks.named("processMc121plusResources") { enabled = false }
    tasks.named("mc121plusClasses") { enabled = false }
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")

    implementation(project(":mcf-ir"))
    implementation(project(":mcf-brigadier-frontend")) {
        exclude(group = "com.mojang", module = "brigadier")
        exclude(group = "com.google.code.gson")
    }
    implementation(project(":mcf-jit-codegen")) {
        exclude(group = "org.ow2.asm")
    }
    implementation(project(":mcf-jit-runtime")) {
        exclude(group = "org.ow2.asm")
    }
    implementation(project(path = ":datapack-turbo:$mcVersion", configuration = "namedElements"))

    // Jar-in-Jar bundle of version-independent IR v2, Brigadier frontend, JIT codegen, tiered runtime,
    // and matching standalone datapack-turbo (Fabric Loader supplies OW2 ASM; MC supplies Brigadier & Gson)
    include(project(":mcf-ir"))
    include(project(":mcf-brigadier-frontend"))
    include(project(":mcf-jit-codegen"))
    include(project(":mcf-jit-runtime"))
    include(project(":datapack-turbo:$mcVersion"))

    testImplementation(testFixtures(project(":mcf-ir")))
    testImplementation(testFixtures(project(":mcf-brigadier-frontend")))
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
                vmArgs(conformanceJvmArgsProp.split(" ").filter { it.isNotBlank() })
            }
        }
    }
}
