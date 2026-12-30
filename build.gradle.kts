import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.2.20" apply false
}

allprojects {
    group = "io.highloadguard"
    version = "0.3.0"

    repositories {
        mavenCentral()
    }
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
            freeCompilerArgs.addAll("-Xjsr305=strict")
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}

val libraryModules = setOf(
    "guard-core",
    "guard-store-sqlite",
    "guard-store-pg",
    "guard-ton",
    "guard-metrics",
)

subprojects.filter { it.name in libraryModules }.forEach { proj ->
    proj.apply(plugin = "maven-publish")
    proj.extensions.configure<PublishingExtension>("publishing") {
        publications {
            create<MavenPublication>("maven") {
                from(proj.components["java"])
            }
        }
    }
}
