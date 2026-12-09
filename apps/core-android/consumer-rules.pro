# kotlinx.serialization: keep generated serializers of the API models (official rules, scoped to our packages).
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class support.ankita.**$$serializer { *; }
-keepclassmembers class support.ankita.** { *** Companion; }
-keepclasseswithmembers class support.ankita.** { kotlinx.serialization.KSerializer serializer(...); }
-keepclassmembers @kotlinx.serialization.Serializable class support.ankita.** { *; }
# OkHttp ships its own rules; these optional TLS providers are not used on Android.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
