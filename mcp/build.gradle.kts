plugins {
    // Portable MCP server framework. Pure JVM (no Android dependency) so it can be
    // unit-tested on the desktop and reused in any host app.
    alias(libs.plugins.kotlin.jvm)
    // AGENT-BRIDGE: publish the module to Maven Local (and, via JitPack, to any Maven consumer).
    `maven-publish`
}

kotlin {
    jvmToolchain(21)
}

// AGENT-BRIDGE: ship a -sources.jar next to the binary jar.
java {
    withSourcesJar()
}

dependencies {
    testImplementation(libs.junit)
}

// AGENT-BRIDGE: dev.glassesbridge:mcp:<VERSION_NAME or 0.2.0>; ./gradlew :mcp:publishToMavenLocal
publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            groupId = "dev.glassesbridge"
            artifactId = "mcp"
            version = providers.environmentVariable("VERSION_NAME").orNull?.takeIf { it.isNotBlank() } ?: "0.2.0"
        }
    }
}
