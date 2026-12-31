plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kaur.museclipador"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kaur.museclipador"
        minSdk = 24
        targetSdk = 34
        versionCode = 12
        versionName = "1.9.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        aidl = true
    }
    sourceSets {
        getByName("main") {
            // Servidor de ativação compartilhado com o build do server.dex.
            java.srcDirs("src/main/java", "../server")
        }
    }
}

dependencies {
    // Ativação via Shizuku (opcional em tempo de execução).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
