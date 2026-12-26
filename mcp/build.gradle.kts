plugins {
    // Portable MCP server framework. Pure JVM (no Android dependency) so it can be
    // unit-tested on the desktop and reused in any host app.
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    testImplementation(libs.junit)
}
