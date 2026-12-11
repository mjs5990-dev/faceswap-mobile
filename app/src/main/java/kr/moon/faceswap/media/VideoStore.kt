package kr.moon.faceswap.media

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 저장 파일 이름·경로 규칙 */
object VideoNaming {
    const val SUB_DIR = "FaceSwapMobile"
    const val MIME = "video/mp4"

    fun fileName(now: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        return "faceswap_${fmt.format(Date(now))}.mp4"
    }

    /** MediaStore RELATIVE_PATH (Environment.DIRECTORY_MOVIES == "Movies"). */
    fun galleryRelativeDir(): String = "Movies/$SUB_DIR"

    fun displayPath(name: String): String = "Movies/$SUB_DIR/$name"
}

class SavedVideo(val uri: Uri?, val shareUri: Uri?, val displayPath: String, val bytes: Long)

/**
 * 합성 결과를 갤러리(Movies/FaceSwapMobile)에 남기고, 바로 공유할 수 있도록 FileProvider URI 도 만든다.
 */
object VideoStore {

    fun prepareShareCopy(context: Context, source: File, name: String): File {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val target = File(dir, name)
        if (target.exists()) target.delete()
        source.copyTo(target, overwrite = true)
        return target
    }

    fun shareUri(context: Context, shareFile: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)

    fun shareIntent(context: Context, shareUri: Uri): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = VideoNaming.MIME
            putExtra(Intent.EXTRA_STREAM, shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "영상 공유").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /**
     * MediaStore 저장. Android 10+ 는 RELATIVE_PATH + IS_PENDING,
     * 9 이하에서는 공용 Movies 폴더에 직접 쓰고 스캔한다.
     */
    fun saveToGallery(context: Context, source: File, name: String): Uri? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, VideoNaming.MIME)
                put(MediaStore.Video.Media.RELATIVE_PATH, VideoNaming.galleryRelativeDir())
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: return null
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                return null
            }
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri
        }
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            VideoNaming.SUB_DIR,
        )
        if (!dir.exists() && !dir.mkdirs()) return null
        val target = File(dir, name)
        try {
            FileOutputStream(target).use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            }
        } catch (t: Throwable) {
            return null
        }
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(VideoNaming.MIME), null)
        return Uri.fromFile(target)
    }

    fun needsLegacyPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    fun workFile(context: Context, name: String): File {
        val dir = File(context.cacheDir, "encode").apply { mkdirs() }
        return File(dir, name)
    }
}
