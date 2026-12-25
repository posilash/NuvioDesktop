/*
 * NativePlayerBridge for the native Wayland mode (see WAYLAND.md).
 *
 * The player shares the Wayland host's Vulkan device, queue locks and
 * surfaces, which live on the JVM, so every entry point forwards to the
 * static method of the same name and signature on
 * com.nuvio.app.wayland.player.WaylandPlayerBridge.
 *
 * Generated from NativePlayerBridge's external declarations; keep in step.
 */
#include <jni.h>

#define BRIDGE "com/nuvio/app/wayland/player/WaylandPlayerBridge"

static jclass bridge_class(JNIEnv *env)
{
    static jclass cls;
    if (!cls) {
        jclass local = (*env)->FindClass(env, BRIDGE);
        if (!local)
            return NULL;
        cls = (*env)->NewGlobalRef(env, local);
        (*env)->DeleteLocalRef(env, local);
    }
    return cls;
}

static jmethodID bridge_method(JNIEnv *env, jclass cls, jmethodID *cache, const char *name, const char *sig)
{
    if (!*cache)
        *cache = (*env)->GetStaticMethodID(env, cls, name, sig);
    return *cache;
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_initGtkEarly(JNIEnv *env, jobject self)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "initGtkEarly", "()Z") : NULL;
    if (!mid)
        return JNI_FALSE;
    return (*env)->CallStaticBooleanMethod(env, cls, mid);
}

JNIEXPORT jlong JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_create(JNIEnv *env, jobject self, jlong hostViewPtr, jstring sourceUrl, jobjectArray headerLines, jstring lavfOptions, jboolean playWhenReady, jlong initialPositionMs, jfloat initialProgressFraction, jstring controlsPageUrl, jint decoderPriority, jboolean nvidiaRtxSuperResolutionEnabled, jboolean nvidiaRtxHdrEnabled, jobject eventSink)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "create", "(JLjava/lang/String;[Ljava/lang/String;Ljava/lang/String;ZJFLjava/lang/String;IZZLcom/nuvio/app/features/player/desktop/NativePlayerEventSink;)J") : NULL;
    if (!mid)
        return 0;
    return (*env)->CallStaticLongMethod(env, cls, mid, hostViewPtr, sourceUrl, headerLines, lavfOptions, playWhenReady, initialPositionMs, initialProgressFraction, controlsPageUrl, decoderPriority, nvidiaRtxSuperResolutionEnabled, nvidiaRtxHdrEnabled, eventSink);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_dispose(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "dispose", "(J)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_updateControls(JNIEnv *env, jobject self, jlong handle, jstring controlsJson)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "updateControls", "(JLjava/lang/String;)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, controlsJson);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setNowPlayingMetadata(JNIEnv *env, jobject self, jlong handle, jstring title, jstring subtitle, jstring artworkUrl)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setNowPlayingMetadata", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, title, subtitle, artworkUrl);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_requestFocus(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "requestFocus", "(J)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_beginWindowDrag(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "beginWindowDrag", "(J)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setWindowResizable(JNIEnv *env, jobject self, jlong windowHwnd, jboolean enabled)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setWindowResizable", "(JZ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, windowHwnd, enabled);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setWindowAspectRatio(JNIEnv *env, jobject self, jlong windowHwnd, jfloat ratio)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setWindowAspectRatio", "(JF)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, windowHwnd, ratio);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_layoutNativeSubviews(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "layoutNativeSubviews", "(J)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_reparentSurfaceNative(JNIEnv *env, jobject self, jlong handle, jlong hostViewPtr)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "reparentSurfaceNative", "(JJ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, hostViewPtr);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setPaused(JNIEnv *env, jobject self, jlong handle, jboolean paused)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setPaused", "(JZ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, paused);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_seekTo(JNIEnv *env, jobject self, jlong handle, jlong positionMs)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "seekTo", "(JJ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, positionMs);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_seekBy(JNIEnv *env, jobject self, jlong handle, jlong offsetMs)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "seekBy", "(JJ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, offsetMs);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSpeed(JNIEnv *env, jobject self, jlong handle, jfloat speed)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setSpeed", "(JF)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, speed);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_adjustVolume(JNIEnv *env, jobject self, jlong handle, jfloat delta)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "adjustVolume", "(JF)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, delta);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setVolume(JNIEnv *env, jobject self, jlong handle, jfloat level)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setVolume", "(JF)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, level);
}

JNIEXPORT jfloat JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_volume(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "volume", "(J)F") : NULL;
    if (!mid)
        return 0;
    return (*env)->CallStaticFloatMethod(env, cls, mid, handle);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setResizeMode(JNIEnv *env, jobject self, jlong handle, jint mode)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setResizeMode", "(JI)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, mode);
}

JNIEXPORT jlong JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_durationMs(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "durationMs", "(J)J") : NULL;
    if (!mid)
        return 0;
    return (*env)->CallStaticLongMethod(env, cls, mid, handle);
}

JNIEXPORT jlong JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_positionMs(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "positionMs", "(J)J") : NULL;
    if (!mid)
        return 0;
    return (*env)->CallStaticLongMethod(env, cls, mid, handle);
}

JNIEXPORT jlong JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_bufferedPositionMs(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "bufferedPositionMs", "(J)J") : NULL;
    if (!mid)
        return 0;
    return (*env)->CallStaticLongMethod(env, cls, mid, handle);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_isLoading(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "isLoading", "(J)Z") : NULL;
    if (!mid)
        return JNI_FALSE;
    return (*env)->CallStaticBooleanMethod(env, cls, mid, handle);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_isEnded(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "isEnded", "(J)Z") : NULL;
    if (!mid)
        return JNI_FALSE;
    return (*env)->CallStaticBooleanMethod(env, cls, mid, handle);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_isPaused(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "isPaused", "(J)Z") : NULL;
    if (!mid)
        return JNI_FALSE;
    return (*env)->CallStaticBooleanMethod(env, cls, mid, handle);
}

JNIEXPORT jfloat JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_speed(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "speed", "(J)F") : NULL;
    if (!mid)
        return 0;
    return (*env)->CallStaticFloatMethod(env, cls, mid, handle);
}

JNIEXPORT jstring JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_audioTracksJson(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "audioTracksJson", "(J)Ljava/lang/String;") : NULL;
    if (!mid)
        return NULL;
    return (jstring)(*env)->CallStaticObjectMethod(env, cls, mid, handle);
}

JNIEXPORT jstring JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_subtitleTracksJson(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "subtitleTracksJson", "(J)Ljava/lang/String;") : NULL;
    if (!mid)
        return NULL;
    return (jstring)(*env)->CallStaticObjectMethod(env, cls, mid, handle);
}

JNIEXPORT jstring JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_stringProperty(JNIEnv *env, jobject self, jlong handle, jstring name)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "stringProperty", "(JLjava/lang/String;)Ljava/lang/String;") : NULL;
    if (!mid)
        return NULL;
    return (jstring)(*env)->CallStaticObjectMethod(env, cls, mid, handle, name);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_selectAudioTrack(JNIEnv *env, jobject self, jlong handle, jint trackId)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "selectAudioTrack", "(JI)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, trackId);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setAudioLanguages(JNIEnv *env, jobject self, jlong handle, jstring languages)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setAudioLanguages", "(JLjava/lang/String;)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, languages);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_selectSubtitleTrack(JNIEnv *env, jobject self, jlong handle, jint trackId)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "selectSubtitleTrack", "(JI)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, trackId);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_addSubtitleUrl(JNIEnv *env, jobject self, jlong handle, jstring url)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "addSubtitleUrl", "(JLjava/lang/String;)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, url);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_clearExternalSubtitles(JNIEnv *env, jobject self, jlong handle)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "clearExternalSubtitles", "(J)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_clearExternalSubtitlesAndSelect(JNIEnv *env, jobject self, jlong handle, jint trackId)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "clearExternalSubtitlesAndSelect", "(JI)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, trackId);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_applyWindowChrome(JNIEnv *env, jobject self, jlong windowHwnd, jboolean darkMode, jint captionColorRgb, jint borderColorRgb, jint textColorRgb)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "applyWindowChrome", "(JZIII)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, windowHwnd, darkMode, captionColorRgb, borderColorRgb, textColorRgb);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setWindowBorderlessFullscreen(JNIEnv *env, jobject self, jlong windowHwnd, jboolean fullscreen, jint x, jint y, jint width, jint height)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setWindowBorderlessFullscreen", "(JZIIII)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, windowHwnd, fullscreen, x, y, width, height);
}

JNIEXPORT jobjectArray JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_macosVideoApplications(JNIEnv *env, jobject self)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "macosVideoApplications", "()[Ljava/lang/String;") : NULL;
    if (!mid)
        return NULL;
    return (jobjectArray)(*env)->CallStaticObjectMethod(env, cls, mid);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setMacosWindowFullscreen(JNIEnv *env, jobject self, jlong windowViewPtr, jboolean fullscreen)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setMacosWindowFullscreen", "(JZ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, windowViewPtr, fullscreen);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSubtitleVisible(JNIEnv *env, jobject self, jlong handle, jboolean visible)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setSubtitleVisible", "(JZ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, visible);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSubtitleDelayMs(JNIEnv *env, jobject self, jlong handle, jint delayMs)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setSubtitleDelayMs", "(JI)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, delayMs);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_applySubtitleStyle(JNIEnv *env, jobject self, jlong handle, jstring textColor, jstring backgroundColor, jstring outlineColor, jfloat outlineSize, jboolean bold, jfloat fontSize, jint subPos, jboolean useLibass, jboolean stripSdh)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "applySubtitleStyle", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;FZFIZZ)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, textColor, backgroundColor, outlineColor, outlineSize, bold, fontSize, subPos, useLibass, stripSdh);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSubtitleAppearance(JNIEnv *env, jobject self, jlong handle, jstring font, jstring fontsDir, jstring shadowColor, jfloat shadowOffset, jfloat shadowBlur)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setSubtitleAppearance", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;FF)V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid, handle, font, fontsDir, shadowColor, shadowOffset, shadowBlur);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_warmupWebView2(JNIEnv *env, jobject self, jstring controlsPageUrl)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "warmupWebView2", "(Ljava/lang/String;)Z") : NULL;
    if (!mid)
        return JNI_FALSE;
    return (*env)->CallStaticBooleanMethod(env, cls, mid, controlsPageUrl);
}

JNIEXPORT void JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_shutdownWebView2Warmup(JNIEnv *env, jobject self)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "shutdownWebView2Warmup", "()V") : NULL;
    if (!mid)
        return;
    (*env)->CallStaticVoidMethod(env, cls, mid);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setWindowsDisplaySleepInhibited(JNIEnv *env, jobject self, jboolean inhibited)
{
    static jmethodID cache;
    (void)self;
    jclass cls = bridge_class(env);
    jmethodID mid = cls ? bridge_method(env, cls, &cache, "setWindowsDisplaySleepInhibited", "(Z)Z") : NULL;
    if (!mid)
        return JNI_FALSE;
    return (*env)->CallStaticBooleanMethod(env, cls, mid, inhibited);
}
