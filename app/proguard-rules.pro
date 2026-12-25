# Keep line numbers useful in release crash reports.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# The terminal library is reached through JNI and through interfaces implemented on the Java side.
# R8 cannot see either edge, so it strips the classes and the app dies with NoClassDefFoundError the
# moment a session starts. The native method names in libtermux.so are also bound to these exact
# class and method names, so they cannot be renamed.
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }
-keepclassmembers class com.termux.terminal.** { *; }
-keepclassmembers class com.termux.view.** { *; }

# The native library looks these up by name.
-keepclasseswithmembernames class com.termux.terminal.JNI {
    native <methods>;
}

# The manifest names this class, and it is instantiated by the platform.
-keep class com.termfold.app.TermFoldApp { *; }
-keep class com.termfold.app.MainActivity { *; }

# The terminal's colour table is a public static that the emulator reads reflectively.
-keep class com.termux.terminal.TerminalColors { *; }
-keep class com.termux.terminal.TerminalColorScheme { *; }

# The file editor's page calls back into these through addJavascriptInterface.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface

# HiddenApiBypass walks framework internals by exact member name and is invoked only inside the
# sandbox slot processes. Keep the whole library so R8 cannot rewrite the reflective lookup path.
-keep class org.lsposed.hiddenapibypass.** { *; }

# APK-sandbox JNI. The native symbol is derived from this class and method name, so R8 must never
# rename either: the bundled libshellforge_sandbox.so calls back into logFromNative and exports
# nativeVersion/nativeStart/nativeScreenshot/nativeInput.
-keep class com.termfold.app.sandbox.SandboxHooks { *; }
-keepclasseswithmembernames class com.termfold.app.sandbox.SandboxHooks {
    native <methods>;
}

# The slot-process binder proxies load framework service interfaces by exact name and install
# dynamic proxies around singleton fields. Keep the entry point so no release build can merge or
# rename it out of the guarded sandbox launch path.
-keep class com.termfold.app.sandbox.SandboxSystemServiceHooks { *; }
-keep class com.termfold.app.sandbox.SandboxSystemServiceHooks$* { *; }

# Local Models: JNI entry points are bound to exact package/class/method names, and the AIDL
# binder crosses from the main process into the isolated :local_llm process.
-keep class com.termfold.app.llm.nativebridge.** { *; }
-keepclasseswithmembernames class com.termfold.app.llm.nativebridge.** {
    native <methods>;
}
-keep class com.termfold.app.llm.LocalLlmService { *; }
# Explicit PackageInstaller broadcast callback; keep its exact class name for the session PendingIntent.
-keep class com.termfold.app.update.UpdateInstallReceiver { *; }
# LiteRT-LM loads engine/session classes reflectively inside its Android SDK.
-keep class com.google.ai.edge.litertlm.** { *; }
# MNN-LLM and AKN ShellForge LLM helpers are reached through JNI/reflection. Keep their class
# names and members intact so release R8 cannot strip or rename the native call paths.
-keep class com.alibaba.mnnllm.** { *; }
-keep class com.akn.shellforge.llm.** { *; }

# Release builds drop debug and verbose logging. Agent stderr is logged at debug level and can
# contain tokens or file contents; it also costs time on slow phones.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
