import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.20"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

apply(from = "gradle/release.gradle.kts")

group = "dev.requestnest"
version = extra["releaseVersion"] as String

fun setting(name: String) = providers.gradleProperty(name)

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        intellijIdea(setting("platformVersion"))
        bundledPlugin("com.intellij.modules.json")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("stdlib"))
}

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

intellijPlatform {
    pluginConfiguration {
        changeNotes = project.extra["changeNotes"] as String
        vendor {
            name = setting("pluginVendorName")
            setting("pluginVendorEmail").orNull?.ifBlank { null }?.let { email = it }
            setting("pluginVendorUrl").orNull?.ifBlank { null }?.let { url = it }
        }
        ideaVersion {
            sinceBuild = setting("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }
    // Empty outside the release workflow. Without a certificate the signing step is skipped.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        channels = listOf(project.extra["releaseChannel"] as String)
    }
    pluginVerification {
        // Not recommended(): that downloads more IDEs than fit on a GitHub runner.
        ides {
            setting("verifyVersions").get().split(',').forEach { create(IntelliJPlatformType.IntellijIdea, it.trim()) }
        }
    }
}
