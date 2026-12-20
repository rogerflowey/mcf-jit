plugins {
    java
    id("fabric-loom") version "1.13.6" apply false
}

allprojects {
    group = "com.mcfjit"
    version = findProperty("projectVersion")?.toString() ?: "0.4.0-alpha.2"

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

    java {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(21))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(21)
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
