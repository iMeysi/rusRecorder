# Keep JNI entry points intact during R8 minification
-keep class com.rustrec.NativeRecorder {
    *;
}
