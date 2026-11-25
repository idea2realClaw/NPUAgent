package com.qualcomm.localllmtest

internal class NativeBridge {
    init {
        System.loadLibrary("local_llm_android")
    }

    external fun startServer(modelPath: String, mmprojPath: String, contextSize: Int, modelId: String): Boolean
    external fun stopServer()
    external fun isRunning(): Boolean
}
