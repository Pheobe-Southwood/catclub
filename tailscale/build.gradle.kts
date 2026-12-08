plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
}

android {
    namespace = "com.catclub.tailscale"

    buildFeatures {
        aidl = true
    }

    defaultConfig {
        externalNativeBuild {
            cmake {
                arguments("-DCATTS_GO_JNILIBS:STRING=${file("build/go-jniLibs").absolutePath}")
                arguments("-DCATTS_GO_HEADERS:STRING=${file("build/go-headers").absolutePath}")
            }
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs(file("build/go-jniLibs"))
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
}
