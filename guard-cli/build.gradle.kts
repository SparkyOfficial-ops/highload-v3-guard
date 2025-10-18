plugins {
    application
}

application {
    mainClass.set("io.highloadguard.cli.GuardCliKt")
}

dependencies {
    implementation(project(":guard-core"))
    implementation(project(":guard-store-sqlite"))
    implementation(project(":guard-store-pg"))
    implementation(project(":guard-ton"))
    implementation(project(":guard-metrics"))
    implementation("ch.qos.logback:logback-classic:1.5.16")

    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
