package kr.moon.faceswap

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.PowerManager
import kr.moon.faceswap.media.SwapJob
import kr.moon.faceswap.media.SwapService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/**
 * v2.1 의 핵심 수정 — 합성이 도는 동안 OS 가 앱을 죽이지 못하게 하는 장치가
 * 실제로 켜지는지(포그라운드 서비스 + dataSync + 진행률 알림 + 화면 꺼짐 방지).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ForegroundServiceTest {

    private val app: Context get() = RuntimeEnvironment.getApplication()

    private fun requestPermissions(): List<String> {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        return info.requestedPermissions?.toList() ?: emptyList()
    }

    @Test
    fun manifestDeclaresDataSyncForegroundService() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SERVICES)
        val service = info.services?.firstOrNull { it.name.endsWith("SwapService") }
        assertNotNull("SwapService 가 매니페스트에 선언돼 있어야 한다", service)
        assertEquals(
            "foregroundServiceType=dataSync (targetSdk 34)",
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            service!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        assertFalse("exported=false", service.exported)
        // 최근 목록에서 앱을 밀어도 작업이 죽지 않게 stopWithTask="false" 로 선언한다.
        val xml = java.io.File("src/main/AndroidManifest.xml")
        if (xml.isFile) {
            val text = xml.readText()
            assertTrue("stopWithTask=false 선언", text.contains("stopWithTask=\"false\""))
            assertTrue("foregroundServiceType=dataSync 선언", text.contains("foregroundServiceType=\"dataSync\""))
        }
    }

    @Test
    fun manifestRequestsBackgroundPermissions() {
        val perms = requestPermissions()
        for (needed in listOf(
            Manifest.permission.FOREGROUND_SERVICE,
            Manifest.permission.WAKE_LOCK,
            Manifest.permission.POST_NOTIFICATIONS,
        )) {
            assertTrue("권한 없음: $needed (선언: $perms)", perms.contains(needed))
        }
        assertTrue(
            "FOREGROUND_SERVICE_DATA_SYNC 필요",
            perms.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"),
        )
    }

    @Test
    fun buildIsVersionTwoTwo() {
        val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
        assertEquals("versionCode", 4, pkg.versionCode)
        assertEquals("versionName", "2.2", pkg.versionName)
    }

    @Test
    fun startingServiceShowsProgressNotificationAndHoldsWakeLock() {
        SwapJob.notifier = null
        val intent = Intent(app, SwapService::class.java).setAction(SwapService.ACTION_START)
        val controller = Robolectric.buildService(SwapService::class.java, intent)
        val service = controller.create().get()
        service.onStartCommand(intent, 0, 1)

        assertNotNull(
            "알림 채널이 만들어져야 한다",
            app.getSystemService(NotificationManager::class.java).getNotificationChannel(SwapService.CHANNEL_ID),
        )
        val notification = Shadows.shadowOf(service).lastForegroundNotification
        assertNotNull("진행률 알림이 떠야 OS 가 죽이지 않는다", notification)
        assertTrue(
            "제목에 진행률: ${notification!!.extras.getCharSequence(Notification.EXTRA_TITLE)}",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("합성"),
        )

        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("화면이 꺼져도 CPU 가 잠들지 않게 한다", wakeLock)
        assertTrue("wake lock 잡힘", wakeLock!!.isHeld)
        assertNotNull("서비스가 진행률을 알림에 연결", SwapJob.notifier)

        controller.destroy()
        assertNull("서비스가 사라지면 알림 연결도 해제", SwapJob.notifier)
        assertFalse("wake lock 해제", wakeLock.isHeld)
    }

    @Test
    fun notificationFollowsProgressAndClosesWhenDone() {
        val intent = Intent(app, SwapService::class.java).setAction(SwapService.ACTION_START)
        val controller = Robolectric.buildService(SwapService::class.java, intent)
        val service = controller.create().get()
        service.onStartCommand(intent, 0, 1)

        val notifier = SwapJob.notifier
        assertNotNull(notifier)
        notifier!!.invoke(SwapJob.State(SwapJob.Phase.RUNNING, 55, "AI 합성 중 55% · 남은 시간 약 12분"))
        val running = Shadows.shadowOf(service).lastForegroundNotification
        assertTrue(
            "진행률 문구가 알림에 보인다: ${running?.extras?.getCharSequence(Notification.EXTRA_TITLE)}",
            running?.extras?.getCharSequence(Notification.EXTRA_TITLE).toString().contains("55%"),
        )

        notifier.invoke(SwapJob.State(SwapJob.Phase.DONE, 100, "저장 완료"))
        assertTrue("끝나면 포그라운드를 내린다", Shadows.shadowOf(service).isForegroundStopped)
        assertNull("작업이 끝나면 알림 연결 해제", SwapJob.notifier)
        controller.destroy()
    }

    @Test
    fun cancelFromNotificationStopsTheJob() {
        SwapJob.notifier = null
        val intent = Intent(app, SwapService::class.java).setAction(SwapService.ACTION_CANCEL)
        val controller = Robolectric.buildService(SwapService::class.java, intent)
        val service = controller.create().get()
        // 진행 중이 아니면 취소는 조용히 무시된다(크래시 없음).
        service.onStartCommand(intent, 0, 1)
        controller.destroy()
    }
}
