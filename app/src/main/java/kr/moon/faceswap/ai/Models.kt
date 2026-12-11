package kr.moon.faceswap.ai

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** 받아야 하는 AI 모델 파일 하나. */
data class ModelFile(
    val key: String,
    val fileName: String,
    val label: String,
    val urls: List<String>,
    val expectedBytes: Long,
    val minBytes: Long,
    val deepCheck: Boolean = false,
)

object ModelCatalog {

    private const val MB = 1024L * 1024L

    /** 합성 모델 — emap(512×512) 행렬이 들어 있어야 진짜 inswapper 다. */
    val SWAPPER = ModelFile(
        key = "swapper",
        fileName = "inswapper_128.onnx",
        label = "AI 얼굴 합성 모델",
        urls = listOf(
            "https://huggingface.co/ezioruan/inswapper_128.onnx/resolve/main/inswapper_128.onnx",
            "https://github.com/facefusion/facefusion-assets/releases/download/models-3.0.0/inswapper_128.onnx",
            "https://huggingface.co/CountFloyd/deepfake/resolve/main/inswapper_128.onnx",
        ),
        expectedBytes = 554L * MB,
        minBytes = 500L * MB,
        deepCheck = true,
    )

    /** 얼굴 검출 + 5점 랜드마크 (SCRFD det_10g). */
    val DETECTOR = ModelFile(
        key = "detector",
        fileName = "det_10g.onnx",
        label = "AI 얼굴 검출 모델",
        urls = listOf(
            "https://huggingface.co/public-data/insightface/resolve/main/models/buffalo_l/det_10g.onnx",
        ),
        expectedBytes = 16923827L,
        minBytes = 15L * MB,
    )

    /** 얼굴 인식 임베딩 (ArcFace w600k_r50). */
    val RECOGNIZER = ModelFile(
        key = "recognizer",
        fileName = "w600k_r50.onnx",
        label = "AI 얼굴 인식 모델",
        urls = listOf(
            "https://huggingface.co/public-data/insightface/resolve/main/models/buffalo_l/w600k_r50.onnx",
        ),
        expectedBytes = 174383860L,
        minBytes = 160L * MB,
    )

    /** 받는 순서 — 작은 것부터 받아 빨리 성공을 확인하고, 마지막에 큰 합성 모델. */
    val ALL: List<ModelFile> = listOf(DETECTOR, RECOGNIZER, SWAPPER)

    fun totalExpectedBytes(files: List<ModelFile> = ALL): Long = files.sumOf { it.expectedBytes }
}

/** 앱 내부 저장소의 모델 보관소. */
class ModelRepository(
    private val dir: File,
    private val files: List<ModelFile> = ModelCatalog.ALL,
) {

    /** 모델을 담을 수 있는 남은 공간(바이트). 알 수 없으면 -1. */
    fun usableSpace(): Long = try {
        dir.mkdirs()
        dir.usableSpace
    } catch (t: Throwable) {
        -1L
    }

    fun file(kind: ModelFile): File = File(dir, kind.fileName)

    fun partFile(kind: ModelFile): File = File(dir, kind.fileName + ".part")

    fun exists(kind: ModelFile): Boolean {
        val f = file(kind)
        return f.isFile && f.length() >= kind.minBytes
    }

    fun missing(): List<ModelFile> = files.filter { !exists(it) }

    fun ready(): Boolean = missing().isEmpty()

    fun presentBytes(): Long = files.filter { exists(it) }.sumOf { file(it).length() }

    fun totalBytes(): Long = files.sumOf { if (exists(it)) file(it).length() else 0L }

    fun delete(kind: ModelFile) {
        file(kind).delete()
        partFile(kind).delete()
    }

    fun deleteAll() = files.forEach { delete(it) }

    fun detFile(): File = file(ModelCatalog.DETECTOR)

    fun recFile(): File = file(ModelCatalog.RECOGNIZER)

    fun swapFile(): File = file(ModelCatalog.SWAPPER)

    /** 다운로드 버튼 문구 — 남은 용량을 실제 값으로. */
    fun downloadButtonLabel(): String {
        val missing = missing()
        if (missing.isEmpty()) return "AI 모델 다시 확인"
        val need = missing.sumOf { it.expectedBytes }
        return "AI 딥페이크 모델 받기 (1회 · 약 ${mb(need)})"
    }

    /** 화면에 보여 줄 한 줄 상태. */
    fun statusText(): String {
        val missing = missing()
        if (missing.isEmpty()) {
            return "AI 모델 준비 완료 · ${mb(totalBytes())} · 이후 완전 오프라인"
        }
        val need = missing.sumOf { it.expectedBytes }
        return "AI 모델 준비 필요 · 약 ${mb(need)} · 최초 1회만 받으면 됩니다"
    }

    private fun mb(bytes: Long): String {
        val v = bytes / (1024.0 * 1024.0)
        return String.format(java.util.Locale.US, "%.0fMB", v)
    }
}

/** 진행 상황. */
data class DownloadProgress(
    val fileName: String = "",
    val label: String = "",
    val fileDone: Long = 0,
    val fileTotal: Long = 0,
    val overall: Float = 0f,
    val text: String = "",
    val done: Boolean = false,
) {
    fun percent(): Int = (overall * 100f).toInt().coerceIn(0, 100)
}

class DownloadCancelled : RuntimeException("다운로드를 중단했습니다")

/** HTTP 한 번 요청 결과. */
class HttpReply(
    val code: Int,
    val contentLength: Long,
    val stream: InputStream,
    val closer: () -> Unit,
) {
    fun close() {
        try {
            stream.close()
        } catch (ignored: Throwable) {
        }
        closer()
    }
}

interface HttpSource {
    fun get(url: String, from: Long): HttpReply
}

/** java.net 기반 기본 구현(Range 이어받기 지원). */
class UrlHttpSource : HttpSource {
    override fun get(url: String, from: Long): HttpReply {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "FaceSwapMobile/2.0 (Android)")
        conn.setRequestProperty("Accept", "*/*")
        if (from > 0L) conn.setRequestProperty("Range", "bytes=$from-")
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        return HttpReply(code, conn.contentLengthLong, stream) { conn.disconnect() }
    }
}

/**
 * 모델 다운로드 — 진행률 % · 이어받기 · 검증(크기/emap).
 * 한 번 받아 두면 이후에는 네트워크를 쓰지 않는다.
 */
class ModelDownloader(
    private val repo: ModelRepository,
    private val http: HttpSource = UrlHttpSource(),
    private val files: List<ModelFile> = ModelCatalog.ALL,
    private val log: (String) -> Unit = {},
) {

    fun download(
        onProgress: (DownloadProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ) {
        val todo = files.filter { !repo.exists(it) }
        if (todo.isEmpty()) {
            onProgress(DownloadProgress(overall = 1f, text = "AI 모델 준비 완료", done = true))
            return
        }
        val need = todo.sumOf { it.expectedBytes.coerceAtLeast(1L) }
        val free = repo.usableSpace()
        if (free in 1 until need + 50L * 1024 * 1024) {
            throw IllegalStateException(
                "저장 공간이 부족합니다 — 약 ${mb(need)} 필요, 남은 공간 ${mb(free)}",
            )
        }
        val totalBytes = need
        var finishedBytes = 0L
        for (kind in todo) {
            var lastError: Throwable? = null
            var ok = false
            for ((index, url) in kind.urls.withIndex()) {
                for (trySame in 0 until 2) {
                    try {
                        log("다운로드 시도 ${kind.fileName} ($url)")
                        fetchWithResume(kind, url, index + 1, kind.urls.size, finishedBytes, totalBytes, onProgress, isCancelled)
                        verify(kind)
                        ok = true
                        break
                    } catch (c: DownloadCancelled) {
                        throw c
                    } catch (t: Throwable) {
                        lastError = t
                        log("실패 ${kind.fileName}: ${t.message}")
                        val done = repo.file(kind)
                        if (done.exists() && done.length() < kind.minBytes) done.delete()
                    }
                }
                if (ok) break
                // 다른 주소로 넘어갈 때는 부분 파일을 버린다(서버마다 파일 크기가 다를 수 있다).
                repo.partFile(kind).delete()
            }
            if (!ok) {
                throw IllegalStateException(
                    "${kind.label}(${kind.fileName}) 다운로드 실패: ${lastError?.message ?: "알 수 없는 오류"}",
                )
            }
            finishedBytes += kind.expectedBytes
        }
        onProgress(DownloadProgress(overall = 1f, text = "AI 모델 준비 완료 · 이제 오프라인으로 동작합니다", done = true))
    }

    private fun fetchWithResume(
        kind: ModelFile,
        url: String,
        attempt: Int,
        attempts: Int,
        baseBytes: Long,
        totalBytes: Long,
        onProgress: (DownloadProgress) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val part = repo.partFile(kind)
        repo.file(kind).parentFile?.mkdirs()
        var existing = if (part.exists()) part.length() else 0L
        val reply = try {
            http.get(url, existing)
        } catch (t: Throwable) {
            throw IllegalStateException("연결 실패: ${t.message}")
        }
        reply.use {
            if (it.code == 416) {
                if (part.length() >= kind.minBytes) {
                    if (!part.renameTo(repo.file(kind))) {
                        part.copyTo(repo.file(kind), overwrite = true)
                        part.delete()
                    }
                    return
                }
                part.delete()
                throw IllegalStateException("이어받기 위치가 잘못되었습니다")
            }
            if (it.code !in 200..299) {
                throw IllegalStateException("서버 응답 ${it.code}")
            }
            val resumed = existing > 0L && it.code == 206
            if (!resumed) existing = 0L
            val length = it.contentLength
            val total = if (length > 0) length + existing else kind.expectedBytes
            var done = existing
            val buffer = ByteArray(256 * 1024)
            java.io.FileOutputStream(part, resumed).use { out ->
                while (true) {
                    if (isCancelled()) throw DownloadCancelled()
                    val read = it.stream.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    done += read
                    val overall = ((baseBytes + done).toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
                    onProgress(
                        DownloadProgress(
                            fileName = kind.fileName,
                            label = kind.label,
                            fileDone = done,
                            fileTotal = total,
                            overall = overall,
                            text = "${kind.label} 받는 중 (${attempt}/${attempts}) · ${mb(done)} / ${mb(total)}",
                        ),
                    )
                }
                out.flush()
            }
            if (done < kind.minBytes) {
                throw IllegalStateException("받은 용량이 부족합니다 (${mb(done)})")
            }
            if (!part.renameTo(repo.file(kind))) {
                part.copyTo(repo.file(kind), overwrite = true)
                part.delete()
            }
        }
    }

    private fun verify(kind: ModelFile) {
        val f = repo.file(kind)
        if (!f.isFile || f.length() < kind.minBytes) {
            f.delete()
            throw IllegalStateException("${kind.fileName} 파일이 너무 작습니다 (${f.length()} bytes)")
        }
        if (kind.deepCheck) {
            val emap = OnnxProto.readEmap(f)
            if (emap == null) {
                f.delete()
                throw IllegalStateException("${kind.fileName} 에서 변환 행렬(emap)을 찾지 못했습니다 — 다른 주소로 다시 받아 주세요")
            }
            log("emap 확인 완료: 512×512 (${kind.fileName})")
        }
    }

    private fun mb(bytes: Long): String {
        val v = bytes / (1024.0 * 1024.0)
        return if (v >= 100) String.format(java.util.Locale.US, "%.0fMB", v)
        else String.format(java.util.Locale.US, "%.1fMB", v)
    }
}

private inline fun <T> HttpReply.use(block: (HttpReply) -> T): T = try {
    block(this)
} finally {
    close()
}
