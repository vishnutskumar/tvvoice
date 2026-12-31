plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
}

layout.buildDirectory.set(file("../build/android"))

val targetMinSdk = providers.gradleProperty("targetMinSdk").orNull?.toIntOrNull() ?: 30
val targetAbis = providers.gradleProperty("targetAbis").orNull
    ?.split(Regex("[\\s,]+"))
    ?.filter { it.isNotBlank() }
    .orEmpty()
val appVersionName = providers.gradleProperty("appVersionName").orNull?.takeIf { it.isNotBlank() } ?: "0.2.0"
val appVersionCode = providers.gradleProperty("appVersionCode").orNull?.toIntOrNull() ?: 2
val keystorePath = providers.gradleProperty("keystorePath").orNull?.takeIf { it.isNotBlank() } ?: "local.p12"
val keystorePass = providers.gradleProperty("keystorePass").orNull ?: "android"
val keyAliasProp = providers.gradleProperty("keyAlias").orNull?.takeIf { it.isNotBlank() } ?: "local"

android {
    namespace = "local.tvvoice"
    compileSdk = 37

    defaultConfig {
        applicationId = "local.tvvoice"
        minSdk = targetMinSdk
        targetSdk = 30
        versionCode = appVersionCode
        versionName = appVersionName

        if (targetAbis.isNotEmpty()) {
            ndk {
                abiFilters.addAll(targetAbis)
            }
        }
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            kotlin.directories.add(".")
            res.directories.add("res")
            assets.directories.add("assets")
            jniLibs.directories.add("lib")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        create("tvvoiceRelease") {
            storeFile = file(keystorePath)
            storePassword = keystorePass
            keyAlias = keyAliasProp
            keyPassword = keystorePass
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), file("proguard-rules.pro"))
            signingConfig = signingConfigs.getByName("tvvoiceRelease")
        }
        getByName("debug") {
            isMinifyEnabled = false
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
        jniLibs {
            pickFirsts += setOf(
                "lib/**/libjnidispatch.so",
                "lib/**/libvosk.so"
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions"
        )
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    exclude("*.gradle.kts")
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("com.composables:ui:0.2.0")
    implementation("com.composables:icons-lucide:1.0.0")
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
