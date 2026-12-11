package kr.moon.faceswap.core

/**
 * AI 엔진을 쓰는 작업 수를 세는 문.
 *
 * v2.0 은 액티비티가 사라질 때(`onDestroy`) 무조건 `engine.close()` 를 불렀다.
 * 그 순간 합성 스레드가 ONNX 세션 안에서 돌고 있었다면 **이미 해제된 native 메모리**를
 * 읽어 프로세스가 그대로 죽는다(대화상자도 없이 앱만 사라짐). 그래서
 * "쓰는 사람이 0명일 때만 닫는다"를 한 곳에서 보장한다.
 */
class EngineGate {

    private var users = 0
    private var closed = false

    @Synchronized
    fun enter(): Boolean {
        if (closed) return false
        users++
        return true
    }

    @Synchronized
    fun exit() {
        if (users > 0) users--
    }

    @Synchronized
    fun isBusy(): Boolean = users > 0

    @Synchronized
    fun isClosed(): Boolean = closed

    /** 새 엔진을 만들었을 때(모델을 다시 받은 경우 등). */
    @Synchronized
    fun reopen() {
        closed = false
    }

    /**
     * 쓰는 작업이 하나도 없을 때만 닫는다.
     * @return 실제로 닫았으면 true (다른 스레드가 쓰는 중이면 false)
     */
    @Synchronized
    fun closeIfIdle(close: () -> Unit): Boolean {
        if (closed) return false
        if (users > 0) return false
        closed = true
        close()
        return true
    }

    /** 비상 정지(프로세스 종료 직전 등) — 쓰는 작업이 있어도 닫는다. */
    @Synchronized
    fun forceClose(close: () -> Unit) {
        if (closed) return
        closed = true
        close()
    }
}
