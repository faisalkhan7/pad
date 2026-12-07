plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fr.padview"
    compileSdk = 34

    defaultConfig {
        applicationId = "fr.padview"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // Clé fixe incluse dans le dépôt : chaque nouvelle version s'installe
    // par-dessus l'ancienne sans devoir désinstaller.
    signingConfigs {
        create("padview") {
            storeFile = file("padview.keystore")
            storePassword = "padview"
            keyAlias = "padview"
            keyPassword = "padview"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("padview")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("padview")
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

// Aucune dépendance externe : pas de pub, pas d'analytics, pas de réseau.
dependencies {}
