import java.util.Properties
import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreConfigFile = listOf(
    rootProject.file("keystore.properties"),
    rootProject.file("signing/keystore.properties")
).firstOrNull { it.isFile }

val keystoreProps = Properties().apply {
    keystoreConfigFile?.inputStream()?.use { load(it) }
}

fun signingValue(envName: String, property: String): String? =
    System.getenv(envName)?.takeIf { it.isNotEmpty() }
        ?: keystoreProps.getProperty(property)?.takeIf { it.isNotEmpty() }

val legacySigningConfig = keystoreConfigFile == rootProject.file("signing/keystore.properties")
val releaseStorePath = signingValue("JMBROWSER_KEYSTORE_FILE", "storeFile")
    ?: if (legacySigningConfig) project.file("release.keystore").absolutePath else null
val releaseStorePassword = signingValue("JMBROWSER_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("JMBROWSER_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("JMBROWSER_KEY_PASSWORD", "keyPassword")
val signingValues = listOf(releaseStorePath, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
val hasReleaseSigning = signingValues.any { it != null }

if (hasReleaseSigning && signingValues.any { it == null }) {
    throw GradleException("Incomplete release signing configuration. Set all four signing properties or environment variables.")
}

val releaseStoreFile = releaseStorePath?.let { path ->
    val f = File(path)
    when {
        f.isAbsolute -> f
        System.getenv("JMBROWSER_KEYSTORE_FILE").isNullOrEmpty() && legacySigningConfig && project.file(path).isFile ->
            project.file(path)
        else -> rootProject.file(path)
    }
}

if (hasReleaseSigning && releaseStoreFile?.isFile != true) {
    throw GradleException("The configured release keystore file does not exist.")
}

android {
    namespace = "top.jman.jmbrowser"
    compileSdk = 36

    defaultConfig {
        applicationId = "top.jman.jmbrowser"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.2.4"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName(if (hasReleaseSigning) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = true
    }

    androidResources {
        // uBlock Origin assets must stay uncompressed-safe; keep default, but never compress .ja
        noCompress += listOf("ja", "wasm", "xpi")
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:!CVS:!thumbs.db:!picasa.ini:!*~"
    }
}

dependencies {
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
