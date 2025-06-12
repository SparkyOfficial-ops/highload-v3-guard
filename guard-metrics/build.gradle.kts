plugins {
    `java-library`
}

dependencies {
    api(project(":guard-core"))
    api("io.micrometer:micrometer-core:1.14.5")
    api("io.micrometer:micrometer-registry-prometheus:1.14.5")

    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
