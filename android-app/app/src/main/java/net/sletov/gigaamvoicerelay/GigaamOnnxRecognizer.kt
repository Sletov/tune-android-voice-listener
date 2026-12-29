package net.sletov.gigaamvoicerelay

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.max

/**
 * Offline streaming recognizer using GigaAM's streaming ONNX export:
 *   frontend.onnx -> step.onnx -> RNNT decoder/joint (e2e head)
 *
 * Mirrors GigaAM's gigaam/onnx_utils.py (_Encoder.forward_many, _Predictor, _Joint)
 * and gigaam/decoding.py (RNNTGreedyDecoding) for batch=1 CPU decoding.
 *
 * ONNX inputs/outputs are bound in the exact order declared by the exported graphs,
 * matching GigaAM's Python runtime (_build_inputs / _run).
 *
 * Model directory contents come from export_mobile_onnx.py:
 *   mel_config.json, mel_filterbank.json, <prefix>.streaming.json,
 *   *_stream_frontend.onnx, *_stream_step.onnx, *_e2e_decoder.onnx,
 *   *_e2e_joint.onnx, *_e2e_tokenizer.model
 */
class GigaamOnnxRecognizer(
    @Suppress("UNUSED_PARAMETER") context: Context,
    modelDir: File,
) : AutoCloseable {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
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

    // Cached I/O name order (session.run input map must follow declared order;
    // re-listing names on every run added avoidable allocation/GC pressure).
    private lateinit var frontendInNames: List<String>
    private lateinit var frontendOutNames: List<String>
    private lateinit var stepInNames: List<String>
    private lateinit var stepOutNames: List<String>
    private lateinit var decoderInNames: List<String>
    private lateinit var decoderOutNames: List<String>
    private lateinit var jointInNames: List<String>
    private lateinit var jointOutNames: List<String>

    // Per-phase perf counters (nanoseconds), drained by takePerf() into the
    // read loop's periodic diagnostics line.
    private var melNs = 0L
    private var frontNs = 0L
    private var stepNs = 0L
    private var stepRunNs = 0L // pure ORT run inside the step phase (excl. tensor copies)
    private var decodeNs = 0L
    private var stepCount = 0L

    private val mel: MelFrontend
    private val frontendSession: OrtSession
    private val stepSession: OrtSession
    private val decoderSession: OrtSession
    private val jointSession: OrtSession
    private val tokenizer: SentencePieceTokenizer

    private val subsamplingFactor: Int
    private val frameShiftMs: Int
    private val chunkSize: Int // encoder frames per streaming step (future context)
    private val encoderDim: Int
    private val dynamicContext: Boolean
    private val frontendStatesSpec: List<StateSpec>
    private val encoderStatesSpec: List<StateSpec>
    private val blankId: Int
    private val predHidden: Int
    private val predLayers: Int
    private val maxSymbolsPerFrame = 10

    // per-source streaming state
    private var pendingSamples: FloatArray = FloatArray(0)
    private var featureBuffer: Array<FloatArray> // [nMels][T]
    private var frontStates: List<OrtTensorLike>
    private var encStates: List<OrtTensorLike>
    private var position: Long = 0
    private var valid: Long = 0 // next_cache_valid

    // RNNT prediction network state (blank frames leave prediction unchanged)
    private var prevToken: Int
    private var h: Array<FloatArray> // [layers, hidden]
    private var c: Array<FloatArray>
    private var prediction: FloatArray? = null
    private val emittedTokens = ArrayList<Int>()
    private var publishedText = ""

    data class StateSpec(val shape: LongArray, val dtype: String)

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

        frontStates = frontendStatesSpec.map { zeroLike(it) }
        encStates = encoderStatesSpec.map { zeroLike(it) }
        featureBuffer = Array(mel.nMels) { FloatArray(0) }
        prevToken = blankId
        h = Array(predLayers) { FloatArray(predHidden) }
        c = Array(predLayers) { FloatArray(predHidden) }

        frontendInNames = frontendSession.inputNames.toList()
        frontendOutNames = frontendSession.outputNames.toList()
        stepInNames = stepSession.inputNames.toList()
        stepOutNames = stepSession.outputNames.toList()
        decoderInNames = decoderSession.inputNames.toList()
        decoderOutNames = decoderSession.outputNames.toList()
        jointInNames = jointSession.inputNames.toList()
        jointOutNames = jointSession.outputNames.toList()
    }

    /**
     * Per-phase processing cost since the previous call (mel frontend,
     * frontend.onnx, step.onnx, RNNT decode) plus the number of encoder
     * steps. Consumed by the read loop's periodic diagnostics line.
     */
    fun takePerf(): String {
        // ns / 1_000_000 = milliseconds (the old "us" label was wrong by 1000x)
        val s = "mel=${melNs / 1_000_000}ms front=${frontNs / 1_000_000}ms " +
            "step=${stepNs / 1_000_000}ms(run=${stepRunNs / 1_000_000}ms) " +
            "decode=${decodeNs / 1_000_000}ms steps=$stepCount"
        melNs = 0; frontNs = 0; stepNs = 0; stepRunNs = 0; decodeNs = 0; stepCount = 0
        return s
    }

    /** Feed PCM s16le mono 16k bytes. Returns newly recognized text (may be empty). */
    @Synchronized
    fun acceptPcm(pcm: ByteArray, length: Int = pcm.size): String {
        val frames = length / 2
        val floats = FloatArray(frames)
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xff
            val hi = pcm[i + 1].toInt()
            floats[i / 2] = (((hi shl 8) or lo).toShort()) / 32768f
            i += 2
        }
        return acceptAudio(floats)
    }

    /** Feed mono float32 audio. Returns only text newly published since the previous call. */
    @Synchronized
    fun acceptAudio(audio: FloatArray): String {
        if (audio.isEmpty()) return ""
        // perf-diag: per-chunk wall-clock vs sum of phase timers + heap delta,
        // to locate non-ORT time (GC / tensor copies) on slow devices.
        val tWall = System.nanoTime()
        val m0 = melNs; val f0 = frontNs; val s0 = stepNs; val d0 = decodeNs; val c0 = stepCount
        val rt = Runtime.getRuntime()
        val heap0 = rt.totalMemory() - rt.freeMemory()
        val result = acceptAudioInner(audio)
        val wallNs = System.nanoTime() - tWall
        val dSteps = stepCount - c0
        if (dSteps > 0) {
            val heap1 = rt.totalMemory() - rt.freeMemory()
            val partsNs = (melNs - m0) + (frontNs - f0) + (stepNs - s0) + (decodeNs - d0)
            // NOTE: the whole concatenation must be wrapped in parentheses —
            // `.format` binds tighter than `+`, so without them it would apply
            // to the second literal only and throw IllegalFormatConversionException.
            DiagLog.log(
                ("chunk: wall=%.1fms mel=%.2f front=%.2f step=%.2f decode=%.2f " +
                    "gap=%.1fms steps=%d heap=%dK->%dK").format(
                    wallNs / 1_000_000.0,
                    (melNs - m0) / 1_000_000.0,
                    (frontNs - f0) / 1_000_000.0,
                    (stepNs - s0) / 1_000_000.0,
                    (decodeNs - d0) / 1_000_000.0,
                    (wallNs - partsNs) / 1_000_000.0,
                    dSteps,
                    heap0 / 1024,
                    heap1 / 1024,
                )
            )
        }
        return result
    }

    private fun acceptAudioInner(audio: FloatArray): String {
        pendingSamples = concat(pendingSamples, audio)
        // GigaAMStreaming._features(): consume only samples belonging to complete mel frames
        val count = if (pendingSamples.size >= mel.nFft)
            (pendingSamples.size - mel.nFft) / mel.hopLength + 1
        else 0
        if (count <= 0) return ""
        val consume = (count - 1) * mel.hopLength + mel.nFft
        val tMel = System.nanoTime()
        val feats = mel.extract(pendingSamples.copyOfRange(0, consume))
        melNs += System.nanoTime() - tMel
        pendingSamples = pendingSamples.copyOfRange(consume, pendingSamples.size)
        if (feats.isEmpty() || feats[0].isEmpty()) return ""
        appendFeatures(feats)
        return drainReady(final = false)
    }

    /** Finalize the current utterance, publish remaining text and reset streaming state. */
    @Synchronized
    fun flush(): String {
        DiagLog.vlog("rec.flush: pending=${pendingSamples.size}")
        if (pendingSamples.isNotEmpty()) {
            val feats = mel.extract(pendingSamples)
            pendingSamples = FloatArray(0)
            if (feats.isNotEmpty() && feats[0].isNotEmpty()) appendFeatures(feats)
        }
        val text = drainReady(final = true)
        DiagLog.vlog("rec.flush: drained, textLen=${text.length}")
        resetState()
        return text
    }

    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }

    private fun appendFeatures(feats: Array<FloatArray>) {
        val n = feats[0].size
        featureBuffer = Array(mel.nMels) { m ->
            val old = featureBuffer[m]
            FloatArray(old.size + n).also {
                System.arraycopy(old, 0, it, 0, old.size)
                System.arraycopy(feats[m], 0, it, old.size, n)
            }
        }
    }

    private fun drainReady(final: Boolean): String {
        val sb = StringBuilder()
        val melFramesPerStep = subsamplingFactor * chunkSize
        if (melFramesPerStep <= 0) error("Invalid streaming context: $chunkSize frames")
        while (true) {
            val total = featureBuffer[0].size
            val ready = if (final) {
                if (total == 0) break
                // Match Python _Encoder.forward_many: pad final packet to a multiple of melFramesPerStep
                ((total + melFramesPerStep - 1) / melFramesPerStep) * melFramesPerStep
            } else {
                (total / melFramesPerStep) * melFramesPerStep
            }
            if (ready <= 0) break
            val chunk = Array(mel.nMels) { m ->
                if (ready <= total) {
                    featureBuffer[m].copyOfRange(0, ready)
                } else {
                    val padded = FloatArray(ready)
                    System.arraycopy(featureBuffer[m], 0, padded, 0, total)
                    padded
                }
            }
            featureBuffer = Array(mel.nMels) { m ->
                if (ready < total) featureBuffer[m].copyOfRange(ready, total) else FloatArray(0)
            }
            // Python _Encoder.forward_many: the mel tensor is zero-padded to a
            // multiple of melFramesPerStep, but feature_lengths carries the ACTUAL
            // frame count so padded frames are ignored downstream.
            sb.append(runStep(chunk, ready, if (final) total else ready))
            if (!final) break
        }
        return sb.toString()
    }

    /** Run frontend.onnx + step.onnx on one mel chunk and decode new RNNT tokens. */
    private fun runStep(melChunk: Array<FloatArray>, melFrames: Int, actualFrames: Int): String {
        DiagLog.vlog("runStep: melFrames=$melFrames actual=$actualFrames")
        val resources = Resources()
        try {
            val nMels = mel.nMels
            val flat = FloatArray(nMels * melFrames)
            for (m in 0 until nMels) System.arraycopy(melChunk[m], 0, flat, m * melFrames, melFrames)

            val features = resources.keep(OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, nMels.toLong(), melFrames.toLong())))
            val melLengths = resources.keep(longTensor(longArrayOf(actualFrames.toLong())))

            // ---- frontend.onnx ----
            // inputs:  features, feature_lengths, front_0, ...
            // outputs: pre_encoded, encoded_lengths, next_front_0, ...
            val tFront = System.nanoTime()
            val fValues = ArrayList<OnnxTensor>(2 + frontStates.size)
            fValues.add(features)
            fValues.add(melLengths)
            for (st in frontStates) fValues.add(resources.keep(st.toTensor(env)))
            DiagLog.vlog("runStep: frontend run")
            val fRes = resources.keep(runOrdered(frontendSession, frontendInNames, fValues))
            val fOut = orderedValues(frontendOutNames, fRes)
            frontNs += System.nanoTime() - tFront
            DiagLog.vlog("runStep: frontend done")
            check(fOut.size >= 2 + frontStates.size) { "Unexpected frontend outputs: ${fOut.size}" }
            val preEncoded = floatLike(fOut[0] as OnnxTensor)
            val encLengths = resources.keep(longTensor(longArrayFrom(fOut[1] as OnnxTensor)))
            frontStates = fOut.drop(2).map { floatLike(it as OnnxTensor) }

            // ---- step.onnx ----
            // inputs:  features(pre_encoded), feature_lengths(encoded_lengths),
            //          [context_frames], position, cache_valid, cache_0, ...
            // outputs: encoded, encoded_lengths, next_position, next_cache_valid, next_cache_0, ...
            val tStep = System.nanoTime()
            val sValues = ArrayList<OnnxTensor>(6 + encStates.size)
            sValues.add(resources.keep(preEncoded.toTensor(env)))
            sValues.add(encLengths)
            if (dynamicContext) sValues.add(resources.keep(longTensor(longArrayOf(chunkSize.toLong()))))
            sValues.add(resources.keep(longTensor(longArrayOf(position))))
            sValues.add(resources.keep(longTensor(longArrayOf(valid))))
            for (st in encStates) sValues.add(resources.keep(st.toTensor(env)))
            DiagLog.vlog("runStep: step run")
            val tRun = System.nanoTime()
            val sRes = resources.keep(runOrdered(stepSession, stepInNames, sValues))
            val sOut = orderedValues(stepOutNames, sRes)
            stepRunNs += System.nanoTime() - tRun
            check(sOut.size >= 4 + encStates.size) { "Unexpected step outputs: ${sOut.size}" }

            val encoded = floatLike(sOut[0] as OnnxTensor) // [1, encoderDim, T]
            val validFrames = (sOut[1] as OnnxTensor).longBuffer.get(0).toInt()
            position = (sOut[2] as OnnxTensor).longBuffer.get(0)
            valid = (sOut[3] as OnnxTensor).longBuffer.get(0)
            // Reuse the state FloatArray buffers across steps instead of
            // allocating fresh ones: the consolidated step graph moves ~4MB of
            // cache per run, and that per-step churn triggers expensive GC on
            // low-memory devices (MEIZU/Android 7). Shapes are stable at
            // runtime; a size mismatch falls back to a fresh allocation.
            val stepOuts = sOut.drop(4)
            val oldEnc = encStates
            encStates = if (stepOuts.size == oldEnc.size) {
                stepOuts.mapIndexed { i, v ->
                    val t = v as OnnxTensor
                    val info = t.info as TensorInfo
                    val cur = oldEnc[i]
                    if (cur.data.size == info.numElements.toInt()) {
                        t.floatBuffer.get(cur.data)
                        OrtTensorLike(info.shape.copyOf(), cur.data)
                    } else {
                        floatLike(t)
                    }
                }
            } else {
                stepOuts.map { floatLike(it as OnnxTensor) }
            }
            // step phase = input tensor copies + ORT run + output copies
            stepNs += System.nanoTime() - tStep
            DiagLog.vlog("runStep: step done valid=$validFrames pos=$position")

            val tEnc = minOf(encoded.depth(), maxOf(0, validFrames))
            if (tEnc <= 0) return ""
            val tDecode = System.nanoTime()
            DiagLog.vlog("runStep: decode start tEnc=$tEnc d=${encoded.channels()}")
            val text = decodeRnntGreedy(resources, encoded.data, encoded.channels(), tEnc)
            decodeNs += System.nanoTime() - tDecode
            stepCount++
            DiagLog.vlog("runStep done: tEnc=$tEnc textLen=${text.length}")
            return text
        } finally {
            resources.close()
        }
    }

    /** RNN-T greedy decode, matching GigaAM decoding.RNNTGreedyDecoding. */
    private fun decodeRnntGreedy(resources: Resources, encoded: FloatArray, d: Int, t: Int): String {
        val sb = StringBuilder()
        var frame = 0
        var repeats = 0
        while (frame < t) {
            if (prediction == null) {
                val (pred, newH, newC) = runPredictor(resources, prevToken)
                prediction = pred
                h = newH
                c = newC
            }
            val logits = runJoint(resources, encoded, d, t, frame, prediction!!)
            var best = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (i in logits.indices) {
                if (logits[i] > bestVal) { bestVal = logits[i]; best = i }
            }
            if (best == blankId || best >= tokenizer.size()) {
                frame++
                repeats = 0
                continue
            }
            emittedTokens.add(best)
            prevToken = best
            prediction = null // predictor advances only on non-blank labels
            repeats++
            sb.append(publishNewText())
            if (repeats >= maxSymbolsPerFrame) {
                frame++
                repeats = 0
            }
        }
        return sb.toString()
    }

    private fun publishNewText(): String {
        val full = tokenizer.decode(emittedTokens).trimEnd('\ufffd')
        if (full.length > publishedText.length) {
            val delta = full.substring(publishedText.length)
            publishedText = full
            return delta
        }
        return ""
    }

    // decoder.onnx inputs:  x, hi, ci  ->  outputs: dec, ho, co
    private fun runPredictor(resources: Resources, token: Int): Triple<FloatArray, Array<FloatArray>, Array<FloatArray>> {
        val x = resources.keep(OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(token.toLong())), longArrayOf(1, 1)))
        val hi = resources.keep(tensorFrom2D(env, h, predLayers, predHidden))
        val ci = resources.keep(tensorFrom2D(env, c, predLayers, predHidden))
        val res = resources.keep(runOrdered(decoderSession, decoderInNames, listOf(x, hi, ci)))
        val outs = orderedValues(decoderOutNames, res)
        check(outs.size >= 3) { "Unexpected decoder outputs: ${outs.size}" }
        val predArr = floatLike(outs[0] as OnnxTensor).data
        val newH = to2D(floatLike(outs[1] as OnnxTensor), predLayers, predHidden)
        val newC = to2D(floatLike(outs[2] as OnnxTensor), predLayers, predHidden)
        return Triple(predArr, newH, newC)
    }

    // joint.onnx inputs: enc [1, D, 1], dec [1, H, 1] -> output: joint [1, 1, vocab+1]
    private fun runJoint(resources: Resources, encoded: FloatArray, d: Int, t: Int, frame: Int, pred: FloatArray): FloatArray {
        val frameData = FloatArray(d)
        for (i in 0 until d) frameData[i] = encoded[i * t + frame]
        val encT = resources.keep(OnnxTensor.createTensor(env, FloatBuffer.wrap(frameData), longArrayOf(1, d.toLong(), 1)))
        val predT = resources.keep(OnnxTensor.createTensor(env, FloatBuffer.wrap(pred), longArrayOf(1, pred.size.toLong(), 1)))
        val res = resources.keep(runOrdered(jointSession, jointInNames, listOf(encT, predT)))
        return floatLike(orderedValues(jointOutNames, res)[0] as OnnxTensor).data
    }

    private fun resetState() {
        pendingSamples = FloatArray(0)
        featureBuffer = Array(mel.nMels) { FloatArray(0) }
        frontStates = frontendStatesSpec.map { zeroLike(it) }
        encStates = encoderStatesSpec.map { zeroLike(it) }
        position = 0
        valid = 0
        prevToken = blankId
        h = Array(predLayers) { FloatArray(predHidden) }
        c = Array(predLayers) { FloatArray(predHidden) }
        prediction = null
        emittedTokens.clear()
        publishedText = ""
    }

    override fun close() {
        frontendSession.close()
        stepSession.close()
        decoderSession.close()
        jointSession.close()
        opts.close()
        smallOpts.close()
    }

    private fun runOrdered(session: OrtSession, names: List<String>, values: List<OnnxTensor>): OrtSession.Result {
        require(names.size == values.size) {
            "Input count mismatch: expected ${names.size}, got ${values.size}"
        }
        return session.run(names.zip(values).toMap())
    }

    private fun orderedValues(names: List<String>, result: OrtSession.Result): List<OnnxValue> =
        names.map { result.get(it).get() }

    private class Resources : AutoCloseable {
        private val values = ArrayList<AutoCloseable>()
        fun <T : AutoCloseable> keep(v: T): T { values.add(v); return v }
        override fun close() {
            for (v in values) { try { v.close() } catch (_: Throwable) {} }
        }
    }

    companion object {
        private fun longTensor(values: LongArray): OnnxTensor =
            OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), LongBuffer.wrap(values), longArrayOf(values.size.toLong()))

        private fun floatLike(t: OnnxTensor): OrtTensorLike {
            val info = t.info as TensorInfo
            val data = FloatArray(info.numElements.toInt())
            t.floatBuffer.get(data)
            return OrtTensorLike(info.shape.copyOf(), data)
        }

        private fun longArrayFrom(t: OnnxTensor): LongArray {
            val info = t.info as TensorInfo
            val data = LongArray(info.numElements.toInt())
            t.longBuffer.get(data)
            return data
        }

        private fun parseStateSpec(arr: JSONArray): List<StateSpec> {
            val out = ArrayList<StateSpec>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val shapeArr = o.getJSONArray("shape")
                val shape = LongArray(shapeArr.length()) { k -> shapeArr.getLong(k) }
                out.add(StateSpec(shape, o.optString("dtype", "float32")))
            }
            return out
        }

        private fun zeroLike(spec: StateSpec): OrtTensorLike {
            val size = spec.shape.fold(1L) { a, b -> a * maxOf(1L, b) }.toInt()
            return OrtTensorLike(spec.shape.copyOf(), FloatArray(size))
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

        private fun tensorFrom2D(env: OrtEnvironment, data: Array<FloatArray>, layers: Int, hidden: Int): OnnxTensor {
            val flat = FloatArray(layers * hidden)
            for (r in 0 until layers) System.arraycopy(data[r], 0, flat, r * hidden, hidden)
            return OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(layers.toLong(), 1L, hidden.toLong()))
        }

        private fun to2D(t: OrtTensorLike, rows: Int, cols: Int): Array<FloatArray> =
            Array(rows) { r -> t.data.copyOfRange(r * cols, (r + 1) * cols) }
    }
}

/** Immutable tensor data passed between ONNX steps. */
data class OrtTensorLike(val shape: LongArray, val data: FloatArray) {
    fun channels(): Int = if (shape.size == 3) shape[1].toInt() else 0
    fun depth(): Int = if (shape.size == 3) shape[2].toInt() else 0

    fun toTensor(env: OrtEnvironment): OnnxTensor =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
}
