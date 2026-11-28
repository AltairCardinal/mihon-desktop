import mihon.buildlogic.generatedBuildDir
import mihon.buildlogic.tasks.getLocaleCatalogTask
import mihon.buildlogic.tasks.getLocalesConfigTask
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins {
    id("mihon.library")
    kotlin("multiplatform")
    alias(libs.plugins.moko)
}

kotlin {
    androidTarget()
    jvm()

    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain {
            dependencies {
                api(libs.moko.core)
                api(projects.i18nSourceSession)
            }
        }
    }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

val generatedAndroidResourceDir = generatedBuildDir.resolve("android/res")

android {
    namespace = "tachiyomi.i18n"

    sourceSets {
        val main by getting
        main.res.srcDirs(
            "src/commonMain/resources",
            generatedAndroidResourceDir,
        )
    }

    lint {
        disable.addAll(listOf("MissingTranslation", "ExtraTranslation"))
    }
}

multiplatformResources {
    resourcesPackage.set("tachiyomi.i18n")
}

tasks {
    val localesConfigTask = project.getLocalesConfigTask(generatedAndroidResourceDir)
    preBuild {
        dependsOn(localesConfigTask)
    }
}

val generatedLocaleCatalogDir = generatedBuildDir.resolve("common/localeCatalog")
val localeCatalogTask = project.getLocaleCatalogTask(generatedLocaleCatalogDir)
kotlin.sourceSets.commonMain { kotlin.srcDir(generatedLocaleCatalogDir) }
tasks.configureEach {
    if (name.startsWith("compile") && name.contains("Kotlin")) dependsOn(localeCatalogTask)
}
