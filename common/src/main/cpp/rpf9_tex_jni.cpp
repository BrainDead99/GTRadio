#include <jni.h>
#include <cstdint>
#include <vector>

#define BCDEC_STATIC
#define BCDEC_IMPLEMENTATION
#include "bcdec.h"

namespace {

constexpr jint DXGI_BC1_UNORM = 71;
constexpr jint DXGI_BC1_UNORM_SRGB = 72;
constexpr jint DXGI_BC3_UNORM = 77;
constexpr jint DXGI_BC3_UNORM_SRGB = 78;
constexpr jint DXGI_BC7_UNORM = 98;
constexpr jint DXGI_BC7_UNORM_SRGB = 99;

constexpr int MAX_SURFACE_DIM = 4096;

} // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_sc_gtradio_media_rpf9_Rpf9TtpfIconLoader_nativeDecodeBcBlocksToArgb(
    JNIEnv *env,
    jclass /*clazz*/,
    jbyteArray linearBlocks,
    jint width,
    jint height,
    jint dxgiFormat
) {
    if (linearBlocks == nullptr) {
        return nullptr;
    }
    if (width <= 0 || height <= 0 ||
        width > MAX_SURFACE_DIM || height > MAX_SURFACE_DIM ||
        (width & 3) != 0 || (height & 3) != 0) {
        return nullptr;
    }

    int blockBytes = 0;
    int codecKind = 0; // 1 = BC1, 3 = BC3, 7 = BC7
    switch (dxgiFormat) {
        case DXGI_BC1_UNORM:
        case DXGI_BC1_UNORM_SRGB:
            blockBytes = BCDEC_BC1_BLOCK_SIZE;
            codecKind = 1;
            break;
        case DXGI_BC3_UNORM:
        case DXGI_BC3_UNORM_SRGB:
            blockBytes = BCDEC_BC3_BLOCK_SIZE;
            codecKind = 3;
            break;
        case DXGI_BC7_UNORM:
        case DXGI_BC7_UNORM_SRGB:
            blockBytes = BCDEC_BC7_BLOCK_SIZE;
            codecKind = 7;
            break;
        default:
            return nullptr;
    }

    const int bw = width >> 2;
    const int bh = height >> 2;
    const int64_t expectedBytes = static_cast<int64_t>(bw) * bh * blockBytes;
    const jsize inputLen = env->GetArrayLength(linearBlocks);
    if (inputLen < expectedBytes) {
        return nullptr;
    }

    const int64_t pixelCount = static_cast<int64_t>(width) * height;
    std::vector<jint> argb(static_cast<size_t>(pixelCount));

    jbyte *srcBytes = env->GetByteArrayElements(linearBlocks, nullptr);
    if (srcBytes == nullptr) {
        return nullptr;
    }

    const auto *src = reinterpret_cast<const uint8_t *>(srcBytes);
    uint8_t blockRgba[4 * 4 * 4];

    for (int by = 0; by < bh; ++by) {
        const int baseY = by << 2;
        for (int bx = 0; bx < bw; ++bx) {
            const uint8_t *blockPtr = src + (static_cast<size_t>(by) * bw + bx) * blockBytes;
            if (codecKind == 1) {
                bcdec_bc1(blockPtr, blockRgba, 16);
            } else if (codecKind == 3) {
                bcdec_bc3(blockPtr, blockRgba, 16);
            } else {
                bcdec_bc7(blockPtr, blockRgba, 16);
            }

            const int baseX = bx << 2;
            for (int py = 0; py < 4; ++py) {
                jint *dstRow = argb.data() + static_cast<size_t>(baseY + py) * width + baseX;
                const uint8_t *rgbaRow = blockRgba + py * 16;
                for (int px = 0; px < 4; ++px) {
                    const uint32_t r = rgbaRow[px * 4 + 0];
                    const uint32_t g = rgbaRow[px * 4 + 1];
                    const uint32_t b = rgbaRow[px * 4 + 2];
                    const uint32_t a = rgbaRow[px * 4 + 3];
                    dstRow[px] = static_cast<jint>((a << 24) | (r << 16) | (g << 8) | b);
                }
            }
        }
    }

    env->ReleaseByteArrayElements(linearBlocks, srcBytes, JNI_ABORT);

    jintArray out = env->NewIntArray(static_cast<jsize>(pixelCount));
    if (out == nullptr) {
        return nullptr;
    }
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(pixelCount), argb.data());
    return out;
}
