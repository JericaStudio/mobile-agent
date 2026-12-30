param([Parameter(Mandatory = $true)][string]$NdkPath)
$ErrorActionPreference = "Stop"
$ndk = (Resolve-Path $NdkPath).Path
$prebuilt = Join-Path $ndk "toolchains/llvm/prebuilt/windows-x86_64"
$sysroot = Join-Path $prebuilt "sysroot"
$toolchain = Join-Path $ndk "build/cmake/android.toolchain.cmake"
$deps = Join-Path $PSScriptRoot "../.native-deps"
$headers = Join-Path $deps "OpenCL-Headers"
$loader = Join-Path $deps "OpenCL-ICD-Loader"
New-Item -ItemType Directory -Force -Path $deps | Out-Null
if (-not (Test-Path (Join-Path $headers ".git"))) { if (Test-Path $headers) { Remove-Item -Recurse -Force $headers }; git clone --depth 1 https://github.com/KhronosGroup/OpenCL-Headers.git $headers }
if (-not (Test-Path (Join-Path $loader ".git"))) { if (Test-Path $loader) { Remove-Item -Recurse -Force $loader }; git clone --depth 1 https://github.com/KhronosGroup/OpenCL-ICD-Loader.git $loader }
$includeDir = Join-Path $sysroot "usr/include"
$libDir = Join-Path $sysroot "usr/lib/aarch64-linux-android"
New-Item -ItemType Directory -Force -Path $includeDir, $libDir | Out-Null
Copy-Item -Recurse -Force (Join-Path $headers "CL") $includeDir
$build = Join-Path $loader "build-android-arm64"
cmake -S $loader -B $build -G Ninja "-DCMAKE_BUILD_TYPE=Release" "-DCMAKE_TOOLCHAIN_FILE=$toolchain" "-DOPENCL_ICD_LOADER_HEADERS_DIR=$includeDir" "-DANDROID_ABI=arm64-v8a" "-DANDROID_PLATFORM=android-28" "-DANDROID_STL=c++_static" "-DOPENCL_ICD_LOADER_BUILD_SHARED_LIBS=ON" "-DENABLE_OPENCL_LAYERS=OFF" "-DENABLE_OPENCL_LAYERINFO=OFF" "-DOPENCL_ICD_LOADER_BUILD_TESTING=OFF"
cmake --build $build --config Release --parallel
$builtLoader = Join-Path $build "libOpenCL.so"
if (-not (Test-Path $builtLoader)) { throw "OpenCL ICD loader output not found: $builtLoader" }
Copy-Item -Force $builtLoader (Join-Path $libDir "libOpenCL.so")
$appLibDir = Join-Path $PSScriptRoot "../app/src/main/jniLibs/arm64-v8a"
New-Item -ItemType Directory -Force -Path $appLibDir | Out-Null
Copy-Item -Force $builtLoader (Join-Path $appLibDir "libOpenCL.so")
Write-Host "OpenCL headers and arm64 ICD loader prepared for linking and APK packaging."
Write-Host "Next: .\gradlew.bat :app:assembleDebug -PjericaGpuBackend=OPENCL"
Write-Host "The packaged Khronos loader still requires the phone's Qualcomm vendor ICD/driver; no proprietary driver is bundled."