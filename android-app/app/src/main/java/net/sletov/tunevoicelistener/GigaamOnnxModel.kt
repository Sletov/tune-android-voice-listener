package net.sletov.tunevoicelistener

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Shared GigaAM streaming ONNX model: mel frontend, streaming manifest, the four
 * ORT sessions (frontend / step / RNNT decoder / joint) and the SentencePiece
 * tokenizer.
 *
 * A single instance is owned by [RecognitionService] and shared by every audio
 * source. ORT sessions are thread-safe for concurrent `run()`, and
 * [MelFrontend.extract] / [SentencePieceTokenizer.decode] only touch immutable
 * state, so multiple source threads can run the same sessions in parallel. Each
 * source keeps its own streaming state in a [GigaamOnnxRecognizer], which avoids
 * loading the ~250 MB fp32 weights once per source (critical on low-RAM devices).
 *
 * Model directory contents come from export_mobile_onnx.py:
 *   mel_config.json, mel_filterbank.json, <prefix>.streaming.json,
 *   *_stream_frontend.onnx, *_stream_step.onnx, *_e2e_decoder.onnx,
 *   *_e2e_joint.onnx, *_e2e_tokenizer.model
 */
class GigaamOnnxModel(
    @Suppress("UNUSED_PARAMETER") context: Context,
    modelDir: File,
) : AutoCloseable {
    internal val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    // Big streaming graphs (frontend/step): parallel intra-op threads help.
    // Measured on Exynos 8890 (big.LITTLE 4x Mongoose + 4x A53): 4 threads
    // beat 8 (run 642ms vs 1500ms/step) — A53 workers gate the parallel
    // region, and with 4 the scheduler keeps them on the big cluster.
    private val opts: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(4)
        setInterOpNumThreads(1)
    }

    // RNNT predictor/joint graphs are tiny matmuls ([1,D,1] x [1,H,1] etc.):
    // thread-pool sync per run outweighs the compute, so run them single
    // threaded.
    private val smallOpts: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(1)
        setInterOpNumThreads(1)
    }

    internal val mel: MelFrontend
    internal val subsamplingFactor: Int
    internal val frameShiftMs: Int
    internal val encoderDim: Int
    internal val chunkSize: Int // encoder frames per streaming step (future context)
    internal val dynamicContext: Boolean
    internal val frontendStatesSpec: List<StateSpec>
    internal val encoderStatesSpec: List<StateSpec>
    internal val blankId: Int
    internal val predHidden: Int
    internal val predLayers: Int

    internal val frontendSession: OrtSession
    internal val stepSession: OrtSession
    internal val decoderSession: OrtSession
    internal val jointSession: OrtSession
    internal val tokenizer: SentencePieceTokenizer

    // Cached I/O name order (session.run input map must follow declared order;
    // re-listing names on every run added avoidable allocation/GC pressure).
    internal val frontendInNames: List<String>
    internal val frontendOutNames: List<String>
    internal val stepInNames: List<String>
    internal val stepOutNames: List<String>
    internal val decoderInNames: List<String>
    internal val decoderOutNames: List<String>
    internal val jointInNames: List<String>
    internal val jointOutNames: List<String>

    init {
        val melCfg = JSONObject(File(modelDir, "mel_config.json").readText())
        val fb = loadFilterbank(File(modelDir, "mel_filterbank.json"), melCfg.getInt("n_mels"))
        mel = MelFrontend(melCfg, fb)

        val prefix = melCfg.getString("model_prefix")
        val manifestFile = listOf(File(modelDir, "$prefix.streaming.json"), File(modelDir, "streaming.json"))
            .firstOrNull { it.exists() }
            ?: error("Streaming manifest not found in $modelDir")
        val manifest = JSONObject(manifestFile.readText())
        subsamplingFactor = manifest.getInt("subsampling_factor")
        frameShiftMs = manifest.getInt("frame_shift_ms")
        encoderDim = manifest.getInt("encoder_dim")
        chunkSize = manifest.getInt("future_context_ms") / frameShiftMs

        frontendStatesSpec = parseStateSpec(manifest.getJSONObject("frontend").getJSONArray("states"))
        encoderStatesSpec = parseStateSpec(manifest.getJSONArray("states"))

        frontendSession = env.createSession(
            File(modelDir, manifest.getJSONObject("frontend").getString("file")).absolutePath, opts
        )
        stepSession = env.createSession(
            File(modelDir, manifest.getJSONObject("step").getString("file")).absolutePath, opts
        )
        dynamicContext = stepSession.inputNames.contains("context_frames")

        val onnxFiles = modelDir.listFiles { f -> f.extension == "onnx" }?.map { it.name } ?: emptyList()
        val decoderName = onnxFiles.firstOrNull { it == "${prefix}_e2e_decoder.onnx" }
            ?: onnxFiles.firstOrNull { it.contains("_e2e_decoder") }
            ?: onnxFiles.firstOrNull { it.contains("decoder") && !it.contains("stream") }
            ?: error("RNNT decoder ONNX not found in $modelDir")
        val jointName = onnxFiles.firstOrNull { it == "${prefix}_e2e_joint.onnx" }
            ?: onnxFiles.firstOrNull { it.contains("_e2e_joint") }
            ?: onnxFiles.firstOrNull { it.contains("joint") && !it.contains("stream") }
            ?: error("RNNT joint ONNX not found in $modelDir")
        decoderSession = env.createSession(File(modelDir, decoderName).absolutePath, smallOpts)
        jointSession = env.createSession(File(modelDir, jointName).absolutePath, smallOpts)

        val tokFiles = modelDir.listFiles { f -> f.name.endsWith("tokenizer.model") }?.toList() ?: emptyList()
        val tokFile = tokFiles.firstOrNull { it.name == "${prefix}_e2e_tokenizer.model" }
            ?: tokFiles.firstOrNull { it.name.contains("_e2e_") }
            ?: tokFiles.firstOrNull()
            ?: error("Tokenizer model (*.model) not found in $modelDir")
        tokenizer = SentencePieceTokenizer(tokFile)

        blankId = tokenizer.size() // GigaAM: blank_id = len(tokenizer)
        val dims = inferRnntDims(decoderSession)
        predLayers = dims.first
        predHidden = dims.second

        frontendInNames = frontendSession.inputNames.toList()
        frontendOutNames = frontendSession.outputNames.toList()
        stepInNames = stepSession.inputNames.toList()
        stepOutNames = stepSession.outputNames.toList()
        decoderInNames = decoderSession.inputNames.toList()
        decoderOutNames = decoderSession.outputNames.toList()
        jointInNames = jointSession.inputNames.toList()
        jointOutNames = jointSession.outputNames.toList()
    }

    override fun close() {
        frontendSession.close()
        stepSession.close()
        decoderSession.close()
        jointSession.close()
        opts.close()
        smallOpts.close()
    }

    companion object {
        internal fun parseStateSpec(arr: JSONArray): List<StateSpec> {
            val out = ArrayList<StateSpec>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val shapeArr = o.getJSONArray("shape")
                val shape = LongArray(shapeArr.length()) { k -> shapeArr.getLong(k) }
                out.add(StateSpec(shape, o.optString("dtype", "float32")))
            }
            return out
        }

        private fun loadFilterbank(file: File, nMels: Int): Array<FloatArray> {
            val arr = JSONArray(file.readText().trim()) // [nFreqs, nMels]
            val nFreqs = arr.length()
            val out = Array(nMels) { FloatArray(nFreqs) }
            for (f in 0 until nFreqs) {
                val row = arr.getJSONArray(f)
                for (m in 0 until nMels) out[m][f] = row.getDouble(m).toFloat()
            }
            return out
        }

        private fun inferRnntDims(session: OrtSession): Pair<Int, Int> {
            val hi = session.inputInfo["hi"]?.info as? TensorInfo
            val dec = session.outputInfo["dec"]?.info as? TensorInfo
            val layers = hi?.shape?.getOrNull(0)?.toInt()?.takeIf { it > 0 } ?: 1
            val hidden = (dec?.shape?.getOrNull(2) ?: hi?.shape?.getOrNull(2))?.toInt()?.takeIf { it > 0 } ?: 640
            return layers to hidden
        }
    }
}

/** Immutable tensor shape/dtype descriptor from the streaming manifest. */
data class StateSpec(val shape: LongArray, val dtype: String)
