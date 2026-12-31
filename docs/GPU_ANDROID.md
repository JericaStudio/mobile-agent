# Android GPU experiment (Adreno)

Jerica keeps CPU inference as the default. GPU offload is opt-in and is reported as active only when llama.cpp registers a GPU backend device.

## First attempt: Adreno OpenCL

The llama.cpp OpenCL backend is the most appropriate first experiment for Qualcomm Adreno. Upstream lists Adreno 750 and newer as verified; Adreno 740 is not on that verified list, so K70/Adreno 740 support remains experimental.

1. Check whether the phone exposes the Qualcomm OpenCL runtime:

   ```powershell
   adb shell "ls -l /vendor/lib64/libOpenCL.so /system/vendor/lib64/libOpenCL.so"
   adb shell "ls -l /system/vendor/Khronos/OpenCL/vendors /vendor/etc/OpenCL/vendors"
   ```

   The app packages the Khronos ICD loader, but it still needs a vendor ICD entry and Qualcomm driver. If the vendor ICD directory is absent/empty or its referenced driver cannot be loaded, this OpenCL route cannot run on that firmware.

2. Prepare the Khronos headers and Android ICD link library:

   ```powershell
   .\scripts\prepare-opencl-android.ps1 -NdkPath "C:\path\to\Android\Sdk\ndk\<version>"
   ```

   The script builds the Khronos ICD loader for arm64, copies its link library into the NDK sysroot, and packages the loader in app/src/main/jniLibs. It does not copy a proprietary Qualcomm driver into the APK; the loader still needs the phone's vendor ICD registration and driver.

3. Build:

   ```powershell
   .\gradlew.bat :app:assembleDebug -PjericaGpuBackend=OPENCL
   ```

   The OpenCL experiment targets arm64-v8a only. CPU builds retain arm64-v8a and x86_64.

4. Install, enable 设置 → GPU 加速（实验）, then inspect logs:

   ```powershell
   adb logcat -c
   adb shell am force-stop com.jerica.agent
   adb shell monkey -p com.jerica.agent 1
   adb logcat -s JericaLlama
   ```

   A successful attempt must show an OpenCL GPU device and non-zero GPU layer offload in llama.cpp model-load logs. If no GPU device is registered, Jerica loads on CPU.

## Vulkan

Vulkan is a secondary experiment, not the default for Adreno 740. Upstream reports include shader-pipeline failures and crashes on Adreno 740 with some Vulkan kernels. Test only on a separate build and do not assume it is faster.

## Notes

- `-PjericaGpuBackend=OPENCL` enables the backend at compile time; the in-app switch requests layer offload at runtime.
- GPU offload can increase shared-memory pressure. Start with the 3B text model and short context; do not load the vision model simultaneously during the first test.
- Compare prompt prefill and decode tokens/s against CPU. GPU utilization alone is not proof of a performance gain.