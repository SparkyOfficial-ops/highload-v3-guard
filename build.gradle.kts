import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.2.20" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}

val resolvedVersion = providers.gradleProperty("releaseVersion").orElse("0.3.0").get()

allprojects {
    group = "io.github.sparkyofficial-ops"
    version = resolvedVersion

    repositories {
        mavenCentral()
    }
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "jacoco")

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

    tasks.withType<JacocoReport>().configureEach {
        dependsOn(tasks.withType<Test>())
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
    }
}

val libraryModules = mapOf(
    "guard-core" to "Batch state machine, 23-bit query_id allocator, adaptive batcher, and engine loop for highload-v3-guard.",
    "guard-store-sqlite" to "SQLite WAL storage backend for highload-v3-guard.",
    "guard-store-pg" to "PostgreSQL storage backend (HikariCP and advisory locks) for highload-v3-guard.",
    "guard-ton" to "Highload v3 BOC builder (TON and TEP-74 jettons), Toncenter v2/v3 HTTP client, and FakeTonTransport.",
    "guard-metrics" to "Micrometer and Prometheus metrics for highload-v3-guard.",
)

subprojects.filter { it.name in libraryModules }.forEach { proj ->
    proj.apply(plugin = "com.vanniktech.maven.publish")
    val skipSigning = providers.gradleProperty("skipSigning").map(String::toBoolean).getOrElse(false)
    proj.extensions.configure<MavenPublishBaseExtension>("mavenPublishing") {
        publishToMavenCentral(automaticRelease = true)
        if (!skipSigning) {
            signAllPublications()
        }
        coordinates(proj.group.toString(), proj.name, proj.version.toString())

        pom {
            name.set(proj.name)
            description.set(libraryModules.getValue(proj.name))
            inceptionYear.set("2026")
            url.set("https://github.com/SparkyOfficial-ops/highload-v3-guard")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("SparkyOfficial-ops")
                    name.set("SparkyOfficial-ops")
                    url.set("https://github.com/SparkyOfficial-ops")
                }
            }
            scm {
                url.set("https://github.com/SparkyOfficial-ops/highload-v3-guard")
                connection.set("scm:git:git://github.com/SparkyOfficial-ops/highload-v3-guard.git")
                developerConnection.set("scm:git:ssh://git@github.com/SparkyOfficial-ops/highload-v3-guard.git")
            }
        }
    }

    proj.extensions.configure<PublishingExtension>("publishing") {
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/SparkyOfficial-ops/highload-v3-guard")
                credentials {
                    username = providers.gradleProperty("gpr.user")
                        .orElse(providers.environmentVariable("GITHUB_ACTOR"))
                        .orNull
                    password = providers.gradleProperty("gpr.key")
                        .orElse(providers.environmentVariable("GITHUB_TOKEN"))
                        .orNull
                }
            }
        }
    }
}
