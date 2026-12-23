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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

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

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
}
