import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.exists()) {
        FileInputStream(propsFile).use { load(it) }
    }
}

fun readConfigProp(key: String, defaultValue: String = ""): String {
    val fromEnv = System.getenv(key)?.trim().orEmpty()
    if (fromEnv.isNotEmpty()) return fromEnv
    val fromLocal = localProps.getProperty(key)?.trim().orEmpty()
    return if (fromLocal.isNotEmpty()) fromLocal else defaultValue
}

fun escapeBuildConfig(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

val githubAutoFixToken = readConfigProp("GITHUB_AUTO_FIX_TOKEN", "")
val githubRepoSlug = readConfigProp("GITHUB_REPO_SLUG", "cidlallagosta/Car-Launcher")

android {
    namespace = "com.carlauncher.custom"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.carlauncher.custom"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        buildConfigField("String", "GITHUB_AUTO_FIX_TOKEN", "\"${escapeBuildConfig(githubAutoFixToken)}\"")
        buildConfigField("String", "GITHUB_REPO_SLUG", "\"${escapeBuildConfig(githubRepoSlug)}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
