import java.util.Properties

// One signing key for EVERY build (debug + release) so any APK can update any other.
// The keystore and keystore.properties live in the project root and are NOT committed (see .gitignore).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    id("com.google.devtools.ksp")
}

android {
    namespace = "devs.org.ultrafocus"
    compileSdk = 35

    signingConfigs {
        create("ultrafocus") {
            val storePath = keystoreProps.getProperty("storeFile")
                ?: throw GradleException(
                    "keystore.properties is missing. Put ultrafocus.jks and keystore.properties " +
                        "in the project root (next to settings.gradle.kts). " +
                        "Do NOT sign with another key or updates will fail to install."
                )
            storeFile = rootProject.file(storePath)
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }

    defaultConfig {
        applicationId = "devs.org.ultrafocus"
        minSdk = 26
        targetSdk = 35
        // Always goes up, so a newer build is never refused as a "downgrade"
        // (INSTALL_FAILED_VERSION_DOWNGRADE). CI passes the commit time in minutes so the Debug
        // and Release builds of ONE run share the same versionCode and can replace each other.
        // Without it (local builds) we use minutes since epoch.
        versionCode = (project.findProperty("versionCodeOverride") as String?)?.toIntOrNull()
            ?: (System.currentTimeMillis() / 60_000L).toInt()
        versionName = "1.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("ultrafocus")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            signingConfig = signingConfigs.getByName("ultrafocus")
            isMinifyEnabled = false
            isShrinkResources = false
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
    kotlinOptions {
        jvmTarget = "11"

    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.swiperefreshlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    //room db
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    //glide
    implementation(libs.glide)

    //coroutine
    implementation(libs.kotlinx.coroutines.android)

    // CameraX
implementation("androidx.camera:camera-camera2:1.3.4")
implementation("androidx.camera:camera-lifecycle:1.3.4")

// ML Kit face detection
implementation("com.google.mlkit:face-detection:16.1.7")
}
