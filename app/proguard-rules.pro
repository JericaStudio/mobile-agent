# Keep JNI callback interface names stable if shrinking is enabled later.
-keep class com.jerica.agent.model.TokenCallback { *; }
-keepclasseswithmembernames class com.jerica.agent.model.LlamaNative { native <methods>; }
