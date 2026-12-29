pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "WindBro"
include(":app")
// Emulator-only other-app traffic probe for TunnelTrafficTest;
// never part of the release APK.
include(":trafficprobe")
