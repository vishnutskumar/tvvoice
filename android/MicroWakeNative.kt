package local.tvvoice

/**
 * Low-level JNI bridge to libmww_jni.so (pymicro-features C++ frontend + LiteRT 1.4.2 C API).
 * Thread-confined per handle: callers must invoke feed/reset/close on the owning thread.
 * All native methods use @JvmStatic so JNI symbol resolution matches local.tvvoice.MicroWakeNative.
 */
internal object MicroWakeNative {
    init {
        System.loadLibrary("tensorflowlite_jni")
        System.loadLibrary("mww_jni")
    }

    @JvmStatic
    external fun nativeCreate(modelPath: String, slidingWindowSize: Int): Long

    @JvmStatic
    external fun nativeFeed(
        handle: Long,
        pcm16Le: ByteArray,
        offset: Int,
        length: Int,
        outMaxProb: FloatArray?,
        outSampleOffset: IntArray?
    ): Float

    @JvmStatic
    external fun nativeReset(handle: Long)

    @JvmStatic
    external fun nativeResetModelOnly(handle: Long)

    @JvmStatic
    external fun nativeClose(handle: Long)
}
