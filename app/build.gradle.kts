import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// GPU backends are opt-in. Vulkan uses the host Vulkan SDK for shader tools
// and the Android NDK sysroot for target headers/libraries (configured in CMake).
val openClLoaderFile = file("src/main/jniLibs/arm64-v8a/libOpenCL.so")
val jericaGpuBackend = providers.gradleProperty("jericaGpuBackend").orElse("CPU").get().uppercase()
val vulkanSdk = providers.environmentVariable("VULKAN_SDK").orNull?.let { file(it) }
if (jericaGpuBackend !in setOf("CPU", "OPENCL", "VULKAN")) {
    throw GradleException("Unsupported jericaGpuBackend=$jericaGpuBackend. Use CPU, OPENCL, or VULKAN.")
}
if (jericaGpuBackend == "OPENCL" && !openClLoaderFile.isFile) {
    throw GradleException(
        "OPENCL backend requested, but libOpenCL.so is missing. Run scripts/prepare-opencl-android.ps1 first."
    )
}
if (jericaGpuBackend == "VULKAN") {
    if (vulkanSdk == null || !vulkanSdk.isDirectory) {
        throw GradleException("VULKAN backend requested, but VULKAN_SDK is not set to an installed Vulkan SDK.")
    }
    if (!vulkanSdk.resolve("Bin/glslc.exe").isFile) {
        throw GradleException("VULKAN backend requested, but ${vulkanSdk.resolve("Bin/glslc.exe")} is missing.")
    }
    if (!vulkanSdk.resolve("Lib/cmake/SPIRV-Headers/SPIRV-HeadersConfig.cmake").isFile) {
        throw GradleException("VULKAN backend requested, but SPIRV-Headers CMake package is missing from VULKAN_SDK.")
    }
}
val vulkanSdkPath = vulkanSdk?.absolutePath?.replace('\\', '/')

android {
    namespace = "com.jerica.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jerica.agent"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            // arm64-v8a covers modern phones; x86_64 is kept so the app can be
            // exercised on the Android emulator during development.
            abiFilters += if (jericaGpuBackend == "CPU") listOf("arm64-v8a", "x86_64") else listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DANDROID_STL=c++_static",
                    "-DJERICA_GPU_BACKEND=$jericaGpuBackend",
                ) + if (jericaGpuBackend == "VULKAN") listOf(
                    "-DVulkan_GLSLC_EXECUTABLE=$vulkanSdkPath/Bin/glslc.exe",
                    "-DSPIRV-Headers_DIR=$vulkanSdkPath/Lib/cmake/SPIRV-Headers",
                ) else emptyList()
                cppFlags += listOf("-O3")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // Native JNI callbacks are looked up by name, so keep shrinking off
            // for the reference build.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.00"))
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
