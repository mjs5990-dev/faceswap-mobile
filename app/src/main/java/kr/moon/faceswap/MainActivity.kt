package kr.moon.faceswap

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kr.moon.faceswap.ai.ExtractedFace
import kr.moon.faceswap.ai.FaceEngine
import kr.moon.faceswap.ai.ModelDownloader
import kr.moon.faceswap.ai.ModelRepository
import kr.moon.faceswap.ai.SheetFace
import kr.moon.faceswap.ai.SourceFace
import kr.moon.faceswap.core.CharacterSheet
import kr.moon.faceswap.core.CharacterSheetStore
import kr.moon.faceswap.core.CrashBook
import kr.moon.faceswap.core.EngineGate
import kr.moon.faceswap.core.MemoryGuard
import kr.moon.faceswap.core.SheetNaming
import kr.moon.faceswap.core.SheetSlot
import kr.moon.faceswap.core.SheetSplit
import kr.moon.faceswap.core.SourceMode
import kr.moon.faceswap.core.SpeedPreset
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.VideoMeta
import kr.moon.faceswap.media.PosterFrame
import kr.moon.faceswap.media.SavedVideo
import kr.moon.faceswap.media.SwapJob
import kr.moon.faceswap.media.SwapService
import kr.moon.faceswap.media.VideoNaming
import kr.moon.faceswap.media.VideoProbe
import kr.moon.faceswap.media.VideoStore
import kr.moon.faceswap.ui.FaceSwapScreen
import kr.moon.faceswap.ui.Ui
import java.io.File
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), FaceSwapScreen.Callbacks, SwapJob.Observer {

    private lateinit var screen: FaceSwapScreen
    private lateinit var models: ModelRepository

    private var engine: FaceEngine? = null
    private var engineLoading = false
    private var sourceFace: SourceFace? = null
    private var faceThumb: Bitmap? = null

    private var videoMeta: VideoMeta? = null
    private var videoUri: Uri? = null
    private var poster: PosterFrame? = null

    // ---------- 캐릭터 시트 ----------
    private lateinit var sheetStore: CharacterSheetStore
    private var sheetSlots: List<SheetSlot> = emptyList()
    /** 마지막으로 고른 시트 이미지 — 격자 분할을 다시 시도할 수 있게 들고 있다(줄여서 보관). */
    private var sheetImage: SheetImage? = null

    private class SheetImage(val argb: IntArray, val width: Int, val height: Int)

    /** 합성이 도는 중인가 — 화면 표시용(실제 상태는 [SwapJob] 이 들고 있다). */
    private var encoding = false
    private val downloadCancel = java.util.concurrent.atomic.AtomicBoolean(false)
    private val previewHandler = Handler(Looper.getMainLooper())
    private var pendingPreview: Runnable? = null
    private var previewGeneration = 0
    private val engineLock = Any()

    /** 엔진을 쓰는 작업 수 — 쓰는 동안은 절대 닫지 않는다. */
    private val gate = EngineGate()

    private var safeModeApplied = false

    /** 메모리가 빠듯한 기기 — 그래프 최적화(ALL_OPT)를 낮춰 모델 열기 메모리를 아긴다. */
    @Volatile
    private var lowMemoryMode = false

    /** 실측 처리 속도(프레임당 ms) — 예상 시간 안내에 쓴다. */
    @Volatile
    private var measuredFrameMs: Long = 0

    private val facePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) loadFace(uri)
        }

    private val sheetImagePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) loadSheetImage(uri)
        }

    private val sheetFacePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) addSheetFace(uri)
        }

    private val videoPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) loadVideo(uri)
        }

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startEncode()
            else screen.setStatus("저장 권한을 허용하지 않아 갤러리에 저장할 수 없습니다", Ui.DANGER)
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashBook.install(this)
        models = ModelRepository(File(filesDir, "models"))
        sheetStore = CharacterSheetStore(File(filesDir, "character_sheets"))
        screen = FaceSwapScreen(this, this)
        setContentView(screen.root)
        window.statusBarColor = Ui.INK
        window.navigationBarColor = Ui.INK
        screen.setPreview(null, "미리보기 대기")
        refreshModelState()
        screen.setSavedSheets(sheetStore.list())
        showRecoveryIfAny()
    }

    override fun onResume() {
        super.onResume()
        SwapJob.observer = this
        val current = SwapJob.state
        if (current.phase != SwapJob.Phase.IDLE) onSwapState(current)
    }

    override fun onDestroy() {
        super.onDestroy()
        SwapJob.observer = null
        previewHandler.removeCallbacksAndMessages(null)
        previewGeneration++
        // 그리는 중인 비트맵을 회수하면 'recycled bitmap' 크래시가 난다 — 참조만 놓는다.
        faceThumb = null
        // v2.1: 진행 중인 합성이 있으면 엔진을 닫지 않는다(닫으면 native 크래시로 앱이 사라진다).
        closeEngineIfIdle()
    }

    // ---------- AI 모델 ----------

    private fun refreshModelState() {
        val ready = models.ready()
        screen.showModelState(ready, models.statusText(), models.downloadButtonLabel())
        if (ready) {
            screen.setStatus("AI 모델 준비 완료 — 얼굴 사진이나 캐릭터 시트를 골라 주세요", Ui.MINT)
            applyMemoryAdvice()
            ensureEngine()
        } else {
            screen.setStatus("AI 모델을 먼저 받아 주세요 (최초 1회, 이후 오프라인)", Ui.AMBER)
        }
    }

    /** 폰 메모리를 보고 부족하면 화질·추론 간격을 낮춘 '안전 모드'로 시작한다. */
    private fun applyMemoryAdvice() {
        if (testMode || safeModeApplied) return
        val advice = MemoryGuard.assess(deviceMemory())
        if (!advice.needsSafeMode) return
        safeModeApplied = true
        lowMemoryMode = advice.level == MemoryGuard.Level.RISKY
        advice.suggestedQuality?.let { screen.chooseQuality(it.label) }
        advice.suggestedStep?.let { screen.chooseStep(it.label) }
        screen.showNotice("${advice.title} — ${advice.detail}", if (advice.level == MemoryGuard.Level.RISKY) Ui.DANGER else Ui.AMBER)
    }

    private fun deviceMemory(): MemoryGuard.Device {
        val info = ActivityManager.MemoryInfo()
        val avail: Long
        val total: Long
        val low: Boolean
        try {
            val am = getSystemService(ActivityManager::class.java)
            if (am != null) {
                am.getMemoryInfo(info)
                avail = info.availMem
                total = info.totalMem
                low = info.lowMemory
            } else {
                avail = 0L
                total = 0L
                low = true
            }
        } catch (t: Throwable) {
            return MemoryGuard.Device(0L, 0L, 0L, false, true)
        }
        if (total <= 0L) return MemoryGuard.Device(0L, 0L, 0L, false, true)
        val mb = 1024L * 1024L
        return MemoryGuard.Device(
            totalMb = total / mb,
            availMb = avail / mb,
            maxHeapMb = Runtime.getRuntime().maxMemory() / mb,
            lowMemory = low,
            is64Bit = Process.is64Bit(),
        )
    }

    /** 지난 실행이 강제로 끊겼거나 오류로 끝났으면 화면 위에 알려 준다. */
    private fun showRecoveryIfAny() {
        val journal = SwapJob.journal(this)
        val interrupted = journal.interrupted()
        val lastCrash = CrashBook.readLast(this)
        if (interrupted != null) {
            val text = MemoryGuard.recoveryNotice(interrupted, System.currentTimeMillis(), lastCrash)
            journal.finish()
            screen.showNotice(text, Ui.DANGER, action = "확인")
            CrashBook.record(this, "recovery", IllegalStateException(text))
            return
        }
        if (lastCrash != null && lastCrash.fatal) {
            screen.showNotice(
                "지난번 실행이 오류로 종료되었습니다 — ${lastCrash.headline} (${lastCrash.whenLabel})",
                Ui.AMBER,
                action = "확인",
            )
        }
    }

    override fun onDownloadModels() {
        if (downloadState.busyDownload) return
        downloadState.busyDownload = true
        downloadCancel.set(false)
        screen.setModelDownloading(0, "다운로드 준비 중…")
        thread(name = "faceswap-download") {
            try {
                ModelDownloader(models).download(
                    onProgress = { p ->
                        runOnUiThread {
                            if (p.done) {
                                screen.setModelDownloading(null, "AI 모델 준비 완료")
                            } else {
                                screen.setModelDownloading(p.percent(), p.text)
                            }
                        }
                    },
                    isCancelled = { downloadCancel.get() },
                )
                runOnUiThread {
                    downloadState.busyDownload = false
                    refreshModelState()
                    Toast.makeText(this, "AI 모델 준비 완료 · 이제 인터넷 없이 동작합니다", Toast.LENGTH_LONG).show()
                }
            } catch (c: Exception) {
                CrashBook.record(this, "download", c)
                runOnUiThread {
                    downloadState.busyDownload = false
                    val msg = c.message ?: "다운로드 실패"
                    screen.setModelDownloading(null, msg)
                    screen.setStatus("모델 다운로드 실패: $msg", Ui.DANGER)
                }
            }
        }
    }

    override fun onCancelDownload() {
        downloadCancel.set(true)
    }

    private val downloadState = DownloadState()

    class DownloadState {
        @Volatile
        var busyDownload: Boolean = false
    }

    /**
     * 검출 모델만 먼저 연다(17MB). 인식(174MB)은 사진을 고를 때, 합성(554MB)은 첫 미리보기 때
     * 연다 — v2.0 은 세 모델 745MB 를 한꺼번에 열어 두어 메모리 부족으로 죽기 쉬웠다.
     */
    private fun ensureEngine() {
        synchronized(engineLock) {
            if (engine?.loaded == true) return
            if (engineLoading) return
            engineLoading = true
        }
        screen.setStatus("AI 모델 여는 중… (처음 한 번만 몇 초)", Ui.AMBER)
        thread(name = "faceswap-engine") {
            try {
                val e = FaceEngine.fromFiles(
                    models.detFile(),
                    models.recFile(),
                    models.swapFile(),
                    allOpt = !lowMemoryMode,
                ) { line ->
                    android.util.Log.i("FaceSwapAI", line)
                }
                e.load()
                synchronized(engineLock) {
                    engine?.let { old -> if (old !== e) old.close() }
                    engine = e
                    engineLoading = false
                    gate.reopen()
                }
                runOnUiThread {
                    screen.setStatus("AI 준비 완료 (${e.loadMs / 1000.0}초) — 얼굴 사진이나 시트를 골라 주세요", Ui.MINT)
                    screen.update { it.copy(engineReady = true) }
                    screen.setEngineNote("추론 가속: ${e.acceleratorLabel} · 검출 ${screen.optionsForTest().detectSize}px")
                    syncEngineSheet()
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "engine-load", t)
                synchronized(engineLock) { engineLoading = false }
                runOnUiThread {
                    screen.showModelState(
                        false,
                        "모델을 열지 못했습니다: ${CrashBook.friendly(t)}",
                        models.downloadButtonLabel(),
                    )
                    screen.setStatus("AI 모델 오류 — 다른 앱을 닫고 다시 열어 주세요", Ui.DANGER)
                }
            }
        }
    }

    private fun engineOrNull(): FaceEngine? = synchronized(engineLock) {
        engine?.takeIf { it.loaded && !gate.isClosed() }
    }

    /** 무조건 닫는다 — 작업이 스스로 끝났을 때만 부른다. */
    private fun closeEngine() {
        synchronized(engineLock) {
            val e = engine
            engine = null
            engineLoading = false
            if (e != null) gate.forceClose { e.close() }
        }
    }

    /** 쓰는 작업이 없을 때만 닫는다. */
    private fun closeEngineIfIdle() {
        if (SwapJob.isRunning()) return
        synchronized(engineLock) {
            val e = engine ?: return
            if (gate.closeIfIdle { e.close() }) engine = null
        }
    }

    // ---------- 얼굴 사진 ----------

    private fun loadFace(uri: Uri) {
        val e = engineOrNull() ?: run {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        screen.setStatus("얼굴 사진에서 AI가 얼굴을 찾는 중…", Ui.MUTED)
        thread(name = "faceswap-face") {
            if (!gate.enter()) return@thread
            try {
                val bitmap = decodePhoto(uri) ?: throw IllegalStateException("사진을 읽을 수 없습니다")
                val w = bitmap.width
                val h = bitmap.height
                val argb = IntArray(w * h)
                bitmap.getPixels(argb, 0, w, 0, 0, w, h)
                val face = e.sourceFace(argb, w, h)
                    ?: throw IllegalStateException("사진에서 얼굴을 찾지 못했습니다. 정면 사진을 써 주세요.")
                val thumb = Bitmap.createBitmap(face.preview, face.previewWidth, face.previewHeight, Bitmap.Config.ARGB_8888)
                bitmap.recycle()
                runOnUiThread {
                    sourceFace = face
                    faceThumb = thumb
                    e.setSheet(emptyList())
                    screen.showSheet(emptyList())
                    screen.setFace(
                        thumb,
                        "AI 얼굴 인식 완료 · 얼굴 ${face.faces}개 · ${face.faceWidth}×${face.faceHeight} · 기울기 ${"%.0f".format(face.rollDeg)}°",
                    )
                    screen.setStatus("얼굴 준비 완료 — 이제 원본 영상을 골라 주세요", Ui.MINT)
                    schedulePreview(0)
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "face", t)
                runOnUiThread { screen.setFaceError("얼굴 사진 실패: ${t.message ?: "알 수 없는 오류"}") }
            } finally {
                gate.exit()
            }
        }
    }

    // ---------- 캐릭터 시트 ----------

    /** 시트 이미지 1장 → 자동 얼굴 검출 분할. */
    private fun loadSheetImage(uri: Uri) {
        val e = engineOrNull() ?: run {
            screen.setStatus("AI 모델을 먼저 받아 주세요 (캐릭터 시트도 AI가 얼굴을 찾습니다)", Ui.AMBER)
            return
        }
        screen.setStatus("시트 이미지에서 얼굴을 찾는 중…", Ui.MUTED)
        thread(name = "faceswap-sheet") {
            if (!gate.enter()) return@thread
            try {
                val bitmap = decodePhoto(uri, SHEET_MAX_LONG) ?: throw IllegalStateException("사진을 읽을 수 없습니다")
                val w = bitmap.width
                val h = bitmap.height
                val argb = IntArray(w * h)
                bitmap.getPixels(argb, 0, w, 0, 0, w, h)
                bitmap.recycle()
                sheetImage = SheetImage(argb, w, h)
                val faces = e.extractSheetFaces(argb, w, h, CharacterSheet.MAX_SLOTS)
                val slots = faces.mapIndexed { i, f -> slotOf(f, i) }
                runOnUiThread {
                    screen.setSheetImageReady(true)
                    if (slots.isEmpty()) {
                        screen.showSheet(emptyList())
                        screen.setStatus(
                            "얼굴을 자동으로 찾지 못했습니다 — 아래 격자 분할(2×2 등)을 눌러 잘라 주세요",
                            Ui.AMBER,
                        )
                    } else {
                        applySlots(
                            slots,
                            "시트 이미지에서 얼굴 ${slots.size}개를 찾아 담았습니다 · 이름을 넣고 저장해 두세요",
                            Ui.MINT,
                        )
                    }
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "sheet", t)
                runOnUiThread { screen.setStatus("시트 이미지 실패: ${t.message ?: "알 수 없는 오류"}", Ui.DANGER) }
            } finally {
                gate.exit()
            }
        }
    }

    /** 갤러리 사진 1장을 캐릭터 시트 칸에 추가. */
    private fun addSheetFace(uri: Uri) {
        val e = engineOrNull() ?: run {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        if (sheetSlots.size >= CharacterSheet.MAX_SLOTS) {
            screen.setStatus("캐릭터 시트는 ${CharacterSheet.MAX_SLOTS}장까지입니다 — 하나를 빼고 넣어 주세요", Ui.AMBER)
            return
        }
        screen.setStatus("얼굴 사진에서 AI가 얼굴을 찾는 중…", Ui.MUTED)
        thread(name = "faceswap-sheet-face") {
            if (!gate.enter()) return@thread
            try {
                val bitmap = decodePhoto(uri) ?: throw IllegalStateException("사진을 읽을 수 없습니다")
                val w = bitmap.width
                val h = bitmap.height
                val argb = IntArray(w * h)
                bitmap.getPixels(argb, 0, w, 0, 0, w, h)
                bitmap.recycle()
                val face = e.extractRegion(argb, w, h)
                    ?: throw IllegalStateException("얼굴을 찾지 못했습니다")
                val slot = slotOf(face, sheetSlots.size)
                runOnUiThread {
                    applySlots(
                        sheetSlots + slot,
                        if (face.detected) {
                            "‘${slot.thumbLabel()}’ 얼굴을 담았습니다 (${sheetSlots.size + 1}/${CharacterSheet.MAX_SLOTS})"
                        } else {
                            "얼굴을 찾지 못해 사진 전체를 담았습니다 — 저장 후 미리보기로 확인해 주세요"
                        },
                        if (face.detected) Ui.MINT else Ui.AMBER,
                    )
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "sheet-face", t)
                runOnUiThread { screen.setStatus("얼굴 추가 실패: ${t.message ?: "알 수 없는 오류"}", Ui.DANGER) }
            } finally {
                gate.exit()
            }
        }
    }

    override fun onPickSheetImage() {
        if (engineOrNull() == null) {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        sheetImagePicker.launch("image/*")
    }

    override fun onPickSheetFace() {
        if (engineOrNull() == null) {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        sheetFacePicker.launch("image/*")
    }

    /** 열어 둔 시트 이미지를 격자로 잘라 담기(자동 검출이 놓칠 때). */
    override fun onSplitSheet(grid: SheetSplit.Grid) {
        val e = engineOrNull() ?: run {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        val image = sheetImage ?: run {
            screen.setStatus("먼저 ‘시트 1장 자동 분할’로 시트 이미지를 골라 주세요", Ui.AMBER)
            return
        }
        screen.setStatus("${grid.label} 격자로 나누는 중…", Ui.MUTED)
        thread(name = "faceswap-sheet-grid") {
            if (!gate.enter()) return@thread
            try {
                val cells = SheetSplit.cells(image.width, image.height, grid)
                val faces = e.extractGrid(image.argb, image.width, image.height, cells)
                val slots = faces.mapIndexed { i, f -> slotOf(f, i) }
                runOnUiThread {
                    if (slots.isEmpty()) {
                        screen.setStatus("${grid.label} 분할에서 얼굴을 담지 못했습니다", Ui.DANGER)
                    } else {
                        applySlots(
                            slots,
                            "${grid.label}로 ${slots.size}칸을 담았습니다 · 이름을 넣고 저장해 두세요",
                            Ui.MINT,
                        )
                    }
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "sheet-grid", t)
                runOnUiThread { screen.setStatus("격자 분할 실패: ${t.message ?: "알 수 없는 오류"}", Ui.DANGER) }
            } finally {
                gate.exit()
            }
        }
    }

    override fun onRemoveSheetSlot(index: Int) {
        if (index !in sheetSlots.indices) return
        val next = sheetSlots.toMutableList().apply { removeAt(index) }
        applySlots(next, "칸을 뺐습니다 (${next.size}/${CharacterSheet.MAX_SLOTS})", Ui.MUTED)
    }

    override fun onSaveSheet(name: String) {
        if (sheetSlots.isEmpty()) {
            screen.setStatus("담긴 얼굴이 없습니다 — 먼저 얼굴을 추가해 주세요", Ui.AMBER)
            return
        }
        val finalName = SheetNaming.sanitize(name)
            ?: SheetNaming.defaultName(sheetStore.list().size + 1)
        val id = SheetNaming.sanitize(finalName) ?: return
        val saved = sheetStore.save(CharacterSheet(id, finalName, sheetSlots))
        if (saved == null) {
            screen.setStatus("시트를 저장하지 못했습니다 (저장 공간을 확인해 주세요)", Ui.DANGER)
            return
        }
        screen.setSavedSheets(sheetStore.list())
        screen.setSheetName(finalName)
        screen.setStatus("‘$finalName’ 저장 완료 · ${sheetSlots.size}장 (폰 안에만 저장됩니다)", Ui.MINT)
    }

    override fun onLoadSheet(id: String) {
        val sheet = sheetStore.load(id)
        if (sheet == null) {
            screen.setStatus("시트를 불러오지 못했습니다 — 파일이 손상되었을 수 있습니다", Ui.DANGER)
            screen.setSavedSheets(sheetStore.list())
            return
        }
        applySlots(sheet.slots, "‘${sheet.name}’ 시트를 불러왔습니다 · ${sheet.slots.size}장", Ui.MINT)
        screen.setSheetName(sheet.name)
        screen.switchModeForTest(SourceMode.SHEET)
    }

    override fun onDeleteSheet(id: String) {
        val removed = sheetStore.delete(id)
        screen.setSavedSheets(sheetStore.list())
        screen.setStatus(
            if (removed) "‘$id’ 시트를 삭제했습니다" else "삭제할 시트를 찾지 못했습니다",
            if (removed) Ui.MUTED else Ui.AMBER,
        )
    }

    override fun onSourceModeChange(mode: SourceMode) {
        if (mode == SourceMode.SHEET) {
            syncEngineSheet()
            if (sheetSlots.isEmpty()) {
                screen.setStatus("‘얼굴 사진 추가’ 또는 ‘시트 1장 자동 분할’로 시트를 만들어 주세요", Ui.MUTED)
            }
        } else {
            engineOrNull()?.setSheet(emptyList())
            if (sourceFace == null) {
                screen.setStatus("바꿔 넣을 얼굴 사진을 골라 주세요", Ui.MUTED)
            }
        }
    }

    /** 시트 칸을 화면·엔진에 반영하고 미리보기를 다시 만든다. */
    private fun applySlots(slots: List<SheetSlot>, status: String, tone: Int) {
        sheetSlots = slots.take(CharacterSheet.MAX_SLOTS)
        screen.showSheet(sheetSlots, status, tone)
        syncEngineSheet()
        if (videoMeta != null) schedulePreview(0)
    }

    /** 화면의 시트를 엔진에 등록 — 임베딩은 등록 때 한 번만 투영한다. */
    private fun syncEngineSheet() {
        val e = engineOrNull() ?: return
        if (screen.state.sourceMode != SourceMode.SHEET || sheetSlots.isEmpty()) {
            e.setSheet(emptyList())
            return
        }
        val resolved = ArrayList<SheetSlot>(sheetSlots.size)
        val faces = ArrayList<SheetFace>(sheetSlots.size)
        for (slot in sheetSlots) {
            val latent = if (slot.latent.size == 512) slot.latent else {
                try {
                    e.project(slot.embedding)
                } catch (t: Throwable) {
                    continue
                }
            }
            val filled = if (slot.latent.size == 512) slot else slot.withLatent(latent)
            resolved.add(filled)
            faces.add(SheetFace(slot.id, slot.yaw, slot.embedding, latent))
        }
        sheetSlots = resolved
        e.setSheet(faces)
        val current = screen.optionsForTest()
        e.options = current
    }

    private fun slotOf(face: ExtractedFace, index: Int): SheetSlot = SheetSlot(
        id = java.util.UUID.randomUUID().toString().replace("-", "").take(10),
        yaw = face.yaw,
        embedding = face.embedding,
        latent = face.latent,
        thumb = face.argb,
        thumbWidth = face.width,
        thumbHeight = face.height,
        detected = face.detected,
    )

    /** 갤러리 사진 → 회전(EXIF) 반영, 긴 변 [maxLong] 이하로 축소. */
    private fun decodePhoto(uri: Uri, maxLong: Int = 1600): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        val long = maxOf(opts.outWidth, opts.outHeight)
        var sample = 1
        while (long / sample > maxLong) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null
        val degrees = try {
            contentResolver.openInputStream(uri)?.use { input ->
                when (ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (t: Throwable) {
            0
        }
        if (degrees == 0) return raw
        val m = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    // ---------- 원본 영상 ----------

    private fun loadVideo(uri: Uri) {
        screen.setStatus("영상 정보 확인 중…", Ui.MUTED)
        thread(name = "faceswap-video") {
            try {
                val meta = VideoProbe.read(this, uri) ?: throw IllegalStateException("영상을 읽을 수 없습니다")
                val name = queryName(uri)
                val withName = meta.copy(fileName = name)
                val frame = VideoProbe.posterFrame(this, uri)
                val bmp = frame?.let { bitmapOf(it.argb, it.width, it.height) }
                runOnUiThread {
                    videoMeta = withName
                    videoUri = uri
                    poster = frame
                    screen.noteVideoMeta(withName)
                    screen.setVideo(withName, bmp)
                    val (w, h) = withName.displaySize()
                    screen.setStatus(
                        "영상 준비 완료 · ${w}×${h} · ${withName.durationLabel()} — 합성 결과를 먼저 확인하세요",
                        Ui.MINT,
                    )
                    schedulePreview(0)
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "video-load", t)
                runOnUiThread { screen.setVideoError("영상 불러오기 실패: ${t.message ?: "알 수 없는 오류"}") }
            }
        }
    }

    private fun queryName(uri: Uri): String {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else ""
            } ?: uri.lastPathSegment.orEmpty()
        } catch (t: Throwable) {
            uri.lastPathSegment.orEmpty()
        }
    }

    // ---------- 미리보기 ----------

    override fun onOptionsChanged() {
        if (!::screen.isInitialized) return
        val e = engineOrNull()
        if (e != null) {
            e.options = screen.optionsForTest()
            screen.setEngineNote("추론 가속: ${e.acceleratorLabel} · 검출 ${screen.optionsForTest().detectSize}px")
        }
        schedulePreview(260)
    }

    private fun schedulePreview(delayMs: Long) {
        if (testMode || encoding || SwapJob.isRunning()) return
        pendingPreview?.let { previewHandler.removeCallbacks(it) }
        val runnable = Runnable { renderPreview() }
        pendingPreview = runnable
        previewHandler.postDelayed(runnable, delayMs)
    }

    /** 대표 프레임에 실제 AI 추론을 걸어 결과를 먼저 보여 준다(인코딩 없음). */
    private fun renderPreview() {
        if (encoding || SwapJob.isRunning()) return
        val frame = poster ?: return
        if (!screen.state.hasSource()) return
        val e = engineOrNull() ?: return
        val options = screen.optionsForTest()
        val generation = ++previewGeneration
        screen.setPreview(null, "AI가 미리보기를 만드는 중… 첫 한 번은 합성 모델(554MB)을 여는 데 시간이 걸립니다")
        thread(name = "faceswap-preview") {
            if (!gate.enter()) return@thread
            try {
                val w = frame.width
                val h = frame.height
                val argb = frame.argb.copyOf()
                e.reset()
                val t0 = System.currentTimeMillis()
                val stats = e.swap(argb, w, h, options)
                val ms = System.currentTimeMillis() - t0
                measuredFrameMs = ms
                val bmp = bitmapOf(argb, w, h)
                runOnUiThread {
                    if (generation != previewGeneration) return@runOnUiThread
                    val note = if (stats.painted > 0) {
                        "AI 합성 미리보기 · 얼굴 ${stats.faces}개 · 이 프레임 ${ms}ms (검출 ${stats.detectMs}ms + 추론 ${stats.inferMs}ms)"
                    } else {
                        "영상에서 얼굴을 찾지 못했습니다 — 다른 영상으로 시도해 주세요"
                    }
                    screen.setPreview(bmp, note, if (stats.painted > 0) Ui.MINT else Ui.DANGER)
                    if (stats.painted > 0) {
                        screen.setMeasuredFrameMs(measuredFrameMs)
                        screen.setStatus("AI 합성 결과 — 마음에 들면 시작하세요", Ui.MINT)
                    } else {
                        screen.setStatus("영상 얼굴 감지 실패", Ui.AMBER)
                    }
                }
            } catch (t: Throwable) {
                CrashBook.record(this, "preview", t)
                runOnUiThread {
                    if (generation != previewGeneration) return@runOnUiThread
                    screen.setPreview(null, "미리보기 실패: ${CrashBook.friendly(t)}", Ui.DANGER)
                }
            } finally {
                gate.exit()
            }
        }
    }

    private fun bitmapOf(argb: IntArray, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)

    // ---------- 콜백 ----------

    override fun onPickFace() {
        if (engineOrNull() == null) {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        facePicker.launch("image/*")
    }

    override fun onPickVideo() = videoPicker.launch("video/*")

    override fun onStartSwap() {
        if (SwapJob.isRunning()) return
        if (!screen.state.canStart()) {
            screen.setStatus("AI 모델·얼굴(또는 시트)·영상을 모두 준비해 주세요", Ui.AMBER)
            return
        }
        if (VideoStore.needsLegacyPermission() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        startEncode()
    }

    override fun onCancel() {
        if (!SwapJob.isRunning()) return
        SwapJob.cancel()
    }

    override fun onShare() {
        val saved = screen.savedVideo()
        val uri = saved?.shareUri
        if (uri == null) {
            screen.setStatus("공유할 영상이 없습니다", Ui.DANGER)
            return
        }
        try {
            startActivity(VideoStore.shareIntent(this, uri))
        } catch (t: Throwable) {
            screen.setStatus("공유할 앱을 찾지 못했습니다", Ui.DANGER)
        }
    }

    override fun onReset() {
        screen.resetAll()
        sourceFace = null
        faceThumb = null
        videoMeta = null
        videoUri = null
        poster = null
        engineOrNull()?.reset()
        screen.noteVideoMeta(null as VideoMeta?)
    }

    override fun onNoticeAction() {
        CrashBook.clear(this)
        if (::screen.isInitialized) screen.hideNotice()
    }

    /** 알림 권한(안드로이드 13+) — 거부해도 합성은 그대로 돌아간다. */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return
        try {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (ignored: Throwable) {
        }
    }

    private fun startEncode() {
        if (SwapJob.isRunning()) return
        val e = engineOrNull() ?: run {
            screen.setStatus("AI 모델을 먼저 받아 주세요", Ui.AMBER)
            return
        }
        val meta = videoMeta ?: return
        val uri = videoUri ?: return
        encoding = true
        val options = screen.optionsForTest()
        val preset = screen.state.preset
        e.options = options
        e.reset()
        syncEngineSheet()
        ensureNotificationPermission()
        screen.setBusy(0, "AI 합성 준비 중 · 화면을 꺼도 계속됩니다")
        screen.setStatus(
            "${preset.label} 프리셋(${preset.detail}) · 화면을 꺼도, 다른 앱을 써도 합성은 계속됩니다",
            Ui.MINT,
        )
        SwapJob.observer = this
        SwapJob.prepare(
            SwapJob.Request(
                context = applicationContext,
                engine = e,
                uri = uri,
                meta = meta,
                options = options,
                quality = screen.state.quality,
                name = VideoNaming.fileName(),
                outputFpsCap = preset.fpsCap,
                presetLabel = "${preset.label} ${preset.detail}",
                release = { closeEngine() },
            ),
        )
        val started = SwapService.start(this)
        if (!started) {
            // 포그라운드 서비스를 못 띄우는 OEM 제한 — 그래도 액티비티 밖 스레드에서 끝까지 간다.
            SwapJob.launchPending()
        } else {
            // 서비스가 뜨지 못한 드문 경우를 대비한 안전장치(중복 호출은 무시된다).
            previewHandler.postDelayed({
                if (SwapJob.state.phase == SwapJob.Phase.IDLE) SwapJob.launchPending()
            }, 1500)
        }
    }

    // ---------- SwapJob 진행률 ----------

    override fun onSwapState(state: SwapJob.State) {
        if (!::screen.isInitialized) return
        when (state.phase) {
            SwapJob.Phase.IDLE -> Unit
            SwapJob.Phase.RUNNING -> {
                encoding = true
                screen.setBusy(state.percent, state.text)
            }
            SwapJob.Phase.DONE -> {
                encoding = false
                screen.setBusy(null, "저장 완료")
                val saved = state.saved
                if (saved != null) {
                    screen.showResult(saved, state.durationLabel, state.detail)
                    screen.setStatus(state.text, Ui.MINT)
                    Toast.makeText(this, state.text, Toast.LENGTH_SHORT).show()
                } else {
                    screen.setStatus(state.text, Ui.AMBER)
                }
            }
            SwapJob.Phase.FAILED -> {
                encoding = false
                val message = state.message ?: "알 수 없는 오류"
                screen.setBusy(null, "실패")
                screen.setStatus("합성 실패 — $message", Ui.DANGER)
                CrashBook.record(this, "encode-notice", IllegalStateException(message))
            }
            SwapJob.Phase.CANCELLED -> {
                encoding = false
                screen.setBusy(null, state.text)
            }
        }
    }

    // ---------- 테스트·검수용 ----------

    fun screenForTest(): FaceSwapScreen = screen

    fun setModelsForTest(dir: File) {
        models = ModelRepository(dir)
        refreshModelState()
    }

    fun modelsForTest(): ModelRepository = models

    fun engineForTest(): FaceEngine? = engineOrNull()

    fun setPosterForTest(frame: PosterFrame, meta: VideoMeta) {
        poster = frame
        videoMeta = meta
        screen.noteVideoMeta(meta)
        screen.setVideo(meta, bitmapOf(frame.argb, frame.width, frame.height))
    }

    fun setSourceFaceForTest(face: SourceFace, thumb: Bitmap) {
        sourceFace = face
        faceThumb = thumb
        screen.setFace(thumb, "AI 얼굴 인식 완료 · 얼굴 ${face.faces}개")
    }

    fun setSheetForTest(slots: List<SheetSlot>, status: String = "시트 등록 완료") {
        applySlots(slots, status, Ui.MINT)
    }

    fun sheetForTest(): List<SheetSlot> = sheetSlots

    fun sheetStoreForTest(): CharacterSheetStore = sheetStore

    fun setSheetImageForTest(argb: IntArray, w: Int, h: Int) {
        sheetImage = SheetImage(argb, w, h)
        screen.setSheetImageReady(true)
    }

    fun setSavedSheetsForTest(list: List<kr.moon.faceswap.core.SheetInfo>) {
        screen.setSavedSheets(list)
    }

    fun setBusyForTest(percent: Int?) {
        encoding = percent != null
        screen.setBusy(percent, if (percent == null) "대기" else "AI 합성 중 $percent%")
    }

    fun showResultForTest(saved: SavedVideo, detail: String = "") {
        encoding = false
        screen.showResult(saved, "0:12", detail)
    }

    fun previewBitmapForTest(): Bitmap? = screen.preview.drawable?.let {
        (it as? android.graphics.drawable.BitmapDrawable)?.bitmap
    }

    companion object {
        private const val SHEET_MAX_LONG = 1280

        /** Robolectric 검수 모드 — 실제 모델·인코딩을 돌리지 않는다. */
        @Volatile
        var testMode: Boolean = false
    }
}
