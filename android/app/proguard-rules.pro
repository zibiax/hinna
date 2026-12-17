# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class se.martin.hinna.** { *** Companion; }
-keepclasseswithmembers class se.martin.hinna.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class se.martin.hinna.**$$serializer { *; }
# Ktor / OkHttp
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
# MapLibre
-keep class org.maplibre.** { *; }
-dontwarn org.maplibre.**
