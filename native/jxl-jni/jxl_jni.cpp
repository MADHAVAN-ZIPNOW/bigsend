// BigSend: lossless JPEG <-> JPEG XL via libjxl. Two entry points, no state.
//   encodeJpeg(jpeg, effort)             -> .jxl bytes (container with JPEG reconstruction data), or null
//   decodeToJpeg(jxl, maxOut, maxPixels) -> the EXACT original JPEG bytes, or null (never more than maxOut bytes)
#include <jni.h>
#include <jxl/decode.h>
#include <jxl/encode.h>
#include <algorithm>
#include <cstdint>
#include <vector>

namespace {

jbyteArray ToJava(JNIEnv* env, const uint8_t* p, size_t n) {
  jbyteArray out = env->NewByteArray(static_cast<jsize>(n));
  if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(p));
  return out;
}

struct EncGuard { JxlEncoder* e; ~EncGuard() { if (e) JxlEncoderDestroy(e); } };
struct DecGuard { JxlDecoder* d; ~DecGuard() { if (d) JxlDecoderDestroy(d); } };

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_bigsend_app_compress_JxlNative_encodeJpeg(JNIEnv* env, jclass, jbyteArray jpeg, jint effort) {
  const jsize n = env->GetArrayLength(jpeg);
  if (n <= 0) return nullptr;
  std::vector<uint8_t> src(static_cast<size_t>(n));
  env->GetByteArrayRegion(jpeg, 0, n, reinterpret_cast<jbyte*>(src.data()));

  EncGuard g{JxlEncoderCreate(nullptr)};
  if (!g.e) return nullptr;
  if (JxlEncoderUseContainer(g.e, JXL_TRUE) != JXL_ENC_SUCCESS) return nullptr;
  if (JxlEncoderStoreJPEGMetadata(g.e, JXL_TRUE) != JXL_ENC_SUCCESS) return nullptr;
  JxlEncoderFrameSettings* fs = JxlEncoderFrameSettingsCreate(g.e, nullptr);
  if (!fs) return nullptr;
  JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, std::clamp<int>(effort, 1, 9));
  // Fails for anything that isn't a JPEG libjxl can reconstruct bit-exactly (truncated, odd markers, ...).
  if (JxlEncoderAddJPEGFrame(fs, src.data(), src.size()) != JXL_ENC_SUCCESS) return nullptr;
  JxlEncoderCloseInput(g.e);

  std::vector<uint8_t> out(src.size() / 2 + 4096);
  uint8_t* next = out.data();
  size_t avail = out.size();
  JxlEncoderStatus st;
  while ((st = JxlEncoderProcessOutput(g.e, &next, &avail)) == JXL_ENC_NEED_MORE_OUTPUT) {
    const size_t used = static_cast<size_t>(next - out.data());
    out.resize(out.size() * 2);
    next = out.data() + used;
    avail = out.size() - used;
  }
  if (st != JXL_ENC_SUCCESS) return nullptr;
  return ToJava(env, out.data(), static_cast<size_t>(next - out.data()));
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_bigsend_app_compress_JxlNative_decodeToJpeg(JNIEnv* env, jclass, jbyteArray jxl, jlong maxOut, jlong maxPixels) {
  const jsize n = env->GetArrayLength(jxl);
  if (n <= 0 || maxOut <= 0) return nullptr;
  std::vector<uint8_t> in(static_cast<size_t>(n));
  env->GetByteArrayRegion(jxl, 0, n, reinterpret_cast<jbyte*>(in.data()));

  DecGuard g{JxlDecoderCreate(nullptr)};
  if (!g.d) return nullptr;
  if (JxlDecoderSubscribeEvents(g.d, JXL_DEC_BASIC_INFO | JXL_DEC_JPEG_RECONSTRUCTION | JXL_DEC_FULL_IMAGE) != JXL_DEC_SUCCESS) return nullptr;
  if (JxlDecoderSetInput(g.d, in.data(), in.size()) != JXL_DEC_SUCCESS) return nullptr;
  JxlDecoderCloseInput(g.d);

  const size_t cap = static_cast<size_t>(maxOut);   // hard ceiling: the size the sender declared
  std::vector<uint8_t> jpeg;
  size_t start = 0;                                  // the current output window is jpeg[start, jpeg.size())
  size_t finalSize = 0;
  bool haveJpeg = false, gotFull = false;

  for (;;) {
    switch (JxlDecoderProcessInput(g.d)) {
      case JXL_DEC_BASIC_INFO: {
        JxlBasicInfo bi;
        if (JxlDecoderGetBasicInfo(g.d, &bi) != JXL_DEC_SUCCESS) return nullptr;
        // decompression-bomb guard: refuse absurd dimensions before anything big is allocated
        if (static_cast<uint64_t>(bi.xsize) * static_cast<uint64_t>(bi.ysize) > static_cast<uint64_t>(maxPixels)) return nullptr;
        break;
      }
      case JXL_DEC_JPEG_RECONSTRUCTION:
        haveJpeg = true;
        jpeg.resize(std::min<size_t>(cap, std::max<size_t>(64 * 1024, in.size() * 2)));
        if (JxlDecoderSetJPEGBuffer(g.d, jpeg.data(), jpeg.size()) != JXL_DEC_SUCCESS) return nullptr;
        break;
      case JXL_DEC_JPEG_NEED_MORE_OUTPUT: {
        const size_t left = JxlDecoderReleaseJPEGBuffer(g.d);
        start += (jpeg.size() - start) - left;          // bytes the decoder wrote into this window
        if (start >= cap) return nullptr;               // would exceed the declared size: refuse
        const size_t before = jpeg.size();
        jpeg.resize(std::min<size_t>(cap, std::max<size_t>(jpeg.size() * 2, start + 64 * 1024)));
        if (jpeg.size() <= before) return nullptr;      // already at the cap and the decoder still wants more room: refuse (no endless loop)
        if (JxlDecoderSetJPEGBuffer(g.d, jpeg.data() + start, jpeg.size() - start) != JXL_DEC_SUCCESS) return nullptr;
        break;
      }
      case JXL_DEC_FULL_IMAGE: {
        if (!haveJpeg) return nullptr;
        const size_t left = JxlDecoderReleaseJPEGBuffer(g.d);
        finalSize = start + ((jpeg.size() - start) - left);
        gotFull = true;
        break;
      }
      case JXL_DEC_SUCCESS:
        if (!haveJpeg || !gotFull || finalSize == 0 || finalSize > cap) return nullptr;
        return ToJava(env, jpeg.data(), finalSize);
      default:
        return nullptr;   // ERROR, NEED_MORE_INPUT, or NEED_IMAGE_OUT_BUFFER (= not a JPEG-reconstruction file)
    }
  }
}
