import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.parcelize)
}

// version.txt is the single source of truth for the app version. release-please
// updates it when a release PR is merged; see docs/RELEASING.md.
val appVersionName = rootProject.file("version.txt").readText().trim()
val stableVersionMatch = requireNotNull(
    Regex("""^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$""").matchEntire(appVersionName)
) {
    "version.txt must contain a stable SemVer version (MAJOR.MINOR.PATCH), but was '$appVersionName'"
}
val (majorVersion, minorVersion, patchVersion) = stableVersionMatch.destructured
require(
    majorVersion.toInt() <= 2000 && minorVersion.toInt() <= 999 && patchVersion.toInt() <= 999
) {
    "version.txt version '$appVersionName' is outside the supported versionCode range " +
        "(major <= 2000, minor <= 999, patch <= 999)"
}
// Android versionCode must increase for every release. Encoding the SemVer
// components keeps it deterministic and monotonic (1.0.0 -> 1_000_000,
// 1.0.1 -> 1_000_001, 1.1.0 -> 1_001_000). The previous hard-coded code was 1.
val appVersionCode = majorVersion.toInt() * 1_000_000 +
    minorVersion.toInt() * 1_000 + patchVersion.toInt()

// Release signing is configured outside version control, either through
// keystore.properties (local builds) or RELEASE_* environment variables (CI).
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

// Use exactly one signing source. When keystore.properties exists, never mix
// in individual values from the environment.
val useKeystoreProperties = keystorePropertiesFile.exists()
fun releaseSigningValue(propertyKey: String, envKey: String): String? =
    if (useKeystoreProperties) {
        keystoreProperties.getProperty(propertyKey)?.takeIf { it.isNotBlank() }
    } else {
        System.getenv(envKey)?.takeIf { it.isNotBlank() }
    }

val releaseStoreFile = releaseSigningValue("storeFile", "RELEASE_KEYSTORE_FILE")
val releaseStorePassword = releaseSigningValue("storePassword", "RELEASE_KEYSTORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("keyAlias", "RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("keyPassword", "RELEASE_KEY_PASSWORD")
val releaseSigningValues = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
)
require(releaseSigningValues.all { it != null } || releaseSigningValues.all { it == null }) {
    "Incomplete release signing configuration. " +
        "When keystore.properties exists it is the only signing source and must define storeFile, " +
        "storePassword, keyAlias and keyPassword; otherwise all of RELEASE_KEYSTORE_FILE, " +
        "RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS and RELEASE_KEY_PASSWORD must be set in the environment."
}
val releaseSigningConfigured = releaseSigningValues.all { it != null }

android {
    namespace = "dev.weixiao.wxfilemanager"
    // androidx.core 1.20.0 requires compileSdk >= 37; use the latest 37.x
    // minor platform (37.2). targetSdk intentionally stays at 36.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "dev.weixiao.wxfilemanager"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildFeatures {
        viewBinding = true
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = rootProject.file(requireNotNull(releaseStoreFile))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Without signing configuration, assembleRelease still produces an
            // unsigned APK for local inspection. CI refuses to publish unsigned
            // builds.
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        jniLibs {
            pickFirsts += listOf("libvlc.so", "libvlcjni.so", "libc++_shared.so")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

// The lint tool and annotation processors resolve their own copies of these
// libraries; the app runtime constraints and the buildscript overrides don't
// cover those configurations.
configurations.configureEach {
    resolutionStrategy.force(
        "org.bouncycastle:bcprov-jdk18on:1.87",
        "org.bouncycastle:bcpkix-jdk18on:1.87",
        "com.google.guava:guava:33.8.0-jre",
        "commons-io:commons-io:2.22.0",
        "org.apache.commons:commons-lang3:3.22.0",
        "org.apache.httpcomponents:httpclient:4.5.14"
    )
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    
    // SMB
    implementation(libs.smbj)
    implementation(libs.dcerpc)
    implementation(libs.gson)
    // smbj / dcerpc 的传递依赖版本较旧，显式约束到已修复版本。
    constraints {
        implementation("org.bouncycastle:bcprov-jdk18on:1.87")
        implementation("com.google.guava:guava:33.8.0-jre")
        implementation("commons-io:commons-io:2.22.0")
        implementation("org.apache.commons:commons-lang3:3.22.0")
    }
    
    // Image Loading
    implementation(libs.glide)
    annotationProcessor(libs.glide.compiler)
    
    // Video Playback
    implementation(libs.libvlc.all)
    
    // FFmpeg thumbnail (supports Hi10P, 10-bit formats)
    implementation(libs.ffmpegretriever.core)
    implementation(libs.ffmpegretriever.native)
    
    // Coroutines
    implementation(libs.coroutines.android)
    
    // Lifecycle
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    
    // Navigation
    implementation(libs.navigation.fragment.ktx)
    implementation(libs.navigation.ui.ktx)
    
    // UI
    implementation(libs.recyclerview)
    implementation(libs.swiperefreshlayout)

    // Charset Detection
    implementation(libs.juniversalchardet)

    // Encrypted Storage
    implementation(libs.androidx.security.crypto)

    // Parcelize: AGP 9 内置 Kotlin 不会自动连接 parcelize Gradle 插件的 compiler classpath，
    // 因此需要手动注入 compiler plugin jar，并把 runtime 注解 jar 作为 compileOnly 依赖。
    "kotlinCompilerPluginClasspath"(libs.kotlin.parcelize.compiler)
    compileOnly(libs.kotlin.parcelize.runtime)

    // Syntax Highlighting
    implementation(libs.prism4j) {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }
    annotationProcessor(libs.prism4j.bundler) {
        exclude(group = "org.jetbrains", module = "annotations-java5")
    }

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
