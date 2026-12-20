package com.idea2realSoft.NPUAgent

/**
 * Thin bridge to the native QNN C API streaming ASR implementation (qnn_stream_jni.cpp).
 * The backend/system QNN .so are dlopen'd from [libDir] (app nativeLibraryDir).
 */
object QnnStreamJni {
    init {
        System.loadLibrary("qnn_stream_jni")
    }

    /** Probe one QNN context binary: dump graph + tensor metadata. Diagnostic only. */
    external fun probe(libDir: String, binPath: String): String

    /** Load the 3 context binaries + tokens, prepare caches. Returns diagnostics. */
    external fun init(libDir: String, modelDir: String): String

    /** Feed one 0.71s chunk of 16k mono float PCM. Returns JSON {partial,tokens,blank}. */
    external fun feed(pcm: FloatArray): String

    /** Flush current segment, return JSON {text}. */
    external fun flush(): String

    /** Reset all caches and decode state. */
    external fun reset()

    /** Release contexts/backend. */
    external fun close(): String

    /** Diagnostic: dump fbank features of one chunk. */
    external fun getFbank(pcm: FloatArray, frames: Int): String

    /** Diagnostic: execute joiner 3x with same input. */
    external fun diagJoiner(): String

    /** Diagnostic: feed external encoder_out + decoder_out to joiner. */
    external fun testJoinerExt(enc: FloatArray, dec: FloatArray): String

    /** Diagnostic: override fbank with external kaldi features (71*80), or null to disable. */
    external fun setExtFbank(fb: FloatArray?)

    /** Diagnostic: first chunk's encoder_out, 16*512 floats. */
    external fun dumpEncOut(): FloatArray
}
