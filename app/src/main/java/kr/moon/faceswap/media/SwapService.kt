package kr.moon.faceswap.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kr.moon.faceswap.MainActivity
import kr.moon.faceswap.R

/**
 * 합성이 도는 동안 앱을 **포그라운드 서비스**로 붙잡아 두는 곳.
 *
 * v2.0 은 액티비티 스레드에서만 합성을 돌렸다. 2분 영상이 몇 시간 걸리는 동안 화면이 꺼지면
 * 앱은 '백그라운드 프로세스'가 되고, 700MB 넘게 잡고 있는 이 프로세스는 메모리 회수(LMK)의
 * 1순위라 대개 10~30분 안에 조용히 사라졌다. 이제는
 *  - 진행률이 있는 지속 알림(포그라운드 서비스, dataSync)을 띄워 OS 가 죽이지 못하게 하고,
 *  - PARTIAL_WAKE_LOCK 으로 화면이 꺼져도 CPU 가 잠들지 않게 한다.
 * 사용자가 다른 앱을 쓰거나 화면을 꺼도 합성은 끝까지 간다.
 */
class SwapService : Service() {

    companion object {
        const val CHANNEL_ID = "faceswap-encode"
        const val CHANNEL_NAME = "합성 진행"
        const val NOTIF_ID = 4711
        const val NOTIF_DONE_ID = 4712
        const val ACTION_START = "kr.moon.faceswap.action.START_SWAP"
        const val ACTION_CANCEL = "kr.moon.faceswap.action.CANCEL_SWAP"
        private const val WAKE_TAG = "faceswap:encode"
        private const val WAKE_TIMEOUT_MS = 8L * 60L * 60L * 1000L

        /** 합성 시작 — 서비스가 떠서 작업을 붙잡는다. */
        fun start(context: Context): Boolean {
            val intent = Intent(context, SwapService::class.java).setAction(ACTION_START)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, SwapService::class.java))
            } catch (ignored: Throwable) {
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false
    private var lastNotifiedPercent = -1
    private var lastNotifyAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            SwapJob.cancel()
            return START_NOT_STICKY
        }
        createChannel()
        goForeground(0, "AI 합성 준비 중")
        acquireWakeLock()
        SwapJob.notifier = { state -> onJobState(state) }
        SwapJob.launchPending()
        return START_NOT_STICKY
    }

    private fun onJobState(state: SwapJob.State) {
        when (state.phase) {
            SwapJob.Phase.RUNNING, SwapJob.Phase.IDLE -> goForeground(state.percent, state.text)
            SwapJob.Phase.DONE -> {
                goForeground(100, "저장 완료 · ${state.saved?.displayPath ?: ""}")
                postFinished("✅ AI 얼굴 합성 완료", "${state.saved?.displayPath ?: "Movies/FaceSwapMobile"} 에 저장했어요")
                finishSoon()
            }
            SwapJob.Phase.FAILED, SwapJob.Phase.CANCELLED -> {
                goForeground(state.percent, state.message ?: state.text)
                if (state.phase == SwapJob.Phase.FAILED) {
                    postFinished("합성이 중단되었습니다", state.message ?: "다시 시도해 주세요")
                }
                finishSoon()
            }
        }
    }

    /** 화면을 보고 있지 않아도 결과를 알 수 있게 남기는 알림(탭하면 앱이 열린다). */
    private fun postFinished(title: String, text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openIntent())
                .build()
            nm.notify(NOTIF_DONE_ID, notification)
        } catch (ignored: Throwable) {
        }
    }

    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        2,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun finishSoon() {
        SwapJob.notifier = null
        releaseWakeLock()
        stopForegroundCompat()
        stopSelf()
    }

    // ---------- 알림 ----------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "AI 얼굴 합성 진행률"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun goForeground(percent: Int, text: String) {
        val now = System.currentTimeMillis()
        // 프레임마다 알림을 갱신하면 알림창이 버벅인다 — 1% 또는 1초에 한 번만.
        if (percent == lastNotifiedPercent && now - lastNotifyAt < 1000L) return
        lastNotifiedPercent = percent
        lastNotifyAt = now
        val notification = build(percent, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun build(percent: Int, text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this,
            1,
            Intent(this, SwapService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pct = percent.coerceIn(0, 100)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("AI 얼굴 합성 중 · $pct%")
            .setContentText(text.ifBlank { "준비 중" })
            .setStyle(NotificationCompat.BigTextStyle().bigText("$text\n화면을 꺼도, 다른 앱을 써도 계속됩니다."))
            .setProgress(100, pct, pct <= 0)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "중단", cancel)
            .build()
    }

    private fun stopForegroundCompat() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (ignored: Throwable) {
        }
    }

    // ---------- 화면 꺼짐 방지 ----------

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_TIMEOUT_MS)
            wakeLock = lock
        } catch (t: Throwable) {
            kr.moon.faceswap.core.CrashBook.record(this, "wake-lock", t)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (ignored: Throwable) {
        }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        if (SwapJob.notifier != null) SwapJob.notifier = null
        super.onDestroy()
    }
}
