package app.uniclipboard.engine

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import app.uniclipboard.engine.lsposed.LspConfigStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Privileged helper ContentProvider inside Unic (`app.uniclipboard.android:sync`) invoked only by
 * our built-in `system_server` LSPosed hook ([app.uniclipboard.engine.lsposed.UnicClipboardSystemHook])
 * to stage freshly taken screenshots into Unic's own `FileProvider` cache.
 *
 * Staging into `${applicationId}.unic.fileprovider` (`unic-cache/lsp-screenshots/`) and writing the
 * resulting URI to `ClipboardService` with Unic's app UID as clip owner allows Android's
 * `UriGrantsManagerService` to grant temporary read permissions natively to all pasting apps AND
 * lets Unic capture and sync the screenshot immediately without storage permissions.
 */
class UnicScreenshotStagingProvider : ContentProvider() {

  override fun onCreate(): Boolean = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    val callingUid = Binder.getCallingUid()
    if (callingUid != Process.SYSTEM_UID &&
      callingUid != Process.myUid() &&
      callingUid != Process.ROOT_UID
    ) {
      throw SecurityException("Caller uid=$callingUid is not allowed to stage clipboard screenshots")
    }
    if (method == METHOD_ENSURE_SYNC_ALIVE) {
      val ctx = context ?: return null
      val (started, reason) = ensureSyncServiceRunningIfAllowed(ctx)
      return Bundle(2).apply {
        putBoolean(RESULT_STARTED, started)
        putString(RESULT_REASON, reason)
      }
    }
    if (method == LspConfigStore.METHOD_GET_CONFIG) {
      val ctx = context ?: return null
      if (callingUid == Process.SYSTEM_UID) {
        val hookCount = extras?.getInt(LspConfigStore.KEY_HOOK_COUNT, 0) ?: 0
        LspConfigStore.recordSystemServerHeartbeat(hookCount)
      }
      return LspConfigStore.readLocal(ctx).toBundle()
    }
    if (method == LspConfigStore.METHOD_SET_CONFIG) {
      val ctx = context ?: return null
      if (extras == null) return LspConfigStore.readLocal(ctx).toBundle()
      val updated = LspConfigStore.writeLocal(ctx, extras)
      BackgroundSyncService.onMulticastPolicyChanged(ctx)
      runCatching {
        ctx.contentResolver.notifyChange(LspConfigStore.configUri(ctx.packageName), null)
      }
      return updated.toBundle()
    }
    if (method == LspConfigStore.METHOD_PING_HOOK) {
      val ctx = context ?: return null
      runCatching {
        ctx.contentResolver.notifyChange(LspConfigStore.configUri(ctx.packageName), null)
      }
      return LspConfigStore.readLocal(ctx).toBundle()
    }
    if (method != METHOD_STAGE || extras == null) return null
    val ctx = context ?: return null

    val mediaId = extras.getLong(EXTRA_MEDIA_ID, 0L)
    val displayName = extras.getString(EXTRA_DISPLAY_NAME)
    val rawMime = extras.getString(EXTRA_MIME_TYPE)
    val mediaUriStr = extras.getString(EXTRA_MEDIA_URI)

    @Suppress("DEPRECATION")
    val pfd: ParcelFileDescriptor? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      extras.getParcelable(EXTRA_FD, ParcelFileDescriptor::class.java)
    } else {
      extras.getParcelable(EXTRA_FD)
    }
    val mediaUri = mediaUriStr?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
    if (pfd == null && mediaUri == null) {
      Log.w(TAG, "Missing both fd and mediaUri for screenshot mediaId=$mediaId")
      return null
    }

    val effectiveMime = normalizeMimeType(rawMime, displayName)
    val fileName = resolveStagedFileName(mediaId, displayName, effectiveMime)
    val stageDir = File(File(ctx.cacheDir, "unic-cache"), CACHE_SUBDIR).apply { mkdirs() }
    val targetFile = File(stageDir, fileName)
    val tempFile = File(stageDir, "$fileName.tmp")

    val copiedBytes = try {
      val copied = if (pfd != null) {
        pfd.use { descriptor ->
          FileInputStream(descriptor.fileDescriptor).use { input ->
            copyBoundedToTemp(input, tempFile)
          }
        }
      } else {
        ctx.contentResolver.openInputStream(mediaUri!!)?.use { input ->
          copyBoundedToTemp(input, tempFile)
        } ?: 0L
      }
      if (copied <= 0L) {
        tempFile.delete()
        Log.w(TAG, "Copied 0 bytes for screenshot mediaId=$mediaId uri=$mediaUriStr")
        return null
      }
      if (targetFile.exists()) targetFile.delete()
      if (!tempFile.renameTo(targetFile)) {
        tempFile.copyTo(targetFile, overwrite = true)
        tempFile.delete()
      }
      copied
    } catch (t: Throwable) {
      runCatching { pfd?.close() }
      runCatching { tempFile.delete() }
      Log.w(TAG, "Failed staging screenshot mediaId=$mediaId uri=$mediaUriStr", t)
      return null
    }

    pruneOldStagedFiles(stageDir, keepFile = targetFile)

    val fileProviderUri = runCatching {
      FileProvider.getUriForFile(ctx, "${ctx.packageName}.unic.fileprovider", targetFile)
    }.onFailure {
      Log.w(TAG, "FileProvider.getUriForFile failed for ${targetFile.name}", it)
    }.getOrNull() ?: return null

    // If `:sync` was just cold-started by this staging call after an LMK kill, revive sync now
    // so the staged screenshot is observed and synced immediately.
    ensureSyncServiceRunningIfAllowed(ctx)

    return Bundle(3).apply {
      putString(RESULT_URI, fileProviderUri.toString())
      putString(RESULT_MIME_TYPE, effectiveMime)
      putLong(RESULT_BYTES, copiedBytes)
    }
  }

  private fun ensureSyncServiceRunningIfAllowed(ctx: Context): Pair<Boolean, String> {
    val app = ctx.applicationContext
    if (!BackgroundSyncPrefs.isEffectivelyEnabled(app)) {
      return false to "disabled"
    }
    if (ServiceStopRecord.lastReason(app) in ServiceStopRecord.USER_CHOSEN) {
      return false to "user_stopped"
    }
    if (BackgroundSyncService.running) {
      return false to "already_running"
    }
    if (!BackgroundSyncPrefs.foregroundNotification(app)) {
      UnicEngineHost.ensureHeadlessEngineStarted(app)
      Log.i(TAG, "Self-heal started headless Go Engine without FGS")
      return true to "headless_started"
    }
    return try {
      BackgroundSyncService.start(app, headlessRecovery = true)
      Log.i(TAG, "Self-heal started BackgroundSyncService (headless recovery)")
      true to "fgs_started"
    } catch (t: Throwable) {
      Log.w(TAG, "Self-heal failed starting BackgroundSyncService: ${t.javaClass.simpleName}")
      false to "start_failed"
    }
  }

  private fun copyBoundedToTemp(input: java.io.InputStream, tempFile: File): Long {
    var total = 0L
    FileOutputStream(tempFile).use { output ->
      val buf = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (n == 0) continue
        total += n
        if (total > MAX_BYTES) {
          throw IllegalStateException("Screenshot exceeds max staging size ($MAX_BYTES bytes)")
        }
        output.write(buf, 0, n)
      }
      output.fd.sync()
    }
    return total
  }

  private fun pruneOldStagedFiles(stageDir: File, keepFile: File) {
    runCatching {
      stageDir.listFiles()?.forEach { f ->
        if (f.name.endsWith(".tmp") && f != keepFile) f.delete()
      }
      val staged = stageDir.listFiles()
        ?.filter { it.isFile && !it.name.endsWith(".tmp") }
        ?.sortedByDescending { it.lastModified() }
        ?: return
      if (staged.size > MAX_CACHED_FILES) {
        for (old in staged.drop(MAX_CACHED_FILES)) {
          if (old.absolutePath != keepFile.absolutePath) old.delete()
        }
      }
    }
  }

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
  override fun update(
    uri: Uri,
    values: ContentValues?,
    selection: String?,
    selectionArgs: Array<out String>?,
  ): Int = 0

  companion object {
    private const val TAG = "UnicLspStage"

    const val AUTHORITY_SUFFIX = ".unic.screenshot.staging"
    const val METHOD_STAGE = "stage_screenshot"
    const val METHOD_ENSURE_SYNC_ALIVE = "ensure_sync_alive"
    const val CACHE_SUBDIR = "lsp-screenshots"

    const val EXTRA_FD = "fd"
    const val EXTRA_MEDIA_URI = "mediaUri"
    const val EXTRA_MEDIA_ID = "mediaId"
    const val EXTRA_DISPLAY_NAME = "displayName"
    const val EXTRA_MIME_TYPE = "mimeType"

    const val RESULT_URI = "uri"
    const val RESULT_MIME_TYPE = "mimeType"
    const val RESULT_BYTES = "bytes"
    const val RESULT_STARTED = "started"
    const val RESULT_REASON = "reason"

    private const val MAX_BYTES = 64L * 1024L * 1024L
    private const val MAX_CACHED_FILES = 6

    internal fun normalizeMimeType(mimeType: String?, displayName: String?): String {
      val clean = mimeType?.trim()?.lowercase()?.substringBefore(';').orEmpty()
      if (clean.startsWith("image/") && clean != "image/*") {
        return if (clean == "image/jpg") "image/jpeg" else clean
      }
      val ext = displayName?.substringAfterLast('.', "")?.trim()?.lowercase().orEmpty()
      return when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "bmp" -> "image/bmp"
        else -> "image/png"
      }
    }

    internal fun resolveStagedFileName(
      mediaId: Long,
      displayName: String?,
      mimeType: String?,
    ): String {
      val normalizedMime = normalizeMimeType(mimeType, displayName)
      val ext = when (normalizedMime) {
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/bmp" -> "bmp"
        else -> "png"
      }
      val safeId = if (mediaId > 0L) mediaId else System.currentTimeMillis()
      return "screenshot_$safeId.$ext"
    }
  }
}
