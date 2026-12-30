plugins {
    id("io.pfaulabs.kotachi") version "0.14.0"
}

rootProject.name = "highload-v3-guard"

include(
    "guard-core",
    "guard-store-sqlite",
    "guard-store-pg",
    "guard-ton",
    "guard-metrics",
    "guard-cli",
    "examples:spring-ton",
)
