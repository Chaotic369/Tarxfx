import java.net.HttpURLConnection
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}
// sherpa-onnx (on-device speech recognition for Local live mode). The AAR (~50 MB) is downloaded once at build time.
val sherpaVersion = "2.0.3"
val sherpaAar = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaVersion.aar").asFile
val fetchSherpa by tasks.registering {
    outputs.file(sherpaAar)
    onlyIf { !sherpaAar.exists() || sherpaAar.length() < 1_000_000 }
    doLast {
        sherpaAar.parentFile.mkdirs()
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"
        val tmp = File(sherpaAar.parentFile, sherpaAar.name + ".part")
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 30_000; c.readTimeout = 120_000; c.instanceFollowRedirects = true
        c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        check(tmp.length() > 1_000_000) { "sherpa-onnx download looks incomplete" }
        tmp.renameTo(sherpaAar)
    }
}
tasks.named("preBuild") { dependsOn(fetchSherpa) }

val verCode = (project.findProperty("verCode") as String?)?.toIntOrNull() ?: 1
val verName = (project.findProperty("verName") as String?) ?: "1.0.0"

android {
    signingConfigs {
        create("release") {
            val ks = file("dev-signing.jks")
            if (ks.exists()) {
                storeFile = ks
                // Prefer CI secrets / local properties; the old values stay as a fallback so existing builds keep working.
                // An unset GitHub secret arrives as "", so blanks count as missing.
                fun env(n: String) = System.getenv(n)?.takeIf { it.isNotBlank() }
                val ksPass = env("TARX_KS_PASS") ?: (project.findProperty("tarxKsPass") as String?)?.takeIf { it.isNotBlank() } ?: "selfpatch123"
                storePassword = ksPass
                keyAlias = env("TARX_KEY_ALIAS") ?: "selfpatch"
                keyPassword = env("TARX_KEY_PASS") ?: ksPass
            }
        }
    }

    namespace = "com.tarx.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.tarx.app"
        minSdk = 26
        targetSdk = 35
        versionCode = verCode
        versionName = verName
        ndk { abiFilters += ((project.findProperty("abi") as String?)?.split(",") ?: listOf("arm64-v8a")) }
    }
    flavorDimensions += "dist"
    productFlavors {
        create("play") { dimension = "dist"; applicationIdSuffix = ".play"; buildConfigField("boolean", "ALL_PACKAGES", "false") }
        create("personal") { dimension = "dist"; buildConfigField("boolean", "ALL_PACKAGES", "true") }
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    androidResources { noCompress += listOf("onnx", "task", "tflite", "bin") }
    packaging { resources { excludes += listOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "OSGI-INF/**", "plugin.properties", "about.html") } }
}
dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.room.runtime); implementation(libs.room.ktx); ksp(libs.room.compiler)
    implementation(libs.datastore)
    implementation(libs.coroutines)
    implementation(libs.serialization)
    implementation(libs.okhttp)
    implementation(libs.porcupine)
    implementation(libs.tflite)
    implementation(libs.mlkit.text)
    implementation(libs.mediapipe.genai)
    implementation(files(sherpaAar))
    implementation(libs.jgit)
}
