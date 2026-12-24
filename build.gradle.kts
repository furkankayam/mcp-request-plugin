import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.2.20"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.furkankayam.mcprequest"
version = "0.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdea("2025.3")
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(21)
    // Without this Kotlin generates overrides for every default method of the platform interfaces, deprecated ones too.
    compilerOptions.freeCompilerArgs.add("-jvm-default=no-compatibility")
}

intellijPlatform {
    buildSearchableOptions = false
    pluginConfiguration {
        id = "io.github.furkankayam.mcp-request"
        name = "MCP Request"
        version = project.version.toString()
        vendor {
            name = "furkankayam"
            url = "https://github.com/furkankayam"
        }
        ideaVersion {
            sinceBuild = "252"
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        // ./gradlew verifyPlugin -PverifyIde=<IDE folder> checks an installed IDE without downloading anything.
        val installed = providers.gradleProperty("verifyIde")
        if (installed.isPresent) freeArgs = listOf("-offline")
        ides {
            if (installed.isPresent) local(installed.get()) else recommended()
        }
    }
}

tasks.test {
    testLogging.exceptionFormat = TestExceptionFormat.FULL
    // On macOS Java would pick Aqua, which the IDE never uses and whose combo boxes fail with the IDE's editors.
    systemProperty("swing.defaultlaf", "javax.swing.plaf.metal.MetalLookAndFeel")
    // IDE tests share one sandbox, and two at once corrupt its index. So only one such class may run in parallel with the rest.
    // ./gradlew test --tests '*ScreenshotTest' -Pscreenshots redraws the pictures used in the README.
    if (providers.gradleProperty("screenshots").isPresent) {
        systemProperty("screenshots", file("docs/images").path)
    } else {
        exclude("**/ScreenshotTest*")
        maxParallelForks = 2
    }
}
