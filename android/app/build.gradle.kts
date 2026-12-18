plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.morphstage.app"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "io.github.morphstage.app"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0-stage0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jdk.get().toInt())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jdk.get().toInt())
    }

    buildFeatures {
        compose = true
    }

    sourceSets {
        getByName("main").assets.srcDir(
            layout.buildDirectory.dir("generated/morphstageRuntimeAssets").get().asFile
        )
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += listOf("**/libproot.so", "**/libproot-loader.so")
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core-runtime"))
    implementation(project(":ui-browser"))
    implementation(project(":core-automation"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

/**
 * Packages /linux-kernel, the built-in main stage and the rootfs manifest into generated APK
 * assets. Nothing is committed twice: the output lives under build/generated.
 */
val syncMorphstageRuntimeAssets by tasks.registering {
    group = "morphstage"
    description = "Sync kernel, default-stage and rootfs manifest into generated APK assets"
    val repoRoot = rootProject.projectDir.parentFile
    val outDir = layout.buildDirectory.dir("generated/morphstageRuntimeAssets/morphstage-runtime")
    val bundleScript = File(repoRoot, "scripts/bundle_kernel_assets.mjs")
    inputs.dir(File(repoRoot, "linux-kernel/src"))
    inputs.file(File(repoRoot, "linux-kernel/package.json"))
    inputs.dir(File(repoRoot, "plugins-builtin/default-stage"))
    inputs.file(File(repoRoot, "scripts/rootfs-manifest.json"))
    if (bundleScript.exists()) inputs.file(bundleScript)
    outputs.dir(outDir)
    doLast {
        val out = outDir.get().asFile
        if (out.exists()) out.deleteRecursively()
        out.mkdirs()
        if (bundleScript.exists()) {
            try {
                val process = ProcessBuilder("node", bundleScript.absolutePath, "--out", out.absolutePath)
                    .directory(repoRoot)
                    .redirectErrorStream(true)
                    .start()
                val log = process.inputStream.bufferedReader().readText()
                val exit = process.waitFor()
                if (exit != 0) {
                    logger.warn("bundle_kernel_assets.mjs failed ($exit); using raw TypeScript fallback: $log")
                }
            } catch (t: Throwable) {
                logger.warn("bundle_kernel_assets.mjs unavailable (${t.message}); using raw TypeScript fallback")
            }
        }
        if (!File(out, "kernel/index.js").exists() ||
            !File(out, "plugins-builtin/default-stage/index.html").exists()
        ) {
            // Clean any partial bundler output before writing the fallback tree.
            File(out, "kernel").deleteRecursively()
            File(out, "plugins-builtin").deleteRecursively()
            // Fallback when the bundler is absent: copy the raw TypeScript tree (Node 24 runs it directly).
            File(repoRoot, "linux-kernel/src").copyRecursively(File(out, "kernel/src"), overwrite = true)
            File(repoRoot, "linux-kernel/package.json").copyTo(File(out, "kernel/package.json"), overwrite = true)
            File(repoRoot, "plugins-builtin/default-stage").copyRecursively(
                File(out, "plugins-builtin/default-stage"), overwrite = true
            )
        }
        // Always pin the repository manifest into the generated asset tree.
        File(repoRoot, "scripts/rootfs-manifest.json").copyTo(
            File(out, "rootfs-manifest.json"), overwrite = true
        )
    }
}

tasks.named("preBuild") {
    dependsOn(syncMorphstageRuntimeAssets)
}
