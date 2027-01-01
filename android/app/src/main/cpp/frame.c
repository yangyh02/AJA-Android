/* Read the public CPU-readable RGBA buffers returned by takeScreenshot only.
 * No capture, input or permissions are requested from native code. */
#include <jni.h>
#include <stdint.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>

JNIEXPORT jboolean JNICALL
Java_io_github_yangyh02_aja_GameAccess_copyRgba(JNIEnv *env, jclass cls, jobject source,
                                               jbyteArray dst, jint width, jint height) {
    (void)cls;
    if (!source || !dst || width < 540 || width > 2160 || height <= width || height > 4800
            || (*env)->GetArrayLength(env, dst) != 16 + width * height * 4) return JNI_FALSE;
    AHardwareBuffer *buffer = AHardwareBuffer_fromHardwareBuffer(env, source);
    if (!buffer) return JNI_FALSE;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(buffer, &desc);
    if (desc.width != (uint32_t)width || desc.height != (uint32_t)height || desc.layers != 1
            || desc.stride < desc.width || desc.stride > 8192
            || (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM &&
                desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM)
            || !(desc.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK)
            || (desc.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT)) return JNI_FALSE;
    void *data = 0;
    if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_RARELY, -1, 0, &data) != 0)
        return JNI_FALSE;
    if (data && desc.stride == desc.width) {
        (*env)->SetByteArrayRegion(env, dst, 16, width * height * 4, (const jbyte*) data);
    } else if (data) {
        for (int y = 0; y < height; ++y) {
            (*env)->SetByteArrayRegion(env, dst, 16 + y * width * 4, width * 4,
                    (const jbyte*)data + y * desc.stride * 4);
            if ((*env)->ExceptionCheck(env)) break;
        }
    }
    AHardwareBuffer_unlock(buffer, 0);
    return data && !(*env)->ExceptionCheck(env);
}
