package com.idea2realSoft.NPUAgent

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Picks the correct QNN HTP runtime + context-binary model for the device's SoC.
 *
 * A QNN `model.bin` is both **SoC-specific** and **QNN-SDK-specific** (verified against the
 * sherpa-onnx QNN docs): a binary built for SM8850 cannot run on SM8750 or older chips. This
 * object detects `ro.soc.model`, maps it to the HTP architecture (which selects
 * `libQnnHtpVxxSkel.so` / `Stub.so`), and points ASR at the matching per-chip model directory.
 *
 * All HTP skel/stub variants ship in jniLibs/arm64-v8a, so `libQnnHtp.so` itself resolves the
 * right one via ADSP_LIBRARY_PATH. What must be selected in code is the **model directory**.
 */
internal object QnnPlatform {
    private const val TAG = "NPUAgent-QnnPlatform"

    /** SoC model -> Hexagon HTP architecture generation. */
    private val SOC_TO_HTP = linkedMapOf(
        "SM8850" to "V81",  // Snapdragon 8 Elite Gen 5
        "SM8750" to "V79",  // Snapdragon 8 Elite
        "SM8650" to "V75",  // Snapdragon 8 Gen 3
        "SM8550" to "V73",  // Snapdragon 8 Gen 2
        "SM8475" to "V69",  // Snapdragon 8+ Gen 1
        "SM8450" to "V69",  // Snapdragon 8 Gen 1
        "SM8350" to "V68",  // Snapdragon 888
    )

    private val SOC_NAME = mapOf(
        "SM8850" to "Snapdragon 8 Elite Gen 5",
        "SM8750" to "Snapdragon 8 Elite",
        "SM8650" to "Snapdragon 8 Gen 3",
        "SM8550" to "Snapdragon 8 Gen 2",
        "SM8475" to "Snapdragon 8+ Gen 1",
        "SM8450" to "Snapdragon 8 Gen 1",
        "SM8350" to "Snapdragon 888",
    )

    private const val MODEL_BASE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary/"
    private const val SENSEVOICE_TPL =
        "sherpa-onnx-qnn-%s-binary-30-seconds-sense-voice-zh-en-ja-ko-yue-2024-07-17-int8.tar.bz2"
    private const val ZIPFORMER_TPL =
        "sherpa-onnx-qnn-%s-binary-5-seconds-zipformer-ctc-zh-2025-07-03-int8.tar.bz2"

    private val SOC_RE = Regex("SM[0-9]{4}")

    /** Read a system property via hidden SystemProperties API (used on API < 31 too). */
    private fun sysProp(key: String): String = try {
        val c = Class.forName("android.os.SystemProperties")
        val m = c.getDeclaredMethod("get", String::class.java)
        m.isAccessible = true
        (m.invoke(null, key) as? String) ?: ""
    } catch (e: Throwable) {
        ""
    }

    /** Normalized SoC id, e.g. "SM8850". Handles values like "SM8750-AC". */
    fun socModel(): String {
        var raw = ""
        try {
            if (Build.VERSION.SDK_INT >= 31) raw = Build.SOC_MODEL.orEmpty()
        } catch (_: Throwable) { }
        if (raw.isBlank()) raw = sysProp("ro.soc.model")
        if (raw.isBlank()) raw = sysProp("ro.hardware.chipname")
        if (raw.isBlank()) raw = sysProp("ro.board.platform")
        raw = raw.trim().uppercase(Locale.US)
        return SOC_RE.find(raw)?.value ?: raw
    }

    fun htpArch(soc: String = socModel()): String = SOC_TO_HTP[soc] ?: ""
    fun isSupportedSoc(soc: String = socModel()): Boolean = SOC_TO_HTP.containsKey(soc)
    fun socName(soc: String = socModel()): String = SOC_NAME[soc] ?: soc.ifBlank { "未知芯片" }

    /** Legacy (pre-chip-awareness) directory name for a variant. */
    fun legacyName(variant: String): String =
        if (variant == "sensevoice") "qnn_sensevoice" else "qnn"

    /** Preferred per-chip model directory, e.g. "qnn_sensevoice_SM8750". */
    fun modelDirName(variant: String, soc: String = socModel()): String {
        val legacy = legacyName(variant)
        if (soc.isBlank() || !SOC_TO_HTP.containsKey(soc)) return legacy
        return "${legacy}_$soc"
    }

    /**
     * Directories to look for, in priority order: the SoC-specific one first, then the legacy
     * shared directory for backward compatibility (an existing SM8850 install already has the
     * model in `qnn_sensevoice/`). Never reorder — the first existing one wins.
     */
    fun modelDirCandidates(variant: String, soc: String = socModel()): List<String> {
        val legacy = legacyName(variant)
        val specific = modelDirName(variant, soc)
        return if (specific == legacy) listOf(legacy) else listOf(specific, legacy)
    }

    /** Exact download page asset name for this chip + variant. */
    fun downloadAsset(variant: String, soc: String = socModel()): String {
        val s = if (soc.isBlank()) "SM8850" else soc
        return String.format(
            Locale.US,
            if (variant == "sensevoice") SENSEVOICE_TPL else ZIPFORMER_TPL,
            s,
        )
    }

    fun downloadUrl(variant: String, soc: String = socModel()): String =
        MODEL_BASE_URL + downloadAsset(variant, soc)

    /** True when this SoC's HTP skel/stub were packaged into nativeLibraryDir. */
    fun skelReady(context: Context, soc: String = socModel()): Boolean {
        val htp = htpArch(soc)
        if (htp.isBlank()) return false
        val dir = File(context.applicationInfo.nativeLibraryDir)
        return File(dir, "libQnnHtp${htp}Skel.so").exists() &&
            File(dir, "libQnnHtp${htp}Stub.so").exists()
    }

    /** Static platform info (no filesystem access). */
    fun statusJson(context: Context, socOverride: String? = null): JSONObject {
        val soc = socOverride ?: socModel()
        return JSONObject()
            .put("soc", soc)
            .put("soc_name", socName(soc))
            .put("htp_arch", htpArch(soc))
            .put("soc_supported", isSupportedSoc(soc))
            .put("skel_ready", skelReady(context, soc))
            .put("model_dir_sensevoice", modelDirName("sensevoice", soc))
            .put("model_dir_zipformer", modelDirName("zipformer", soc))
            .put("download_sensevoice", downloadAsset("sensevoice", soc))
            .put("download_zipformer", downloadAsset("zipformer", soc))
    }

    /** Diagnostic helper: probe mapping for any SoC string without inference (CDP bridge). */
    fun probe(soc: String): JSONObject = JSONObject()
        .put("soc", soc.trim().uppercase(Locale.US))
        .put("htp_arch", htpArch(soc.trim().uppercase(Locale.US)))
        .put("supported", isSupportedSoc(soc.trim().uppercase(Locale.US)))
        .put("model_dir_sensevoice", modelDirName("sensevoice", soc.trim().uppercase(Locale.US)))
        .put("model_dir_zipformer", modelDirName("zipformer", soc.trim().uppercase(Locale.US)))
        .put("download_sensevoice", downloadAsset("sensevoice", soc.trim().uppercase(Locale.US)))
        .put("download_url", downloadUrl("sensevoice", soc.trim().uppercase(Locale.US)))

    init {
        Log.i(TAG, "detected soc=${socModel()} htp=${htpArch()} (${socName()})")
    }
}
