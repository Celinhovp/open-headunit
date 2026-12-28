#include "usb_ip.h"
#include <jni.h>
#include <algorithm>
#include <string>
#ifdef __ANDROID__
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <cerrno>
#include <cstring>
#endif

namespace {
void fail(JNIEnv* env, const std::exception& error) {
    const auto* networkError = dynamic_cast<const hicar::Error*>(&error);
    auto type = env->FindClass(networkError && networkError->timeout ? "java/net/SocketTimeoutException" : "java/net/SocketException");
    if (type) env->ThrowNew(type, error.what());
}
std::vector<uint8_t> bytes(JNIEnv* env, jbyteArray array, jint offset, jint length) {
    if (!array || offset < 0 || length < 0 || offset > env->GetArrayLength(array) - length || length > 65535)
        throw hicar::Error("Invalid USB network buffer");
    std::vector<uint8_t> result(length);
    if (length) env->GetByteArrayRegion(array, offset, length, reinterpret_cast<jbyte*>(result.data()));
    return result;
}
jbyteArray array(JNIEnv* env, const std::vector<uint8_t>& bytes) {
    auto result = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (result && !bytes.empty()) env->SetByteArrayRegion(result, 0, bytes.size(), reinterpret_cast<const jbyte*>(bytes.data()));
    return result;
}
void port(jint value) { if (value < 0 || value > 65535) throw hicar::Error("Invalid USB port"); }
}
#define JNI_METHOD(name) Java_com_hicar_explorer_usb_NativeIp_##name
#define TRY try
#define CATCH_RETURN(value) catch (const std::exception& error) { fail(env, error); return value; }
#define CATCH_VOID catch (const std::exception& error) { fail(env, error); }
extern "C" {
JNIEXPORT jstring JNICALL JNI_METHOD(usbDriver)(JNIEnv* env, jobject, jint fd, jint interfaceId) {
    TRY {
#ifdef __ANDROID__
        usbdevfs_getdriver driver{};
        driver.interface = interfaceId;
        if (ioctl(fd, USBDEVFS_GETDRIVER, &driver) == 0) return env->NewStringUTF(driver.driver);
        if (errno == ENODATA) return env->NewStringUTF("none");
        const std::string message = std::string("USB driver query failed: ") + std::strerror(errno);
        throw hicar::Error(message.c_str());
#else
        (void)fd; (void)interfaceId;
        throw hicar::Error("USB driver query requires Android usbfs");
#endif
    } CATCH_RETURN(nullptr)
}
JNIEXPORT jint JNICALL JNI_METHOD(usbWrite)(JNIEnv* env, jobject, jint fd, jint endpoint, jbyteArray data, jint timeout) {
    TRY {
#ifdef __ANDROID__
        if (fd < 0 || endpoint < 1 || endpoint > 15 || timeout <= 0) throw hicar::Error("Invalid USB bulk write");
        auto buffer = bytes(env, data, 0, env->GetArrayLength(data));
        usbdevfs_bulktransfer transfer{static_cast<unsigned int>(endpoint), static_cast<unsigned int>(buffer.size()),
                                      static_cast<unsigned int>(timeout), buffer.data()};
        const int result = ioctl(fd, USBDEVFS_BULK, &transfer);
        if (result < 0) {
            const int code = errno;
            const std::string message = std::string("USB bulk OUT failed (errno=") + std::to_string(code) + "): " + std::strerror(code);
            throw hicar::Error(message.c_str());
        }
        return result;
#else
        (void)fd; (void)endpoint; (void)data; (void)timeout;
        throw hicar::Error("USB bulk write requires Android usbfs");
#endif
    } CATCH_RETURN(-1)
}
JNIEXPORT jbyteArray JNICALL JNI_METHOD(usbRead)(JNIEnv* env, jobject, jint fd, jint endpoint, jint maximum, jint timeout) {
    TRY {
#ifdef __ANDROID__
        if (fd < 0 || endpoint < 0x81 || endpoint > 0x8f || maximum < 1 || maximum > 16384 || timeout <= 0)
            throw hicar::Error("Invalid USB bulk read");
        std::vector<uint8_t> buffer(maximum);
        usbdevfs_bulktransfer transfer{static_cast<unsigned int>(endpoint), static_cast<unsigned int>(maximum),
                                      static_cast<unsigned int>(timeout), buffer.data()};
        const int result = ioctl(fd, USBDEVFS_BULK, &transfer);
        if (result < 0) {
            const int code = errno;
            if (code == ETIMEDOUT) return array(env, {});
            const std::string message = std::string("USB bulk IN failed (errno=") + std::to_string(code) + "): " + std::strerror(code);
            throw hicar::Error(message.c_str());
        }
        buffer.resize(result);
        return array(env, buffer);
#else
        (void)fd; (void)endpoint; (void)maximum; (void)timeout;
        throw hicar::Error("USB bulk read requires Android usbfs");
#endif
    } CATCH_RETURN(nullptr)
}
JNIEXPORT void JNICALL JNI_METHOD(selectUsbAlternate)(JNIEnv* env, jobject, jint fd, jint interfaceId, jint alternate) {
    TRY {
#ifdef __ANDROID__
        if (fd < 0 || interfaceId < 0 || alternate < 0) throw hicar::Error("Invalid USB interface selection");
        usbdevfs_setinterface selection{static_cast<unsigned int>(interfaceId), static_cast<unsigned int>(alternate)};
        if (ioctl(fd, USBDEVFS_SETINTERFACE, &selection) < 0) {
            const std::string message = std::string("USB interface switch failed: ") + std::strerror(errno);
            throw hicar::Error(message.c_str());
        }
#else
        (void)fd; (void)interfaceId; (void)alternate;
        throw hicar::Error("USB interface selection requires Android usbfs");
#endif
    } CATCH_VOID
}
JNIEXPORT jlong JNICALL JNI_METHOD(create)(JNIEnv* env, jobject, jint local, jint peer, jint mask) {
    TRY { return hicar::openNetwork(local, peer, mask); } CATCH_RETURN(0)
}
JNIEXPORT void JNICALL JNI_METHOD(destroy)(JNIEnv* env, jobject, jlong id) { TRY { hicar::closeNetwork(id); } CATCH_VOID }
JNIEXPORT void JNICALL JNI_METHOD(input)(JNIEnv* env, jobject, jlong id, jbyteArray packet) {
    TRY { auto p = bytes(env, packet, 0, env->GetArrayLength(packet)); hicar::input(id, p.data(), p.size()); } CATCH_VOID
}
JNIEXPORT void JNICALL JNI_METHOD(tick)(JNIEnv* env, jobject, jlong id) { TRY { hicar::tick(id); } CATCH_VOID }
JNIEXPORT jbyteArray JNICALL JNI_METHOD(output)(JNIEnv* env, jobject, jlong id, jint timeout) {
    TRY { return array(env, hicar::output(id, timeout)); } CATCH_RETURN(nullptr)
}
JNIEXPORT jlong JNICALL JNI_METHOD(tcp)(JNIEnv* env, jobject, jlong id) { TRY { return hicar::openTcp(id); } CATCH_RETURN(0) }
JNIEXPORT jlong JNICALL JNI_METHOD(listen)(JNIEnv* env, jobject, jlong id, jint p) {
    TRY { port(p); return hicar::listen(id, p); } CATCH_RETURN(0)
}
JNIEXPORT jlong JNICALL JNI_METHOD(accept)(JNIEnv* env, jobject, jlong id, jint timeout) {
    TRY { return hicar::accept(id, timeout); } CATCH_RETURN(0)
}
JNIEXPORT void JNICALL JNI_METHOD(bind)(JNIEnv* env, jobject, jlong id, jint p) {
    TRY { port(p); hicar::bind(id, p); } CATCH_VOID
}
JNIEXPORT void JNICALL JNI_METHOD(connect)(JNIEnv* env, jobject, jlong id, jint p, jint timeout) {
    TRY { port(p); hicar::connect(id, p, timeout); } CATCH_VOID
}
JNIEXPORT jintArray JNICALL JNI_METHOD(endpoints)(JNIEnv* env, jobject, jlong id) {
    TRY {
        auto values = hicar::endpoints(id); auto result = env->NewIntArray(4);
        jint converted[4]; for (int i=0; i<4; ++i) converted[i] = static_cast<jint>(values[i]);
        if (result) env->SetIntArrayRegion(result, 0, 4, converted); return result;
    } CATCH_RETURN(nullptr)
}
JNIEXPORT jint JNICALL JNI_METHOD(read)(JNIEnv* env, jobject, jlong id, jbyteArray target, jint offset, jint length, jint timeout) {
    TRY {
        if (!target || offset < 0 || length < 0 || offset > env->GetArrayLength(target) - length) throw hicar::Error("Invalid USB read buffer");
        if (length == 0) return 0;
        auto result = hicar::read(id, std::min(length, 65535), timeout);
        if (result.empty()) return -1;
        env->SetByteArrayRegion(target, offset, result.size(), reinterpret_cast<const jbyte*>(result.data())); return result.size();
    } CATCH_RETURN(-1)
}
JNIEXPORT void JNICALL JNI_METHOD(write)(JNIEnv* env, jobject, jlong id, jbyteArray data, jint offset, jint length, jint timeout) {
    TRY { auto value = bytes(env, data, offset, length); hicar::write(id, value.data(), value.size(), timeout); } CATCH_VOID
}
JNIEXPORT void JNICALL JNI_METHOD(noDelay)(JNIEnv* env, jobject, jlong id, jboolean enabled) { TRY { hicar::noDelay(id, enabled); } CATCH_VOID }
JNIEXPORT void JNICALL JNI_METHOD(reuseAddress)(JNIEnv* env, jobject, jlong id, jboolean enabled) { TRY { hicar::reuseAddress(id, enabled); } CATCH_VOID }
JNIEXPORT void JNICALL JNI_METHOD(close)(JNIEnv* env, jobject, jlong id) { TRY { hicar::closeSocket(id); } CATCH_VOID }
JNIEXPORT jlong JNICALL JNI_METHOD(udp)(JNIEnv* env, jobject, jlong id, jint p) {
    TRY { port(p); return hicar::openUdp(id, p); } CATCH_RETURN(0)
}
JNIEXPORT void JNICALL JNI_METHOD(send)(JNIEnv* env, jobject, jlong id, jint p, jbyteArray data, jint offset, jint length) {
    TRY { port(p); auto value = bytes(env, data, offset, length); hicar::sendUdp(id, p, value.data(), value.size()); } CATCH_VOID
}
JNIEXPORT jbyteArray JNICALL JNI_METHOD(receive)(JNIEnv* env, jobject, jlong id, jint maximum, jint timeout) {
    TRY {
        if (maximum < 0 || maximum > 65535) throw hicar::Error("Invalid UDP receive size");
        auto value = hicar::receiveUdp(id, maximum, timeout);
        std::vector<uint8_t> result(6 + value.bytes.size());
        for (int i=0; i<4; ++i) result[i] = (value.address >> (24-i*8)) & 255;
        result[4] = value.port >> 8; result[5] = value.port & 255;
        std::copy(value.bytes.begin(), value.bytes.end(), result.begin()+6); return array(env, result);
    } CATCH_RETURN(nullptr)
}
}
