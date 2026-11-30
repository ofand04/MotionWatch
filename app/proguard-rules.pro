# TDLib exposes generated Java API objects via JNI and reflection.
-keep class org.drinkless.tdlib.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# RootEncoder uses callbacks and generated codec metadata.
-keep class com.pedro.** { *; }
