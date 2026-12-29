package app.amethyst.core.engine.sherpa

import app.amethyst.core.audio.LongAudio
import app.amethyst.core.audio.PcmAudio
import app.amethyst.core.engine.ChunkedTranscription
import app.amethyst.core.engine.EngineCapabilities
import app.amethyst.core.engine.ModelLoadGuard
import app.amethyst.core.engine.SttEngine
import app.amethyst.core.engine.download.DownloadTransport
import app.amethyst.core.engine.download.FileDownload
import app.amethyst.core.engine.Problem
import app.amethyst.core.engine.SttFailure
import app.amethyst.core.engine.TranscribeOptions
import app.amethyst.core.engine.whisper.WhisperInput
import app.amethyst.core.privacy.TrustLevel
import app.amethyst.core.text.Transcript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * One Parakeet-family NeMo transducer for sherpa-onnx: it reads the whole recording at once -
 * no 30 s window like Whisper - so on a phone CPU it runs far faster than Whisper
 * large-v3-turbo at close to its accuracy. Every file is pinned by repository revision (or
 * release asset), size and SHA-256; the directory it lives in is named by [id].
 */
data class ParakeetModel(
    val id: String,
    val displayName: String,
    /** The file the recognizer loads as its joiner: quantized for v3 and Unified EN, float32 for TranscribePsy2. */
    val joiner: String,
    val files: List<FileSpec>,
    /** Where every file lives, ending in "/": a Hugging Face revision folder or a GitHub release's assets. */
    private val baseUrl: String,
    /** Nominal memory (GB) the phone needs while dictating, for [app.amethyst.core.engine.EngineAdvice]. */
    val minRamGb: Long,
) {
    data class FileSpec(val name: String, val sizeBytes: Long, val sha256: String)

    val totalBytes: Long = files.sumOf { it.sizeBytes }

    fun url(file: FileSpec): String = baseUrl + file.name

    /** Every file present at its pinned size. Hashes were checked when the files were written. */
    fun isComplete(dir: File): Boolean = files.all { File(dir, it.name).length() == it.sizeBytes }

    /**
     * One file's download: what arrived stays next to its target and is continued by the next
     * run, and the file takes its place only with its pinned size and hash ([FileDownload]) -
     * the directory never holds a half-written model.
     */
    fun download(file: FileSpec, dir: File, transport: DownloadTransport): FileDownload =
        FileDownload(url(file), File(dir, file.name), file.sizeBytes, file.sha256, transport)

    /**
     * The files in [dir] that do not match their pinned size and hash - read whole, up to
     * 670 MB: off the main thread. For a model suspected of damage ([ModelLoadGuard]).
     */
    fun brokenFiles(dir: File): List<FileSpec> = files.filterNot { ModelLoadGuard.matches(File(dir, it.name), it.sizeBytes, it.sha256) }

    /** The files that are not in place yet. */
    fun missing(dir: File): List<FileSpec> = files.filter { File(dir, it.name).length() != it.sizeBytes }

    /** What still has to come over the network: the model without its complete files and without what was kept of the others. */
    fun missingBytes(dir: File): Long = files.sumOf { FileDownload.missingBytes(File(dir, it.name), it.sizeBytes) }

    /** Lets go of what was kept of unfinished files - a download nobody wants any more. */
    fun discardKept(dir: File) = files.forEach { FileDownload.discardKept(File(dir, it.name)) }
}

/**
 * The Parakeet-family models the app offers, in the order its page lists them:
 * - [V3], NVIDIA's Parakeet TDT 0.6B v3 (25 European languages, the default and the one the
 *   introduction offers; its id and files stay as they were so a download from before 1.1.0
 *   remains valid);
 * - [UNIFIED_EN], NVIDIA's Parakeet Unified EN 0.6B (English only; the encoder keeps its
 *   weights in a separate `encoder.int8.weights` file);
 * - [TRANSCRIBE_PSY2], Tether/QVAC's TranscribePsy2 250M EU-sub (8 European languages),
 *   exported by us and hosted as assets of a GitHub pre-release.
 */
object ParakeetModels {

    val V3 = ParakeetModel(
        id = "parakeet-tdt-0.6b-v3-int8",
        displayName = "Parakeet TDT 0.6B v3",
        joiner = "joiner.int8.onnx",
        files = listOf(
            ParakeetModel.FileSpec("encoder.int8.onnx", 652_184_281, "acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247"),
            ParakeetModel.FileSpec("decoder.int8.onnx", 11_845_275, "179e50c43d1a9de79c8a24149a2f9bac6eb5981823f2a2ed88d655b24248db4e"),
            ParakeetModel.FileSpec("joiner.int8.onnx", 6_355_277, "3164c13fc2821009440d20fcb5fdc78bff28b4db2f8d0f0b329101719c0948b3"),
            ParakeetModel.FileSpec("tokens.txt", 93_939, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        ),
        baseUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/2bda32ec70b097a55adaa07d9a7173915b43cc78/",
        minRamGb = 6,
    )

    val UNIFIED_EN = ParakeetModel(
        id = "parakeet-unified-en-0.6b-int8",
        displayName = "Parakeet Unified EN 0.6B",
        joiner = "joiner.int8.onnx",
        files = listOf(
            ParakeetModel.FileSpec("encoder.int8.onnx", 42_573_649, "8bc29bba33af21aabbfb181a1e256bf70af9e0865294653b6beb2623bb711e4c"),
            ParakeetModel.FileSpec("encoder.int8.weights", 611_491_584, "f1cf4caab697aaa20988a590f8c85f9ad9f45858f5f80a5715e1aed758198523"),
            ParakeetModel.FileSpec("decoder.int8.onnx", 7_257_753, "a5e223392c90e75f8144cdb5eb95af7625db389e39edef2bd1a9c872b3298fe6"),
            ParakeetModel.FileSpec("joiner.int8.onnx", 1_735_860, "869f43f7d24595c55581ad3bf249a935fb8a71389fbdaa7504b9f46f93140f8a"),
            ParakeetModel.FileSpec("tokens.txt", 8_952, "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff"),
        ),
        baseUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming/resolve/8a99bd99ad2c56dae89215b4523bfa090521a173/",
        minRamGb = 6,
    )

    val TRANSCRIBE_PSY2 = ParakeetModel(
        id = "transcribepsy2-250m-eu-sub-int8",
        displayName = "TranscribePsy2 250M",
        joiner = "joiner.onnx",
        files = listOf(
            ParakeetModel.FileSpec("encoder.int8.onnx", 268_568_481, "4589a6d178d6aaac297150b317bed5b6bd5ce393cddf1e548afaa42de7f1de12"),
            ParakeetModel.FileSpec("decoder.int8.onnx", 8_549_785, "8ce7826b7ed7e555c7af5129991d10737ca4edb405b4bbc42478fb62a9fa0ed0"),
            ParakeetModel.FileSpec("joiner.onnx", 24_328_928, "3f8f2ad02cd11fa08a8a9a8c6b38a6b851fb62936d6c6de19c4daf57ece9cd16"),
            ParakeetModel.FileSpec("tokens.txt", 102_221, "8b1f78a464db18e0e11411882908a3062526d0fe742e8a41c6e9ac6f834b1811"),
        ),
        baseUrl = "https://github.com/rode-a-code/amber/releases/download/models-transcribepsy2-1/",
        minRamGb = 4,
    )

    val all: List<ParakeetModel> = listOf(V3, UNIFIED_EN, TRANSCRIBE_PSY2)

    val default: ParakeetModel = V3

    /** The model [id] names - null is the default (v3); null for a model this build does not know. */
    fun byId(id: String?): ParakeetModel? = if (id == null) default else all.firstOrNull { it.id == id }
}

/** The native side, behind an interface so the engine is tested on the JVM. */
interface TransducerRuntime {
    /** Loads the model in [modelDir] unless it is already loaded. */
    fun ensureLoaded(modelDir: String)

    /** Recognizes mono 16 kHz float samples. Blocks. */
    fun transcribe(samples: FloatArray): String
}

/** Parakeet on the device through sherpa-onnx. The audio never leaves the phone. */
class ParakeetEngine(
    override val id: String,
    override val displayName: String,
    private val modelDir: String,
    private val runtime: TransducerRuntime,
    private val clock: () -> Long = System::currentTimeMillis,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) : SttEngine {

    override val capabilities = EngineCapabilities(
        trustLevel = TrustLevel.ON_DEVICE,
        worksOffline = true,
        needsModelDownload = true,
        // Its cost follows the audio length, so chunks pay off; a little longer than Whisper's
        // keeps the sentence context it is good with.
        chunkable = true,
        minChunkMs = 8_000,
        typicalRate = 0.1,
        overheadMs = 100,
    )

    override suspend fun warmUp(): Result<Unit> = withContext(compute) {
        guarded { runtime.ensureLoaded(modelDir) }
    }

    override suspend fun transcribe(audio: PcmAudio, options: TranscribeOptions): Result<Transcript> {
        val startedAt = clock()
        // Language and prompt do not apply: Parakeet detects the language and keeps no prompt.
        // Nor do the user's own words: sherpa-onnx boosts hotwords for this model only with
        // modified_beam_search instead of the greedy search, and only with the model's
        // SentencePiece vocabulary (bpe.vocab) to split them into its tokens - which this export
        // does not ship. A vocabulary rebuilt from tokens.txt would guess the splits, a word
        // split differently from how the model writes it is never boosted, and the beam search
        // would change every dictation's text and speed. Left out until a model brings it.
        // Its encoder's memory grows with the square of the length: a long recording goes in
        // pieces cut at pauses ([LongAudio]), one after another, converted a piece at a time.
        val texts = mutableListOf<String>()
        for (range in WhisperInput.pieceRanges(audio)) {
            // Loaded on its own first: a cancel during a cold load ends it here, before a
            // recognition that cannot be stopped once begun.
            withContext(compute) { guarded { runtime.ensureLoaded(modelDir) } }.getOrElse { return Result.failure(it) }
            currentCoroutineContext().ensureActive()
            val raw = withContext(compute) { guarded { runtime.transcribe(WhisperInput.piece(audio, range)) } }.getOrElse { return Result.failure(it) }
            raw.trim().takeIf { it.isNotEmpty() }?.let(texts::add)
        }
        val text = ChunkedTranscription.join(texts)
        if (text.isEmpty()) return Result.failure(SttFailure(SttFailure.NOTHING_RECOGNIZED, "parakeet returned no text"))
        return Result.success(Transcript(text, id, TrustLevel.ON_DEVICE, clock() - startedAt))
    }

    private inline fun <T> guarded(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: OutOfMemoryError) {
        Result.failure(SttFailure(Problem.OutOfMemory, "parakeet: out of memory"))
    } catch (e: Exception) {
        Result.failure(
            SttFailure(
                problem = Problem.LocalModelFailed,
                technical = "parakeet: ${e.message}",
                cause = e,
            ),
        )
    }
}
