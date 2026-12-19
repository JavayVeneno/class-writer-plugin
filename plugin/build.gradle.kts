plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
}

repositories {
    mavenCentral()
    if (providers.gradleProperty("useAliyunMirror").orNull == "true") {
        maven("https://maven.aliyun.com/repository/central")
    }
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation(project(":core"))

    intellijPlatform {
        val localPath = providers.gradleProperty("platformLocalPath")
            .orElse(providers.environmentVariable("IDEA_HOME"))
        if (localPath.isPresent) {
            local(localPath.get())
        } else {
            intellijIdeaCommunity("2022.3.3")
        }
        bundledPlugin("com.intellij.java")
        pluginVerifier()
    }
}

intellijPlatform {
    projectName = "class-writer-plugin"

    pluginConfiguration {
        id = "com.classwriter.plugin"
        name = "Class Writer"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "223"
            untilBuild = "262.*"
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    pluginVerification {
        ides {
            recommended()
        }
    }

    instrumentCode = false
    buildSearchableOptions = false
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_1_8)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_1_8)
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
