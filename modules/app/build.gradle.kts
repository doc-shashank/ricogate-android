import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(propKey: String, envKey: String): String? =
    keystoreProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStorePath = signingProp("storeFile", "RICOGATE_KEYSTORE_PATH")
val releaseStoreFile = releaseStorePath?.let { rootProject.file(it) }?.takeIf { it.isFile }
val releaseStorePassword = signingProp("storePassword", "RICOGATE_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProp("keyAlias", "RICOGATE_KEY_ALIAS")
val releaseKeyPassword = signingProp("keyPassword", "RICOGATE_KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFile != null &&
    !releaseStorePassword.isNullOrEmpty() &&
    !releaseKeyAlias.isNullOrEmpty() &&
    !releaseKeyPassword.isNullOrEmpty()

val requestedAbis = (findProperty("ricogate.abis") as String?)
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
    .orEmpty()

android {
    namespace = "com.ricogate.mcp"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ricogate.mcp"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.0.33"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (requestedAbis.isNotEmpty()) {
            ndk {
                abiFilters += requestedAbis
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ALLOW_DIRECT_STORAGE", "false")
            buildConfigField("boolean", "ALLOW_BUNDLED_CLOUDFLARED", "false")
        }
        create("direct") {
            dimension = "distribution"
            applicationIdSuffix = ".direct"
            buildConfigField("boolean", "ALLOW_DIRECT_STORAGE", "true")
            buildConfigField("boolean", "ALLOW_BUNDLED_CLOUDFLARED", "true")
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
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isDebuggable = true
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add(
                rootProject.layout.projectDirectory.dir("artifacts/native/jniLibs").asFile.relativeTo(projectDir).path
            )
        }
        getByName("direct") {
            jniLibs.directories.add(
                rootProject.layout.projectDirectory.dir("artifacts/native/directJniLibs").asFile.relativeTo(projectDir).path
            )
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/NOTICE.md",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/io.netty.versions.properties",
                "META-INF/*.kotlin_module",
                "org/fusesource/jansi/internal/native/**"
            )
        }
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Per-flavor native library packaging:
// - direct: extractNativeLibs=true (legacy packaging) so bundled libcloudflared.so is executable from nativeLibraryDir
// - play:   strictly non-legacy (extractNativeLibs=false, Play Store hard invariant)
androidComponents {
    onVariants(selector().withFlavor("distribution" to "direct")) { variant ->
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
    onVariants(selector().withFlavor("distribution" to "play")) { variant ->
        variant.packaging.jniLibs.useLegacyPackaging.set(false)
    }
}

// Mirror assembled APKs and AABs into root artifacts/packages/ so deliverables live
// separately from ephemeral build/ intermediates and survive `gradlew clean`.
val packagesOutputDir = rootProject.layout.projectDirectory.dir("artifacts/packages").asFile
val appVersionName = android.defaultConfig.versionName ?: "0.0.0"
val appVersionCode = android.defaultConfig.versionCode ?: 1

afterEvaluate {
    val variantSpecs = listOf(
        Triple("PlayDebug", "play", "debug"),
        Triple("PlayRelease", "play", "release"),
        Triple("DirectDebug", "direct", "debug"),
        Triple("DirectRelease", "direct", "release")
    )
    for ((capName, fl, buildType) in variantSpecs) {
        tasks.matching { it.name == "assemble$capName" }.configureEach {
            doLast {
                val apkDir = layout.buildDirectory.dir("outputs/apk/$fl/$buildType").get().asFile
                if (!apkDir.isDirectory) return@doLast
                val candidates = listOf(
                    apkDir.resolve("app-$fl-$buildType.apk"),
                    apkDir.resolve("app-$fl-$buildType-unsigned.apk")
                )
                val sourceApk = candidates.firstOrNull { it.isFile }
                    ?: apkDir.listFiles { f -> f.isFile && f.extension.equals("apk", ignoreCase = true) }?.firstOrNull()
                    ?: return@doLast
                val suffix = if (sourceApk.name.contains("unsigned", ignoreCase = true)) "$buildType-unsigned" else buildType
                val destName = "Ricogate-MCP-Android-v$appVersionName-c$appVersionCode-$fl-$suffix.apk"
                packagesOutputDir.mkdirs()
                sourceApk.copyTo(packagesOutputDir.resolve(destName), overwrite = true)
            }
        }
        tasks.matching { it.name == "bundle$capName" }.configureEach {
            doLast {
                val bundleDir = layout.buildDirectory.dir("outputs/bundle/${fl}${buildType.replaceFirstChar { it.uppercase() }}").get().asFile
                if (!bundleDir.isDirectory) return@doLast
                val sourceAab = bundleDir.listFiles { f -> f.isFile && f.extension.equals("aab", ignoreCase = true) }?.firstOrNull()
                    ?: return@doLast
                val destName = "Ricogate-MCP-Android-v$appVersionName-c$appVersionCode-$fl-$buildType.aab"
                packagesOutputDir.mkdirs()
                sourceAab.copyTo(packagesOutputDir.resolve(destName), overwrite = true)
            }
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.tink.android)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
}
