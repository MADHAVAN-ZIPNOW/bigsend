package com.bigsend.app.compress

/** JNI bridge to libjxl (native/jxl-jni). Loaded lazily; [available] is false if the library isn't packaged for this CPU. */
class JxlNative private constructor() {
    companion object : JpegRecompressor {
        private val loaded: Boolean = try { System.loadLibrary("bigsend_jxl"); true } catch (e: Throwable) { false }
        override val available get() = loaded

        @JvmStatic private external fun encodeJpeg(jpeg: ByteArray, effort: Int): ByteArray?
        @JvmStatic private external fun decodeToJpeg(jxl: ByteArray, maxOut: Long, maxPixels: Long): ByteArray?

        override fun encode(jpeg: ByteArray): ByteArray? = if (loaded) encodeJpeg(jpeg, 7) else null
        override fun decode(jxl: ByteArray, maxOut: Int, maxPixels: Long): ByteArray? =
            if (loaded) decodeToJpeg(jxl, maxOut.toLong(), maxPixels) else null
    }
}
