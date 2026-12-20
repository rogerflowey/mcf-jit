plugins {
    java
    id("net.fabricmc.fabric-loom") version "1.20.2" apply false
}

allprojects {
    group = "com.mcfjit"
    version = findProperty("projectVersion")?.toString() ?: "0.4.0-alpha.1"

    repositories {
        mavenCentral()
        maven("https://libraries.minecraft.net/")
    }
}

subprojects {
    if (project.path == ":datapack-turbo" || project.path == ":fabric") {
        return@subprojects
    }

    apply(plugin = "java-library")

    val sharedCores = setOf(
        ":mcf-ir",
        ":mcf-brigadier-frontend",
        ":mcf-jit-codegen",
        ":mcf-jit-runtime",
        ":datapack-turbo-common"
    )
    val isSharedCore = project.path in sharedCores
    if (isSharedCore) {
        // Isolate Gradle 9 / JDK 25 build outputs from root Gradle 8 / JDK 21 build/ directories!
        layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("shared-core/${project.name}"))
    }

    java {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(if (isSharedCore) 21 else 25)
    }

    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
