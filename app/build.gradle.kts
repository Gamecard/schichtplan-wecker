import java.io.File
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.GradleException
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
}

interface ExecOpsProvider {
    @get:Inject
    val execOps: ExecOperations
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile && keystorePropsFile.canRead()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

fun resolveCargoEnv(): Map<String, String> {
    val env = mutableMapOf<String, String>()
    val proCargo = File("/home/pro/.cargo")
    val proRustup = File("/home/pro/.rustup")
    if (System.getenv("CARGO_HOME").isNullOrBlank() && proCargo.isDirectory) {
        env["CARGO_HOME"] = proCargo.absolutePath
    }
    if (System.getenv("RUSTUP_HOME").isNullOrBlank() && proRustup.isDirectory) {
        env["RUSTUP_HOME"] = proRustup.absolutePath
    }
    return env
}

fun resolveSdkDir(repoRoot: File): File {
    val localPropsFile = repoRoot.resolve("local.properties")
    if (localPropsFile.isFile) {
        val props = Properties().apply { localPropsFile.inputStream().use { load(it) } }
        props.getProperty("sdk.dir")?.let(::File)?.takeIf { it.isDirectory }?.let { return it }
    }
    listOf("ANDROID_HOME", "ANDROID_SDK_ROOT").forEach { envVar ->
        System.getenv(envVar)?.let(::File)?.takeIf { it.isDirectory }?.let { return it }
    }
    throw GradleException("Android SDK nicht gefunden (weder in local.properties noch ANDROID_HOME/ANDROID_SDK_ROOT).")
}

// EINE fest gepinnte NDK-Version für Rust-Linker UND AGP (stripReleaseDebugSymbols).
// Ohne genau diese Version kann AGP die .so-Dateien nicht strippen (CI v2.0.0: +1,6 MB APK)
// und Builds zwischen lokal und CI wären nicht reproduzierbar. Beim Ändern auch
// .github/workflows/build.yml (sdkmanager "ndk;…") anpassen.
val pinnedNdkVersion = "28.2.13676358"

fun ndkRevision(ndkRoot: File): String? {
    val props = ndkRoot.resolve("source.properties").takeIf { it.isFile } ?: return null
    return Properties().apply { props.inputStream().use { load(it) } }.getProperty("Pkg.Revision")?.trim()
}

fun resolveNdkPrebuiltBin(sdkDir: File, version: String): File {
    val candidates = listOfNotNull(
        sdkDir.resolve("ndk/$version"),
        System.getenv("ANDROID_NDK_HOME")?.let(::File),
        System.getenv("ANDROID_NDK_ROOT")?.let(::File)
    )
    val ndkRoot = candidates.firstOrNull { it.isDirectory && ndkRevision(it) == version }
        ?: throw GradleException(
            "Android NDK $version nicht gefunden (gesucht: ${candidates.joinToString()}). " +
                "Installieren mit: sdkmanager \"ndk;$version\""
        )

    val prebuiltRoot = ndkRoot.resolve("toolchains/llvm/prebuilt")
    val hostDir = prebuiltRoot.listFiles()?.firstOrNull { it.isDirectory }
        ?: throw GradleException("Kein LLVM-Prebuilt-Toolchain-Ordner in $prebuiltRoot gefunden.")
    return hostDir.resolve("bin")
}

val generatedUniffiDir = layout.buildDirectory.dir("generated/source/uniffi/kotlin")
val generatedRustJniDir = layout.buildDirectory.dir("generated/rustJniLibs/main")
val repoRootDir = rootProject.projectDir

val generateUniFFIBindings = tasks.register("generateUniFFIBindings") {
    val execOps = objects.newInstance<ExecOpsProvider>().execOps
    val rustDir = repoRootDir.resolve("rust-core")
    val outDirProvider = generatedUniffiDir
    inputs.dir(rustDir)
    inputs.file(repoRootDir.resolve("Cargo.toml"))
    inputs.file(repoRootDir.resolve("Cargo.lock"))
    outputs.dir(outDirProvider)

    doLast {
        val outDir = outDirProvider.get().asFile
        outDir.deleteRecursively()
        outDir.mkdirs()

        val cargoEnv = resolveCargoEnv()
        execOps.exec {
            workingDir = repoRootDir
            environment(cargoEnv)
            commandLine("cargo", "build", "-p", "schichtplan-core", "--lib")
        }

        val hostLibName = when {
            System.getProperty("os.name").lowercase().contains("mac") -> "libschichtplan_core.dylib"
            System.getProperty("os.name").lowercase().contains("win") -> "schichtplan_core.dll"
            else -> "libschichtplan_core.so"
        }
        val hostLib = repoRootDir.resolve("target/debug/$hostLibName")
        if (!hostLib.isFile) {
            throw GradleException("Host-Bibliothek für UniFFI nicht gefunden: $hostLib")
        }

        execOps.exec {
            workingDir = repoRootDir
            environment(cargoEnv)
            commandLine(
                "cargo", "run", "-p", "schichtplan-core",
                "--features", "cli", "--bin", "uniffi-bindgen", "--",
                "generate",
                "--library", hostLib.absolutePath,
                "--language", "kotlin",
                "--no-format",
                "--out-dir", outDir.absolutePath
            )
        }
    }
}

android {
    signingConfigs {
        if (keystorePropsFile.isFile && keystorePropsFile.canRead()) {
            create("release") {
                val storeFileProp = keystoreProps.getProperty("storeFile", "release.jks")
                storeFile = rootProject.file(storeFileProp)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias", "release")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }
    namespace = "de.schichtwecker.app"
    ndkVersion = pinnedNdkVersion
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "de.schichtwecker.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 204
        versionName = "2.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Zwei Vertriebsvarianten mit identischer applicationId & Signatur:
    // - `github` (Standard für APK-Builds): direkter In-App-Updater über GitHub Releases (INTERNET + REQUEST_INSTALL_PACKAGES).
    // - `play` (für Google-Play-AAB): komplett offline ohne Self-Updater & ohne INTERNET (100 % Play-Richtlinien-konform).
    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            isDefault = true
        }
        create("play") {
            dimension = "distribution"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        viewBinding = true
    }

    // JNA bringt libjnidispatch.so auch für längst tote ABIs mit, für die das NDK kein
    // llvm-strip mehr hat („Unable to strip …“). Sie landen wegen abiFilters ohnehin nicht
    // in der APK – ausschließen hält das Build-Log sauber, damit echte Strip-Fehler auffallen.
    packaging {
        jniLibs.excludes += "lib/mips/**"
        jniLibs.excludes += "lib/mips64/**"
        jniLibs.excludes += "lib/armeabi/**"
    }

    sourceSets {
        getByName("main") {
            kotlin.directories.add(generatedUniffiDir.get().asFile.absolutePath)
            jniLibs.directories.add(generatedRustJniDir.get().asFile.absolutePath)
        }
    }

    testOptions {
        unitTests.all {
            it.systemProperty("jna.library.path", rootProject.file("target/debug").absolutePath)
        }
    }
}

val buildRustAndroidJniLibs = tasks.register("buildRustAndroidJniLibs") {
    val execOps = objects.newInstance<ExecOpsProvider>().execOps
    val rustDir = repoRootDir.resolve("rust-core")
    val outDirProvider = generatedRustJniDir
    val api = 26
    inputs.dir(rustDir)
    inputs.file(repoRootDir.resolve("Cargo.toml"))
    inputs.file(repoRootDir.resolve("Cargo.lock"))
    val ndkVer = pinnedNdkVersion
    inputs.property("minApiLevel", api)
    inputs.property("ndkVersion", ndkVer)
    outputs.dir(outDirProvider)

    doLast {
        val llvmBin = resolveNdkPrebuiltBin(resolveSdkDir(repoRootDir), ndkVer)
        val arBin = llvmBin.resolve("llvm-ar")
        val outRoot = outDirProvider.get().asFile
        outRoot.deleteRecursively()

        val targets = listOf(
            Triple("arm64-v8a", "aarch64-linux-android", "aarch64-linux-android${api}-clang"),
            Triple("x86_64", "x86_64-linux-android", "x86_64-linux-android${api}-clang")
        )

        val baseEnv = resolveCargoEnv()
        for ((abi, rustTarget, clangName) in targets) {
            val clangBin = llvmBin.resolve(clangName)
            if (!clangBin.isFile) {
                throw GradleException("NDK-Clang für API $api nicht gefunden: $clangBin")
            }
            val envTargetUpper = rustTarget.uppercase().replace('-', '_')
            execOps.exec {
                workingDir = repoRootDir
                environment(baseEnv)
                environment("CARGO_TARGET_${envTargetUpper}_LINKER", clangBin.absolutePath)
                environment("CC_${rustTarget.replace('-', '_')}", clangBin.absolutePath)
                environment("AR_${rustTarget.replace('-', '_')}", arBin.absolutePath)
                environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
                commandLine("cargo", "build", "-p", "schichtplan-core", "--lib", "--release", "--target", rustTarget)
            }

            val builtSo = repoRootDir.resolve("target/$rustTarget/release/libschichtplan_core.so")
            if (!builtSo.isFile) {
                throw GradleException("Gebaute Android-Bibliothek fehlt: $builtSo")
            }
            val abiDir = outRoot.resolve(abi).apply { mkdirs() }
            builtSo.copyTo(abiDir.resolve("libschichtplan_core.so"), overwrite = true)
        }
    }
}

tasks.named("preBuild") {
    dependsOn(generateUniFFIBindings)
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
        dependsOn(buildRustAndroidJniLibs)
    }
    if (name.startsWith("test") && name.endsWith("UnitTest")) {
        dependsOn(generateUniFFIBindings)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.kotlinx.coroutines.android)
    implementation("${libs.jna.aar.get()}@aar")

    testImplementation(libs.junit)
    testImplementation(libs.jna.aar)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
