#include <jni.h>
#include <cstdint>
#include <cstring>

namespace {

// ---------------------------------------------------------------------------
// 1. Standard RFC 3533 Ogg CRC-32 (poly 0x04C11DB7, MSB-first, init 0, no XOR)
// ---------------------------------------------------------------------------
struct OggCrcTable {
    uint32_t table[256];
    constexpr OggCrcTable() : table{} {
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t r = i << 24;
            for (int b = 0; b < 8; ++b) {
                r = (r & 0x80000000u) ? ((r << 1) ^ 0x04C11DB7u) : (r << 1);
            }
            table[i] = r;
        }
    }
};

static constexpr OggCrcTable kOggCrcTable{};

static inline uint32_t computeOggCrc32(const uint8_t *data, int length) {
    uint32_t crc = 0u;
    for (int i = 0; i < length; ++i) {
        uint32_t idx = ((crc >> 24) ^ static_cast<uint32_t>(data[i])) & 0xFFu;
        crc = (crc << 8) ^ kOggCrcTable.table[idx];
    }
    return crc;
}

// ---------------------------------------------------------------------------
// 2. Standard FIPS-197 AES-256 Inverse Cipher (runtime-supplied 32-byte key)
// ---------------------------------------------------------------------------
static constexpr uint8_t kAesSbox[256] = {
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
};

static constexpr uint8_t kAesInvSbox[256] = {
    0x52,0x09,0x6a,0xd5,0x30,0x36,0xa5,0x38,0xbf,0x40,0xa3,0x9e,0x81,0xf3,0xd7,0xfb,
    0x7c,0xe3,0x39,0x82,0x9b,0x2f,0xff,0x87,0x34,0x8e,0x43,0x44,0xc4,0xde,0xe9,0xcb,
    0x54,0x7b,0x94,0x32,0xa6,0xc2,0x23,0x3d,0xee,0x4c,0x95,0x0b,0x42,0xfa,0xc3,0x4e,
    0x08,0x2e,0xa1,0x66,0x28,0xd9,0x24,0xb2,0x76,0x5b,0xa2,0x49,0x6d,0x8b,0xd1,0x25,
    0x72,0xf8,0xf6,0x64,0x86,0x68,0x98,0x16,0xd4,0xa4,0x5c,0xcc,0x5d,0x65,0xb6,0x92,
    0x6c,0x70,0x48,0x50,0xfd,0xed,0xb9,0xda,0x5e,0x15,0x46,0x57,0xa7,0x8d,0x9d,0x84,
    0x90,0xd8,0xab,0x00,0x8c,0xbc,0xd3,0x0a,0xf7,0xe4,0x58,0x05,0xb8,0xb3,0x45,0x06,
    0xd0,0x2c,0x1e,0x8f,0xca,0x3f,0x0f,0x02,0xc1,0xaf,0xbd,0x03,0x01,0x13,0x8a,0x6b,
    0x3a,0x91,0x11,0x41,0x4f,0x67,0xdc,0xea,0x97,0xf2,0xcf,0xce,0xf0,0xb4,0xe6,0x73,
    0x96,0xac,0x74,0x22,0xe7,0xad,0x35,0x85,0xe2,0xf9,0x37,0xe8,0x1c,0x75,0xdf,0x6e,
    0x47,0xf1,0x1a,0x71,0x1d,0x29,0xc5,0x89,0x6f,0xb7,0x62,0x0e,0xaa,0x18,0xbe,0x1b,
    0xfc,0x56,0x3e,0x4b,0xc6,0xd2,0x79,0x20,0x9a,0xdb,0xc0,0xfe,0x78,0xcd,0x5a,0xf4,
    0x1f,0xdd,0xa8,0x33,0x88,0x07,0xc7,0x31,0xb1,0x12,0x10,0x59,0x27,0x80,0xec,0x5f,
    0x60,0x51,0x7f,0xa9,0x19,0xb5,0x4a,0x0d,0x2d,0xe5,0x7a,0x9f,0x93,0xc9,0x9c,0xef,
    0xa0,0xe0,0x3b,0x4d,0xae,0x2a,0xf5,0xb0,0xc8,0xeb,0xbb,0x3c,0x83,0x53,0x99,0x61,
    0x17,0x2b,0x04,0x7e,0xba,0x77,0xd6,0x26,0xe1,0x69,0x14,0x63,0x55,0x21,0x0c,0x7d
};

static constexpr uint8_t kAesRcon[10] = {
    0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B
};

static inline uint8_t gfMul(uint8_t a, uint8_t b) {
    uint8_t p = 0;
    for (int i = 0; i < 8; ++i) {
        if (b & 1u) p ^= a;
        uint8_t hi = a & 0x80u;
        a <<= 1;
        if (hi) a ^= 0x1Bu;
        b >>= 1;
    }
    return p;
}

struct AesGfTables {
    uint8_t m09[256];
    uint8_t m0b[256];
    uint8_t m0d[256];
    uint8_t m0e[256];
    constexpr AesGfTables() : m09{}, m0b{}, m0d{}, m0e{} {
        for (int i = 0; i < 256; ++i) {
            uint8_t v = static_cast<uint8_t>(i);
            uint8_t v2 = static_cast<uint8_t>((v << 1) ^ ((v & 0x80u) ? 0x1Bu : 0u));
            uint8_t v4 = static_cast<uint8_t>((v2 << 1) ^ ((v2 & 0x80u) ? 0x1Bu : 0u));
            uint8_t v8 = static_cast<uint8_t>((v4 << 1) ^ ((v4 & 0x80u) ? 0x1Bu : 0u));
            m09[i] = static_cast<uint8_t>(v8 ^ v);
            m0b[i] = static_cast<uint8_t>(v8 ^ v2 ^ v);
            m0d[i] = static_cast<uint8_t>(v8 ^ v4 ^ v);
            m0e[i] = static_cast<uint8_t>(v8 ^ v4 ^ v2);
        }
    }
};

static constexpr AesGfTables kAesGf{};

static inline void aes256ExpandKey(const uint8_t key[32], uint8_t roundKeys[240]) {
    std::memcpy(roundKeys, key, 32);
    int bytesGenerated = 32;
    int rconIter = 1;
    uint8_t temp[4];

    while (bytesGenerated < 240) {
        temp[0] = roundKeys[bytesGenerated - 4];
        temp[1] = roundKeys[bytesGenerated - 3];
        temp[2] = roundKeys[bytesGenerated - 2];
        temp[3] = roundKeys[bytesGenerated - 1];

        if ((bytesGenerated % 32) == 0) {
            uint8_t t = temp[0];
            temp[0] = static_cast<uint8_t>(kAesSbox[temp[1]] ^ kAesRcon[rconIter++]);
            temp[1] = kAesSbox[temp[2]];
            temp[2] = kAesSbox[temp[3]];
            temp[3] = kAesSbox[t];
        } else if ((bytesGenerated % 32) == 16) {
            temp[0] = kAesSbox[temp[0]];
            temp[1] = kAesSbox[temp[1]];
            temp[2] = kAesSbox[temp[2]];
            temp[3] = kAesSbox[temp[3]];
        }

        roundKeys[bytesGenerated + 0] = static_cast<uint8_t>(roundKeys[bytesGenerated - 32] ^ temp[0]);
        roundKeys[bytesGenerated + 1] = static_cast<uint8_t>(roundKeys[bytesGenerated - 31] ^ temp[1]);
        roundKeys[bytesGenerated + 2] = static_cast<uint8_t>(roundKeys[bytesGenerated - 30] ^ temp[2]);
        roundKeys[bytesGenerated + 3] = static_cast<uint8_t>(roundKeys[bytesGenerated - 29] ^ temp[3]);
        bytesGenerated += 4;
    }
}

static inline void aes256DecryptBlockOnce(uint8_t s[16], const uint8_t rk[240]) {
    // Initial AddRoundKey (round 14)
    const uint8_t *k14 = rk + 14 * 16;
    for (int i = 0; i < 16; ++i) s[i] ^= k14[i];

    for (int r = 13; r >= 1; --r) {
        // InvShiftRows + InvSubBytes
        uint8_t t0, t1;
        s[0]  = kAesInvSbox[s[0]];
        s[4]  = kAesInvSbox[s[4]];
        s[8]  = kAesInvSbox[s[8]];
        s[12] = kAesInvSbox[s[12]];

        t0    = kAesInvSbox[s[13]];
        s[13] = kAesInvSbox[s[9]];
        s[9]  = kAesInvSbox[s[5]];
        s[5]  = kAesInvSbox[s[1]];
        s[1]  = t0;

        t0    = kAesInvSbox[s[2]];
        t1    = kAesInvSbox[s[6]];
        s[2]  = kAesInvSbox[s[10]];
        s[6]  = kAesInvSbox[s[14]];
        s[10] = t0;
        s[14] = t1;

        t0    = kAesInvSbox[s[3]];
        s[3]  = kAesInvSbox[s[7]];
        s[7]  = kAesInvSbox[s[11]];
        s[11] = kAesInvSbox[s[15]];
        s[15] = t0;

        // AddRoundKey
        const uint8_t *kr = rk + r * 16;
        for (int i = 0; i < 16; ++i) s[i] ^= kr[i];

        // InvMixColumns
        for (int c = 0; c < 16; c += 4) {
            uint8_t a0 = s[c + 0];
            uint8_t a1 = s[c + 1];
            uint8_t a2 = s[c + 2];
            uint8_t a3 = s[c + 3];
            s[c + 0] = static_cast<uint8_t>(kAesGf.m0e[a0] ^ kAesGf.m0b[a1] ^ kAesGf.m0d[a2] ^ kAesGf.m09[a3]);
            s[c + 1] = static_cast<uint8_t>(kAesGf.m09[a0] ^ kAesGf.m0e[a1] ^ kAesGf.m0b[a2] ^ kAesGf.m0d[a3]);
            s[c + 2] = static_cast<uint8_t>(kAesGf.m0d[a0] ^ kAesGf.m09[a1] ^ kAesGf.m0e[a2] ^ kAesGf.m0b[a3]);
            s[c + 3] = static_cast<uint8_t>(kAesGf.m0b[a0] ^ kAesGf.m0d[a1] ^ kAesGf.m09[a2] ^ kAesGf.m0e[a3]);
        }
    }

    // Final round (round 0): InvShiftRows + InvSubBytes + AddRoundKey
    uint8_t t0, t1;
    s[0]  = kAesInvSbox[s[0]];
    s[4]  = kAesInvSbox[s[4]];
    s[8]  = kAesInvSbox[s[8]];
    s[12] = kAesInvSbox[s[12]];

    t0    = kAesInvSbox[s[13]];
    s[13] = kAesInvSbox[s[9]];
    s[9]  = kAesInvSbox[s[5]];
    s[5]  = kAesInvSbox[s[1]];
    s[1]  = t0;

    t0    = kAesInvSbox[s[2]];
    t1    = kAesInvSbox[s[6]];
    s[2]  = kAesInvSbox[s[10]];
    s[6]  = kAesInvSbox[s[14]];
    s[10] = t0;
    s[14] = t1;

    t0    = kAesInvSbox[s[3]];
    s[3]  = kAesInvSbox[s[7]];
    s[7]  = kAesInvSbox[s[11]];
    s[11] = kAesInvSbox[s[15]];
    s[15] = t0;

    for (int i = 0; i < 16; ++i) s[i] ^= rk[i];
}

} // namespace

// ---------------------------------------------------------------------------
// JNI Kernel 1: OggS RFC 3533 CRC-32
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jint JNICALL
Java_com_sc_gtradio_media_core_Gen3NativeTurbo_nativeOggCrc32(
        JNIEnv *env,
        jclass /* clazz */,
        jbyteArray data,
        jint offset,
        jint length) {
    if (!data || offset < 0 || length <= 0) return 0;
    jsize dataLen = env->GetArrayLength(data);
    if (offset + length > dataLen) return 0;

    jbyte *bytes = env->GetByteArrayElements(data, nullptr);
    if (!bytes) return 0;

    uint32_t crc = computeOggCrc32(reinterpret_cast<const uint8_t *>(bytes) + offset, length);
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
    return static_cast<jint>(crc);
}

// ---------------------------------------------------------------------------
// JNI Kernel 2: In-place 64-bit word-wide byte XOR (Gen1 .adf 0x22 stream)
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT void JNICALL
Java_com_sc_gtradio_media_core_Gen3NativeTurbo_nativeXorByte(
        JNIEnv *env,
        jclass /* clazz */,
        jbyteArray data,
        jint offset,
        jint length,
        jint xorKey) {
    if (!data || offset < 0 || length <= 0) return;
    uint8_t keyByte = static_cast<uint8_t>(xorKey & 0xFF);
    if (keyByte == 0) return;

    jsize dataLen = env->GetArrayLength(data);
    if (offset + length > dataLen) return;

    jbyte *bytes = env->GetByteArrayElements(data, nullptr);
    if (!bytes) return;

    uint8_t *ptr = reinterpret_cast<uint8_t *>(bytes) + offset;
    const uint64_t mask64 = 0x0101010101010101ULL * static_cast<uint64_t>(keyByte);

    int i = 0;
    for (; i + 8 <= length; i += 8) {
        uint64_t word;
        std::memcpy(&word, ptr + i, 8);
        word ^= mask64;
        std::memcpy(ptr + i, &word, 8);
    }
    for (; i < length; ++i) {
        ptr[i] ^= keyByte;
    }

    env->ReleaseByteArrayElements(data, bytes, 0);
}

// ---------------------------------------------------------------------------
// JNI Kernel 3: In-place 17-round RPF7 NG LUT Decryption (runtime keys/LUTs)
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT void JNICALL
Java_com_sc_gtradio_media_core_Gen3NativeTurbo_nativeDecryptNg(
        JNIEnv *env,
        jclass /* clazz */,
        jbyteArray data,
        jint offset,
        jint length,
        jintArray subKeysFlat,
        jintArray tablesFlat) {
    if (!data || !subKeysFlat || !tablesFlat || offset < 0 || length < 16) return;
    jsize dataLen = env->GetArrayLength(data);
    if (offset + length > dataLen) return;
    if (env->GetArrayLength(subKeysFlat) < 17 * 4) return;
    if (env->GetArrayLength(tablesFlat) < 17 * 16 * 256) return;

    jbyte *dataBytes = env->GetByteArrayElements(data, nullptr);
    if (!dataBytes) return;
    jint *keyElems = env->GetIntArrayElements(subKeysFlat, nullptr);
    if (!keyElems) {
        env->ReleaseByteArrayElements(data, dataBytes, JNI_ABORT);
        return;
    }
    jint *tblElems = env->GetIntArrayElements(tablesFlat, nullptr);
    if (!tblElems) {
        env->ReleaseIntArrayElements(subKeysFlat, keyElems, JNI_ABORT);
        env->ReleaseByteArrayElements(data, dataBytes, JNI_ABORT);
        return;
    }

    const uint32_t *subKeys = reinterpret_cast<const uint32_t *>(keyElems);
    const uint32_t *tables = reinterpret_cast<const uint32_t *>(tblElems);
    uint8_t *raw = reinterpret_cast<uint8_t *>(dataBytes) + offset;
    const int numBlocks = length / 16;

    for (int blk = 0; blk < numBlocks; ++blk) {
        uint8_t *p = raw + blk * 16;
        uint32_t d0 = p[0],  d1 = p[1],  d2 = p[2],  d3 = p[3];
        uint32_t d4 = p[4],  d5 = p[5],  d6 = p[6],  d7 = p[7];
        uint32_t d8 = p[8],  d9 = p[9],  d10 = p[10], d11 = p[11];
        uint32_t d12 = p[12], d13 = p[13], d14 = p[14], d15 = p[15];

        // Rounds 0 and 1: Round A
        for (int r = 0; r <= 1; ++r) {
            const uint32_t *rt = tables + (r * 16 * 256);
            const uint32_t *rk = subKeys + (r * 4);
            uint32_t x1 = rt[0 * 256 + d0]  ^ rt[1 * 256 + d1]  ^ rt[2 * 256 + d2]  ^ rt[3 * 256 + d3]  ^ rk[0];
            uint32_t x2 = rt[4 * 256 + d4]  ^ rt[5 * 256 + d5]  ^ rt[6 * 256 + d6]  ^ rt[7 * 256 + d7]  ^ rk[1];
            uint32_t x3 = rt[8 * 256 + d8]  ^ rt[9 * 256 + d9]  ^ rt[10 * 256 + d10] ^ rt[11 * 256 + d11] ^ rk[2];
            uint32_t x4 = rt[12 * 256 + d12] ^ rt[13 * 256 + d13] ^ rt[14 * 256 + d14] ^ rt[15 * 256 + d15] ^ rk[3];

            d0 = x1 & 0xFFu; d1 = (x1 >> 8) & 0xFFu; d2 = (x1 >> 16) & 0xFFu; d3 = (x1 >> 24) & 0xFFu;
            d4 = x2 & 0xFFu; d5 = (x2 >> 8) & 0xFFu; d6 = (x2 >> 16) & 0xFFu; d7 = (x2 >> 24) & 0xFFu;
            d8 = x3 & 0xFFu; d9 = (x3 >> 8) & 0xFFu; d10 = (x3 >> 16) & 0xFFu; d11 = (x3 >> 24) & 0xFFu;
            d12 = x4 & 0xFFu; d13 = (x4 >> 8) & 0xFFu; d14 = (x4 >> 16) & 0xFFu; d15 = (x4 >> 24) & 0xFFu;
        }

        // Rounds 2..15: Round B
        for (int r = 2; r <= 15; ++r) {
            const uint32_t *rt = tables + (r * 16 * 256);
            const uint32_t *rk = subKeys + (r * 4);
            uint32_t x1 = rt[0 * 256 + d0] ^ rt[7 * 256 + d7] ^ rt[10 * 256 + d10] ^ rt[13 * 256 + d13] ^ rk[0];
            uint32_t x2 = rt[1 * 256 + d1] ^ rt[4 * 256 + d4] ^ rt[11 * 256 + d11] ^ rt[14 * 256 + d14] ^ rk[1];
            uint32_t x3 = rt[2 * 256 + d2] ^ rt[5 * 256 + d5] ^ rt[8 * 256 + d8]   ^ rt[15 * 256 + d15] ^ rk[2];
            uint32_t x4 = rt[3 * 256 + d3] ^ rt[6 * 256 + d6] ^ rt[9 * 256 + d9]   ^ rt[12 * 256 + d12] ^ rk[3];

            d0 = x1 & 0xFFu; d1 = (x1 >> 8) & 0xFFu; d2 = (x1 >> 16) & 0xFFu; d3 = (x1 >> 24) & 0xFFu;
            d4 = x2 & 0xFFu; d5 = (x2 >> 8) & 0xFFu; d6 = (x2 >> 16) & 0xFFu; d7 = (x2 >> 24) & 0xFFu;
            d8 = x3 & 0xFFu; d9 = (x3 >> 8) & 0xFFu; d10 = (x3 >> 16) & 0xFFu; d11 = (x3 >> 24) & 0xFFu;
            d12 = x4 & 0xFFu; d13 = (x4 >> 8) & 0xFFu; d14 = (x4 >> 16) & 0xFFu; d15 = (x4 >> 24) & 0xFFu;
        }

        // Round 16: Round A
        const uint32_t *rt16 = tables + (16 * 16 * 256);
        const uint32_t *rk16 = subKeys + (16 * 4);
        uint32_t x1 = rt16[0 * 256 + d0]  ^ rt16[1 * 256 + d1]  ^ rt16[2 * 256 + d2]  ^ rt16[3 * 256 + d3]  ^ rk16[0];
        uint32_t x2 = rt16[4 * 256 + d4]  ^ rt16[5 * 256 + d5]  ^ rt16[6 * 256 + d6]  ^ rt16[7 * 256 + d7]  ^ rk16[1];
        uint32_t x3 = rt16[8 * 256 + d8]  ^ rt16[9 * 256 + d9]  ^ rt16[10 * 256 + d10] ^ rt16[11 * 256 + d11] ^ rk16[2];
        uint32_t x4 = rt16[12 * 256 + d12] ^ rt16[13 * 256 + d13] ^ rt16[14 * 256 + d14] ^ rt16[15 * 256 + d15] ^ rk16[3];

        p[0]  = static_cast<uint8_t>(x1 & 0xFFu);
        p[1]  = static_cast<uint8_t>((x1 >> 8) & 0xFFu);
        p[2]  = static_cast<uint8_t>((x1 >> 16) & 0xFFu);
        p[3]  = static_cast<uint8_t>((x1 >> 24) & 0xFFu);
        p[4]  = static_cast<uint8_t>(x2 & 0xFFu);
        p[5]  = static_cast<uint8_t>((x2 >> 8) & 0xFFu);
        p[6]  = static_cast<uint8_t>((x2 >> 16) & 0xFFu);
        p[7]  = static_cast<uint8_t>((x2 >> 24) & 0xFFu);
        p[8]  = static_cast<uint8_t>(x3 & 0xFFu);
        p[9]  = static_cast<uint8_t>((x3 >> 8) & 0xFFu);
        p[10] = static_cast<uint8_t>((x3 >> 16) & 0xFFu);
        p[11] = static_cast<uint8_t>((x3 >> 24) & 0xFFu);
        p[12] = static_cast<uint8_t>(x4 & 0xFFu);
        p[13] = static_cast<uint8_t>((x4 >> 8) & 0xFFu);
        p[14] = static_cast<uint8_t>((x4 >> 16) & 0xFFu);
        p[15] = static_cast<uint8_t>((x4 >> 24) & 0xFFu);
    }

    env->ReleaseIntArrayElements(tablesFlat, tblElems, JNI_ABORT);
    env->ReleaseIntArrayElements(subKeysFlat, keyElems, JNI_ABORT);
    env->ReleaseByteArrayElements(data, dataBytes, 0);
}

// ---------------------------------------------------------------------------
// JNI Kernel 4: In-place 16-round AES-256-ECB Decryption (RPF3 TOC)
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT void JNICALL
Java_com_sc_gtradio_media_core_Gen3NativeTurbo_nativeDecryptAesEcb16(
        JNIEnv *env,
        jclass /* clazz */,
        jbyteArray data,
        jint offset,
        jint length,
        jbyteArray key32) {
    if (!data || !key32 || offset < 0 || length < 16) return;
    jsize dataLen = env->GetArrayLength(data);
    if (offset + length > dataLen) return;
    if (env->GetArrayLength(key32) < 32) return;

    jbyte *keyBytes = env->GetByteArrayElements(key32, nullptr);
    if (!keyBytes) return;

    uint8_t roundKeys[240];
    aes256ExpandKey(reinterpret_cast<const uint8_t *>(keyBytes), roundKeys);
    env->ReleaseByteArrayElements(key32, keyBytes, JNI_ABORT);

    jbyte *dataBytes = env->GetByteArrayElements(data, nullptr);
    if (!dataBytes) return;

    uint8_t *raw = reinterpret_cast<uint8_t *>(dataBytes) + offset;
    const int numBlocks = length / 16;
    uint8_t block[16];

    for (int blk = 0; blk < numBlocks; ++blk) {
        uint8_t *p = raw + blk * 16;
        std::memcpy(block, p, 16);
        for (int iter = 0; iter < 16; ++iter) {
            aes256DecryptBlockOnce(block, roundKeys);
        }
        std::memcpy(p, block, 16);
    }

    env->ReleaseByteArrayElements(data, dataBytes, 0);
}
