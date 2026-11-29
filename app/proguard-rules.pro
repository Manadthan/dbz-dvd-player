# Keep libVLC JNI callbacks and Kotlinx Serialization models
-keep class org.videolan.libvlc.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
