import java.util.Properties
import org.gradle.api.tasks.bundling.Zip

val appVersionName = rootProject.extra["appVersionName"] as String
val appVersionCode = rootProject.extra["appVersionCode"] as Int

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.room3)
    alias(libs.plugins.protobuf)
//    alias(libs.plugins.hilt)
    id("kotlin-parcelize")
}

val localPropsFile = rootProject.file("local.properties")
val props = Properties().apply {
    if (localPropsFile.exists()) {
        load(localPropsFile.inputStream())
    }
}

val releaseSigningAvailable = listOf(
    "RELEASE_STORE_FILE",
    "RELEASE_STORE_PASSWORD",
    "RELEASE_KEY_ALIAS",
    "RELEASE_KEY_PASSWORD"
).all { props[it]?.toString()?.isNotBlank() == true }

room3 {
    schemaDirectory("$projectDir/schemas")
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }

    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java")
                create("kotlin")
            }
        }
    }
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "kotlin.uuid.ExperimentalUuidApi",
            "kotlinx.coroutines.FlowPreview",
            "kotlinx.serialization.ExperimentalSerializationApi",
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "dev.chrisbanes.haze.ExperimentalHazeApi",
            "com.google.accompanist.permissions.ExperimentalPermissionsApi"
        )
    }
}

android {
    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
        if (releaseSigningAvailable) {
            create("release") {
                storeFile = file(props["RELEASE_STORE_FILE"] as String)
                storePassword = props["RELEASE_STORE_PASSWORD"] as String
                keyAlias = props["RELEASE_KEY_ALIAS"] as String
                keyPassword = props["RELEASE_KEY_PASSWORD"] as String
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    namespace = "me.kavishdevar.librepods"
    compileSdk = 37

    defaultConfig {
        applicationId = "me.kavishdevar.librepods"
        minSdk = 33
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        // Nur 64-Bit: `:findmy` bringt CPython mit, und Chaquopy liefert es ausschliesslich
        // fuer arm64-v8a/x86_64. Ohne diese Einschraenkung wuerde das Merging mit :findmy
        // fehlschlagen (und die 32-Bit-ABIs waeren ohne Python ohnehin kaputt).
        ndk {
            abiFilters.clear()
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro"
            )
            externalNativeBuild {
                cmake {
                    arguments += "-DCMAKE_BUILD_TYPE=Release"
                }
            }
            // Immer signieren (Release-Keystore falls vorhanden, sonst Debug-Keystore mit V1+V2+V3),
            // damit erzeugte Release-APKs auf jedem Geraet direkt installierbar sind.
            signingConfig = if (releaseSigningAvailable) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            if (releaseSigningAvailable) {
                signingConfig = signingConfigs.getByName("release")
            }
            versionNameSuffix = "-debug"
        }
    }
    productFlavors {
        create("foss") {
            dimension = "env"
            buildConfigField("Boolean", "PLAY_BUILD", "false")
        }
        create("play") {
            dimension = "env"
            buildConfigField("Boolean", "PLAY_BUILD", "true")
            versionNameSuffix = "-play"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
        viewBinding = true
        buildConfig = true
        aidl = true
    }
    androidResources {
        generateLocaleConfig = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    lint {
        checkDependencies = false
        checkGeneratedSources = false
    }

    ndkVersion = "30.0.14904198"

    flavorDimensions += "env"
}

dependencies {
    implementation(project(":core"))
    implementation(project(":findmy"))
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
    implementation("com.google.guava:guava:33.0.0-android")
    implementation("androidx.slice:slice-builders:1.0.0")
    implementation("androidx.slice:slice-core:1.0.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.accompanist.permissions)
    implementation(libs.androidx.core.ktx)
    // Periodischer Standort-Abruf im Hintergrund (Find My).
    implementation(libs.androidx.work.runtime.ktx)
    // Karte ohne API-Key und ohne Play Services - wichtig fuer den Foss-Build.
    implementation(libs.osmdroid)
    implementation(libs.androidx.foundation.layout)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.annotations)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.blur.materials)
    implementation(libs.haze.blur.material3)
    implementation(libs.haze.glass)
    implementation(libs.haze.glass.material3)
    implementation(libs.androidx.dynamicanimation)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.billing)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.compose.foundation.layout)
    implementation(libs.aboutlibraries.compose)
    implementation(libs.aboutlibraries.compose.m3)
    implementation(libs.backdrop)
//    implementation(libs.hilt)
//    implementation(libs.hilt.compiler)
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.play.review)
    implementation(libs.play.review.ktx)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.navigationevent)
    implementation(libs.androidx.room3.runtime)
    ksp(libs.androidx.room3.compiler)
    implementation(libs.kotlinx.serialization.cbor)
    implementation(libs.protobuf.kotlin)
    implementation(libs.shizuku.api)
//    compileOnly(files("../../../framework-classes.jar"))
    implementation(libs.androidx.healthconnect.client)
    implementation(libs.materialKolor.material3)

    // Real ColorOS 17 (COUI 17) Compose library for the AirPods fallback UI
    implementation("io.github.suqi8.coui.kmp:coui-ui:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-preference:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-icons:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-blur:2.3.0")
}

aboutLibraries {
    export {
        prettyPrint = true
        excludeFields = listOf("generated")
        outputFile = file("src/main/res/raw/aboutlibraries.json")
    }
}

// Keep the installable FOSS APKs on the same revision, including local debug builds.
// Both variants use src/main. Keep feature code and resources there.
tasks.configureEach {
    if (name == "assembleFossDebug") {
        dependsOn("assembleFossRelease")
    }
}

val releaseDir = rootProject.file("../release")

tasks.register<Copy>("collectReleaseArtifacts") {
    description = "Collects release APKs and AABs into a single directory."

    dependsOn(
        "assembleFossDebug",
        "assembleFossRelease",
        "bundlePlayRelease"
    )

    into(releaseDir)

    from(layout.buildDirectory.dir("outputs/apk/foss/release")) {
        include("*.apk")
        rename(
            ".*\\.apk",
            "LibrePods-FOSS-v${appVersionName}-${appVersionCode}-release.apk"
        )
    }

    from(layout.buildDirectory.dir("outputs/apk/foss/debug")) {
        include("*.apk")
        rename(
            ".*\\.apk",
            "LibrePods-FOSS-v${appVersionName}-${appVersionCode}-debug.apk"
        )
    }

    from(layout.buildDirectory.dir("outputs/bundle/playRelease")) {
        include("*.aab")
    }
}

val hqCellularModuleDir = rootProject.file("../magisk/hq-cellular-audio")
tasks.register<Zip>("packageHqCellularAudioModule") {
    description = "Builds the experimental KernelSU/Magisk privileged-audio module ZIP."
    dependsOn("assembleFossDebug")
    archiveFileName.set("librepods-hq-cellular-audio-${appVersionName}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("outputs/hq-cellular-module"))

    from(hqCellularModuleDir) {
        include("module.prop", "customize.sh", "system/**")
    }
    from(layout.buildDirectory.file("outputs/apk/foss/debug/app-foss-debug.apk")) {
        rename { "LibrePods.apk" }
    }
}
