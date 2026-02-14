plugins {
    `java-library`
}

dependencies {
    implementation(project(":guard-core"))
    implementation(project(":guard-store-sqlite"))
    implementation(project(":guard-store-pg"))
    implementation(project(":guard-ton"))
    implementation(project(":guard-metrics"))
    implementation("org.springframework:spring-context:6.2.3")
    implementation("jakarta.annotation:jakarta.annotation-api:2.1.1")

    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.16")
}
