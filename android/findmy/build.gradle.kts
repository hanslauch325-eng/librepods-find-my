import java.io.File
import org.gradle.api.tasks.PathSensitivity

/*
    Find My bridge: Apple's Escrow/CloudKit export as a Python module (Chaquopy).

    Structure adapted from OpenTagViewer, which already runs this stack on Android.
    Two intentional deviations:

    * Chaquopy 17.2.0 instead of 16.1.0 — 16.x references `org.gradle.util.VersionNumber`,
      which was removed in Gradle 9.
    * Python 3.11 instead of 3.12 — 3.12 is not installed locally, and Chaquopy 17 requires
      `buildPython` to match the app Python version exactly. Wheel availability is also
      decisive: Chaquopy publishes PyYAML Android wheels for cp310-cp313
      (cp312/313 arm64/x86_64 only), and virtually none for cp314. 3.11 is the
      only locally available interpreter with matching Android wheels.
      If a native dlopen error occurs during smoke testing on a 16 KB page-size device,
      switch to 3.13 (which requires installing Python 3.13 locally).
*/

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.chaquopy)
}

android {
    namespace = "me.kavishdevar.librepods.findmy"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 33

        // Chaquopy ships CPython for 64-bit ABIs only.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1+"
        }
    }

    defaultConfig {
        externalNativeBuild {
            cmake {
                // Unicorn only builds x86 emulation (CoreADI is x86_64 code).
                arguments += listOf("-DANDROID_STL=c++_shared")
                cppFlags += listOf("-fexceptions")
            }
        }
    }
}

/*
    FindMy >= 0.9 depends on `anisette`, which imports `unicorn` (a CPU emulator) for
    local Anisette. Chaquopy cannot build unicorn's native code for Android, so
    dependency resolution fails without a stand-in. We therefore build a pure-Python
    stub wheel from `stubs/unicorn/` — not a prebuilt .whl, because a binary artifact
    mimicking a well-known dependency is hard to audit.
*/
val unicornStubWheel = layout.buildDirectory.file(
    "generated/stub-wheels/unicorn-2.1.1-py3-none-any.whl"
)

fun resolvePythonExecutable(): String {
    providers.gradleProperty("pythonExecutable").orNull?.let { return it }

    // Chaquopy 17: buildPython must match the app version — 3.11 here.
    val candidates = listOf(
        File(System.getenv("LOCALAPPDATA") ?: "", "Programs/Python/Python311/python.exe"),
        File(System.getenv("USERPROFILE") ?: "", "AppData/Local/Programs/Python/Python311/python.exe"),
    )
    candidates.firstOrNull { it.isFile && it.canExecute() }?.let { return it.absolutePath }

    val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val names = if (isWindows) listOf("python.exe", "python3.exe") else listOf("python3", "python")
    val pathDirs = (System.getenv("PATH") ?: "").split(File.pathSeparator).filter { it.isNotBlank() }
    for (name in names) {
        for (dir in pathDirs) {
            val candidate = File(dir, name)
            if (!candidate.isFile || !candidate.canExecute()) continue
            if (candidate.length() == 0L) continue
            if (candidate.absolutePath.contains("WindowsApps", ignoreCase = true)) continue
            return candidate.absolutePath
        }
    }

    throw GradleException(
        "Python 3.11 not found. Install Python 3.11 or pass " +
            "-PpythonExecutable=/path/to/python."
    )
}

val generateUnicornStubWheel = tasks.register<Exec>("generateUnicornStubWheel") {
    group = "build"
    description = "Builds the pure-Python stub wheel for unicorn (Chaquopy placeholder)."

    val script = layout.projectDirectory.file("scripts/build_unicorn_stub_wheel.py")

    inputs.dir(layout.projectDirectory.dir("stubs/unicorn"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(script).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(unicornStubWheel)
    outputs.cacheIf { true }

    commandLine(
        resolvePythonExecutable(),
        script.asFile.absolutePath,
        unicornStubWheel.get().asFile.absolutePath
    )
}

// Chaquopy installs from the wheel path, so it must exist before pip runs.
tasks.matching { it.name.contains("PythonRequirements") || it.name.contains("PythonReqs") }
    .configureEach { dependsOn(generateUnicornStubWheel) }

chaquopy {
    defaultConfig {
        version = "3.11"
        buildPython(resolvePythonExecutable())

        pip {
            install(unicornStubWheel.get().asFile.absolutePath)

            // Fork with the iCloud Keychain export; pinned commit, not a branch tip.
            install(
                "git+https://github.com/parawanderer/FindMy.py@37d5ca0b4ab0143e53ca158d61cf6d5e18bd6ba8"
            )
            install("NSKeyedUnArchiver==1.5")

            // Only 6.0.3 is available as an Android wheel in the Chaquopy repo (API-compatible
            // with OpenTagViewer's 6.0.2).
            install("pyyaml==6.0.3")

            // `bleak` requires `dbus-fast>=1.83.0; sys_platform == "linux"`, and Android
            // reports itself as Linux. The Chaquopy repo only carries wheels up to 1.17.0;
            // on Android bleak uses the Android backend without D-Bus. The local pure-Python
            // source stub only satisfies dependency resolution.
            install("libs/dbus-fast")
        }
    }

    sourceSets {
        getByName("main") {
            // Only the export package, not the desktop wizard.
            srcDir("src/main/python")
        }
    }
}
