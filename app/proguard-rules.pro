# Coroutines, Firebase, OkHttp, gRPC and Tink ship their own consumer
# rules. Do NOT blanket-keep the app package: that disables R8 shrinking
# and obfuscation for all app code. Manifest components (App, MainActivity,
# services, BootReceiver) are kept automatically by AGP, and the one
# name-sensitive app method carries @Keep in source.
-keepattributes Signature,InnerClasses,EnclosingMethod

# Fragments are restored by FragmentManager by class name after process
# death, and the Keys/Connectors fragments are additionally loaded
# reflectively by MainActivity.hostReflective (Class.forName). Keep their
# names and no-arg constructors; everything else may shrink/obfuscate.
-keep class * extends androidx.fragment.app.Fragment { <init>(); }

# WorkManager instantiates workers by class name persisted in its database
# (ResumeCheckWorker, HealthCheckWorker).
-keep class * extends androidx.work.ListenableWorker {
    <init>(android.content.Context, androidx.work.WorkerParameters);
}

-dontwarn org.jetbrains.**

# play-services-ads 23.6 references API 35 LoudnessCodecController;
# compileSdk is 34, and the SDK guards the call by SDK_INT at runtime.
-dontwarn android.media.LoudnessCodecController**

# SubagentEngine reads the trains-on-prompts privacy label reflectively
# (getMethod("getTrainsOnPrompts")) to avoid an agents->net dependency.
# Without this, R8 renames the getter in release and the label silently
# reads false; unit tests run unminified and cannot catch it.
-keepclassmembers class * extends java.lang.Exception {
    boolean getTrainsOnPrompts();
}
