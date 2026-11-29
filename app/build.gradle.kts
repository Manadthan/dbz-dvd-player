import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val versionProps = Properties().apply {
    val file = rootProject.file("version.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
val baseVersionName = versionProps.getProperty("VERSION_NAME", "0.1.0")
val resolvedVersionName = providers.gradleProperty("versionName").orElse(baseVersionName).get()
val resolvedVersionCode = providers.gradleProperty("versionCode").map { it.toInt() }.orElse(1).get()

val localLiblaserAar = file("libs/libvlc-release.aar")
val hasLiblaserAar = localLiblaserAar.isFile
val engineSuffix = if (hasLiblaserAar) "liblaser" else "eap"

base {
    archivesName.set("dbz-dvd-player-v$resolvedVersionName-$engineSuffix")
}

android {
    namespace = "io.github.manadthan.dbzdvd"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.manadthan.dbzdvd"
        minSdk = 23 // Compatible Samsung Galaxy Tab S3 (Android 9) & Retroid Pocket 6
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        buildConfigField("boolean", "HAS_LIBLASER_AAR", hasLiblaserAar.toString())

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    // Si libvlc-release.aar (compilé avec liblaser + libdvdcss/read/nav) est présent dans app/libs/,
    // il est utilisé automatiquement. Sinon, repli sur libVLC 4 EAP officiel (dev/CI/tests locaux).
    if (hasLiblaserAar) {
        implementation(files(localLiblaserAar))
    } else {
        implementation(libs.libvlc.all)
    }

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
