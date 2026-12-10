# Keep kotlinx.serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class com.gcam.pro.model.** { *; }
-keep,includedescriptorclasses class com.gcam.pro.model.**$$serializer { *; }
