# Ricogate MCP Android — R8 / ProGuard rules for Release builds

# Keep JNI bridge into tunnel-go/libtsnet_tunnel.so (exact class & native method names)
-keep class com.ricogate.mcp.tunnel.TsnetNativeBridge {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep kotlinx.serialization generated serializers & companion objects
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.ricogate.mcp.**$$serializer { *; }
-keepclassmembers class com.ricogate.mcp.** {
    *** Companion;
}
-keepclasseswithmembers class com.ricogate.mcp.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep Eclipse JGit reflection targets & NLS translation bundles
-keep class org.eclipse.jgit.nls.TranslationBundle { *; }
-keep class * extends org.eclipse.jgit.nls.TranslationBundle { *; }
-keep class org.eclipse.jgit.internal.JGitText { *; }
-keep class org.eclipse.jgit.util.FS** { *; }
-keep class org.eclipse.jgit.transport.** { *; }
-keep class org.eclipse.jgit.storage.** { *; }
-keep class org.eclipse.jgit.lib.** { *; }

# Keep Ktor CIO & service-loaded providers
-keep class io.ktor.** { *; }

# Suppress optional desktop/JVM-only references inside JGit, Ktor, SLF4J, and Tink
-dontwarn org.eclipse.jgit.**
-dontwarn org.slf4j.**
-dontwarn io.ktor.**
-dontwarn java.lang.management.**
-dontwarn java.nio.file.**
-dontwarn javax.naming.**
-dontwarn javax.security.**
-dontwarn org.ietf.jgss.**
-dontwarn com.googlecode.javaewah.**
-dontwarn sun.misc.Unsafe
-dontwarn kotlinx.atomicfu.**
