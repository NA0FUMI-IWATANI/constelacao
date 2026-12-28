plugins {
    id("com.android.application")
}

android {
    namespace = "zone.best.constelacao"
    compileSdk = 36

    defaultConfig {
        applicationId = "zone.best.constelacao"
        minSdk = 26
        targetSdk = 35
        versionCode = 19
        versionName = "0.8.0-teste"
        ndk { abiFilters += "arm64-v8a" }
    }


    buildTypes {
        release {
            // Assine com a sua chave para distribuir; debug usa a chave padrão do Android.
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // Binários nativos executáveis (lib*.so) precisam ser extraídos
        // para o nativeLibraryDir para poderem ser executados.
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    // ONNX Runtime (voz falada offline): jar extraído do AAR oficial
    // pinado pelo build.sh; o .so arm64 vai em jniLibs.
    implementation(files("libs/onnxruntime.jar"))
}
