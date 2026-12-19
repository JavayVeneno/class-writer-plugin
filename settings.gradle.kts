pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        if (providers.gradleProperty("useAliyunMirror").orNull == "true") {
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/central")
        }
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        if (providers.gradleProperty("useAliyunMirror").orNull == "true") {
            maven("https://maven.aliyun.com/repository/central")
        }
    }
}

rootProject.name = "class-writer-plugin"

include("core")
include("plugin")
