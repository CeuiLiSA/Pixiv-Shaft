# The separately minified test APK calls this entry point with a ByteArrayOutputStream.
# Keep its signature on the test target while allowing R8 to rename it and optimize the JNI path.
-keep,allowobfuscation class ceui.pixiv.ui.bulk.UgoiraEngineKt {
    public static void encodeFramesToGif(java.util.List, java.util.List, java.io.OutputStream, kotlin.jvm.functions.Function1);
}
