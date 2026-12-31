# Keep JNI native bridge methods and class intact for release/R8 builds
-keep class com.example.nativebridge.TinyAsrEngine {
    native <methods>;
    public static *;
}
-keep class com.example.nativebridge.TinyAsrEngine$* { *; }

# Keep Compose/lifecycle line numbers for readable crash reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
