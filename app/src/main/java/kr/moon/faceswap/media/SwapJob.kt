package kr.moon.faceswap.media

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kr.moon.faceswap.ai.FaceEngine
import kr.moon.faceswap.core.CrashBook
import kr.moon.faceswap.core.JobJournal
import kr.moon.faceswap.core.Quality
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.VideoMeta
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 합성 작업 한 건의 **주인**.
 *
 * v2.0 은 합성 스레드를 액티비티가 직접 들고 있었다. 화면이 꺼지거나 사용자가 다른 앱으로
 * 가면 (1) 액티비티가 사라지고 (2) 그 `onDestroy` 가 모델을 닫아 버려 진행 중이던 합성이
 * native 크래시로 앱을 통째로 죽였다. 그래서 작업을 액티비티 밖(프로세스 전역 객체)으로
 * 옮기고, 살아 있게 하는 일은 [SwapService] 가 맡는다.
 *
 * - 액티비티는 [observer] 로 진행률만 받아 화면에 그린다(없어도 작업은 계속된다).
 * - [SwapService] 는 [notifier] 로 알림을 갱신하고, 끝나면 스스로 내려간다.
 * - 진행률은 [JobJournal] 에 적혀서, 프로세스가 강제 종료돼도 다음 실행에 흔적이 남는다.
 */
object SwapJob {

    enum class Phase { IDLE, RUNNING, DONE, FAILED, CANCELLED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val percent: Int = 0,
        val text: String = "",
        val saved: SavedVideo? = null,
        val message: String? = null,
        val durationLabel: String = "",
        /** 결과 카드에 보여 줄 부가 정보(예: 원본 480프레임 중 240프레임 합성). */
        val detail: String = "",
    ) {
        val running: Boolean get() = phase == Phase.RUNNING
        val finished: Boolean get() = phase == Phase.DONE || phase == Phase.FAILED || phase == Phase.CANCELLED
    }

    /** 화면이 넘겨 주는 작업 명세. */
    class Request(
        val context: Context,
        val engine: FaceEngine,
        val uri: Uri,
        val meta: VideoMeta,
        val options: SwapOptions,
        val quality: Quality,
        val name: String,
        /** 출력 fps 상한 — 속도 프리셋. */
        val outputFpsCap: Int = 30,
        /** journal·알림에 남길 프리셋 이름. */
        val presetLabel: String = "",
        /** 화면 없이 끝났을 때 엔진을 닫아 메모리를 돌려주는 일. */
        val release: () -> Unit = {},
    )

    interface Observer {
        fun onSwapState(state: State)
    }

    const val JOURNAL_FILE = "job_journal.txt"

    @Volatile
    var state: State = State()
        private set

    /** 화면(액티비티). 사라지면 null. */
    @Volatile
    var observer: Observer? = null

    /** 알림(SwapService). 화면이 없어도 진행률을 보여 준다. */
    @Volatile
    var notifier: ((State) -> Unit)? = null

    private val cancelFlag = AtomicBoolean(false)
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())

    private var pending: Request? = null
    private var worker: Thread? = null

    /** 액티비티가 없을 때 엔진을 닫는 책임(메모리 회수). */
    @Volatile
    var onIdle: (() -> Unit)? = null

    fun isRunning(): Boolean = state.running

    fun journal(context: Context): JobJournal = JobJournal(File(context.filesDir, JOURNAL_FILE))

    /** 실행 예약 — 실제 시작은 서비스([swapService])가 부른다. */
    fun prepare(request: Request) {
        synchronized(lock) {
            cancelFlag.set(false)
            pending = request
            onIdle = request.release
        }
        publish(State(Phase.IDLE, 0, "AI 합성 준비 중"))
    }

    /**
     * 예약된 작업을 실제로 시작한다. 이미 돌고 있으면 아무 일도 하지 않는다(중복 호출 안전).
     * @return 시작했으면 true
     */
    fun launchPending(): Boolean {
        val request: Request
        synchronized(lock) {
            if (worker != null) return false
            request = pending ?: return false
            val thread = Thread({ run(request) }, "faceswap-encode")
            worker = thread
            thread.start()
        }
        return true
    }

    /** 취소 요청 — 다음 프레임에서 멈추고 파일을 지운다. */
    fun cancel() {
        if (!state.running) return
        cancelFlag.set(true)
        publish(state.copy(text = "중단하는 중…"))
    }

    /** 끝난 결과를 화면에서 지울 때. */
    fun clear() {
        synchronized(lock) {
            if (worker != null) return
            pending = null
        }
        state = State()
        notifier?.invoke(state)
    }

    private fun run(request: Request) {
        val journal = journal(request.context)
        val meta = request.meta
        journal.begin(
            "encode",
            "${request.name} · ${meta.durationLabel()} · ${request.quality.label}" +
                (if (request.presetLabel.isNotEmpty()) " · ${request.presetLabel}" else ""),
        )
        publish(State(Phase.RUNNING, 0, "AI 합성 준비 중", durationLabel = meta.durationLabel()))
        var finished = false
        try {
            val work = VideoStore.workFile(request.context, request.name)
            val result = FaceSwapEncoder(
                swapper = request.engine,
                options = request.options,
                quality = request.quality,
                outputFpsCap = request.outputFpsCap,
            ).encode(
                context = request.context,
                uri = request.uri,
                outFile = work,
                meta = meta,
                onProgress = { percent, text ->
                    journal.beat(percent, text)
                    publish(State(Phase.RUNNING, percent, text, durationLabel = meta.durationLabel()))
                },
                isCancelled = { cancelFlag.get() },
            )
            val shareCopy = VideoStore.prepareShareCopy(request.context, result.file, request.name)
            val galleryUri = VideoStore.saveToGallery(request.context, result.file, request.name)
            val saved = SavedVideo(
                uri = galleryUri,
                shareUri = VideoStore.shareUri(request.context, shareCopy),
                displayPath = VideoNaming.displayPath(request.name),
                bytes = result.file.length(),
            )
            val note = if (galleryUri == null) {
                "갤러리 저장에 실패했습니다 — 공유는 그대로 됩니다"
            } else {
                "Movies/FaceSwapMobile 에 저장했어요"
            }
            journal.finish()
            finished = true
            publish(
                State(
                    Phase.DONE,
                    percent = 100,
                    text = note,
                    saved = saved,
                    durationLabel = meta.durationLabel(),
                    detail = "원본 ${result.decodedFrames}프레임 중 ${result.frames}프레임 합성 · ${result.outputFps}fps",
                ),
            )
        } catch (c: FaceSwapCancelled) {
            journal.finish()
            finished = true
            publish(
                State(
                    Phase.CANCELLED,
                    percent = state.percent,
                    text = "중단했습니다 — 파일을 저장하지 않았습니다",
                    message = "중단했습니다",
                    durationLabel = meta.durationLabel(),
                ),
            )
        } catch (t: Throwable) {
            journal.finish()
            finished = true
            CrashBook.record(request.context, "encode", t)
            publish(
                State(
                    Phase.FAILED,
                    percent = state.percent,
                    text = "실패",
                    message = CrashBook.friendly(t),
                    durationLabel = meta.durationLabel(),
                ),
            )
        } finally {
            synchronized(lock) {
                worker = null
                pending = null
            }
            if (!finished) journal.finish()
            // 화면이 없으면(백그라운드에서 끝났거나 액티비티가 사라졌으면) 엔진을 닫아 메모리를 돌려준다.
            if (observer == null) {
                try {
                    onIdle?.invoke()
                } catch (ignored: Throwable) {
                }
            }
            onIdle = null
        }
    }

    private fun publish(next: State) {
        state = next
        if (Looper.myLooper() == Looper.getMainLooper()) {
            deliver(next)
        } else {
            main.post { deliver(next) }
        }
    }

    private fun deliver(next: State) {
        try {
            notifier?.invoke(next)
        } catch (ignored: Throwable) {
        }
        try {
            observer?.onSwapState(next)
        } catch (ignored: Throwable) {
        }
    }
}
