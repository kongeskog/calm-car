import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.protobuf")
}

// Nothing secret is built in: the client ID, client secret and command key reach the phone through
// tools/tesla.py provision or the app's settings, and are stored encrypted there. Only the region is read
// here, from the gitignored local.properties.
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun key(name: String): String = local.getProperty(name)?.trim().orEmpty()

val apiBase = when (key("tesla.region").lowercase()) {
    "eu" -> "https://fleet-api.prd.eu.vn.cloud.tesla.com"
    else -> "https://fleet-api.prd.na.vn.cloud.tesla.com"
}

android {
    namespace = "com.kongeskog.car"
    compileSdk = 35
    buildToolsVersion = "34.0.0"
    defaultConfig {
        applicationId = "com.kongeskog.car"
        minSdk = 31
        targetSdk = 31 // the Kompakt runs Android 12
        versionCode = 10
        versionName = "1.5.2"
        buildConfigField("String", "API_BASE", "\"$apiBase\"")
    }
    // The release key stays out of the repository: its location and passwords come from keystore.properties
    // (see keystore.properties.example). Without that file, builds are signed with the debug key.
    val keystore = Properties().apply {
        rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
    signingConfigs {
        create("local") {
            if (keystore.isEmpty) {
                initWith(getByName("debug"))
            } else {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        // Same key as release, so either build installs over the other.
        debug { signingConfig = signingConfigs.getByName("local") }
        release {
            // R8 matters here: unminified Compose is noticeably slow on this hardware.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("local")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint { disable += "ExpiredTargetSdkVersion" }
}

// Tesla's .proto files in src/main/proto are compiled as they are; tools/update-protos.sh refreshes them.
protobuf {
    protoc { artifact = "com.google.protobuf:protoc:3.25.5" }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins { create("java") { option("lite") } }
        }
    }
}

dependencies {
    implementation("com.mudita:MMD:1.0.2")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material:material-icons-extended:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.protobuf:protobuf-javalite:3.25.5")

    testImplementation("junit:junit:4.13.2")
    // android.jar only has throwing stubs of org.json, so the parsers need the real one on the JVM.
    testImplementation("org.json:json:20240303")
}
