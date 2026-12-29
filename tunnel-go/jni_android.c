/*
 * Thin Android JNI bridge compiled directly into libtsnet_tunnel.so alongside tunnel.go
 * via `go build -buildmode=c-shared` (standard Go + Android NDK, zero gomobile).
 *
 * Guarded with __ANDROID__ so host `go vet` / `go test` work without <jni.h>.
 */
#ifdef __ANDROID__

#include <jni.h>
#include <stdlib.h>
#include "_cgo_export.h"

static jstring cstr_to_jstring_and_free(JNIEnv* env, char* cstr) {
    if (cstr == NULL) {
        return (*env)->NewStringUTF(env, "");
    }
    jstring result = (*env)->NewStringUTF(env, cstr);
    free(cstr);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_ricogate_mcp_tunnel_TsnetNativeBridge_nativeStart(
    JNIEnv* env,
    jclass clazz,
    jstring jStateDir,
    jstring jHostname,
    jstring jAuthKey,
    jstring jTargetAddr
) {
    (void)clazz;
    const char* cStateDir = jStateDir ? (*env)->GetStringUTFChars(env, jStateDir, NULL) : "";
    const char* cHostname = jHostname ? (*env)->GetStringUTFChars(env, jHostname, NULL) : "";
    const char* cAuthKey = jAuthKey ? (*env)->GetStringUTFChars(env, jAuthKey, NULL) : "";
    const char* cTargetAddr = jTargetAddr ? (*env)->GetStringUTFChars(env, jTargetAddr, NULL) : "";

    char* errStr = tsnetStart(
        (char*)cStateDir,
        (char*)cHostname,
        (char*)cAuthKey,
        (char*)cTargetAddr
    );

    if (jStateDir && cStateDir) (*env)->ReleaseStringUTFChars(env, jStateDir, cStateDir);
    if (jHostname && cHostname) (*env)->ReleaseStringUTFChars(env, jHostname, cHostname);
    if (jAuthKey && cAuthKey) (*env)->ReleaseStringUTFChars(env, jAuthKey, cAuthKey);
    if (jTargetAddr && cTargetAddr) (*env)->ReleaseStringUTFChars(env, jTargetAddr, cTargetAddr);

    return cstr_to_jstring_and_free(env, errStr);
}

JNIEXPORT jstring JNICALL
Java_com_ricogate_mcp_tunnel_TsnetNativeBridge_nativePublicUrl(JNIEnv* env, jclass clazz) {
    (void)clazz;
    return cstr_to_jstring_and_free(env, tsnetPublicURL());
}

JNIEXPORT jstring JNICALL
Java_com_ricogate_mcp_tunnel_TsnetNativeBridge_nativeAuthUrl(JNIEnv* env, jclass clazz) {
    (void)clazz;
    return cstr_to_jstring_and_free(env, tsnetAuthURL());
}

JNIEXPORT jstring JNICALL
Java_com_ricogate_mcp_tunnel_TsnetNativeBridge_nativeLastError(JNIEnv* env, jclass clazz) {
    (void)clazz;
    return cstr_to_jstring_and_free(env, tsnetLastError());
}

JNIEXPORT jstring JNICALL
Java_com_ricogate_mcp_tunnel_TsnetNativeBridge_nativeStop(JNIEnv* env, jclass clazz) {
    (void)clazz;
    return cstr_to_jstring_and_free(env, tsnetStop());
}

#endif /* __ANDROID__ */
