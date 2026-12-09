package com.idea2realSoft.NPUAgent

/** JNI bridge to llama.cpp's llama-server (see app/src/main/cpp/llama_android.cpp). Used only in the ":llm" process. */
object NativeBridge {
    init { System.loadLibrary("local_llm_android") }

    external fun startServer(
        modelPath: String,
        mmprojPath: String,
        contextSize: Int,
        modelId: String,
        port: Int,
        nativeLibDir: String,
        powerMode: String
    ): Boolean

    /** HTP power mode actually applied to the running server ("balanced"/"burst"). */
    external fun currentPowerMode(): String

    external fun stopServer()
    external fun isRunning(): Boolean
    external fun exitCode(): Int

    /** Detailed reason for a failed startServer() (e.g. port still bound); empty when none. */
    external fun lastStartError(): String?
}
