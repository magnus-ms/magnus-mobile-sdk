pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "magnus-android"
include(":magnus")
include(":example")
project(":example").projectDir = file("../examples/android")
