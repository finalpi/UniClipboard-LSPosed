package app.uniclipboard.engine.lsposed

import android.content.Context
import android.net.Uri
import android.os.Bundle
import app.uniclipboard.engine.UnicScreenshotStagingProvider

/**
 * Persistent configuration & live status model for Unic LSP enhancements.
 *
 * All reads/writes are serialized through [UnicScreenshotStagingProvider] (running in `:sync`)
 * so the UI process, `:sync` service, and `system_server` hook share a single source of truth
 * with instant hot-reload via `ContentResolver.notifyChange`.
 */
data class LspConfig(
  val suppressPasteToast: Boolean = true,
  val screenshotAutoCopy: Boolean = true,
  val lockscreenSync: Boolean = true,
  val screenOffReleaseMulticast: Boolean = true,
  val hookActive: Boolean = false,
  val hookCount: Int = 0,
  val hookLastSeenMs: Long = 0L,
) {
  fun toBundle(): Bundle = Bundle(7).apply {
    putBoolean(LspConfigStore.KEY_SUPPRESS_PASTE_TOAST, suppressPasteToast)
    putBoolean(LspConfigStore.KEY_SCREENSHOT_AUTO_COPY, screenshotAutoCopy)
    putBoolean(LspConfigStore.KEY_LOCKSCREEN_SYNC, lockscreenSync)
    putBoolean(LspConfigStore.KEY_SCREEN_OFF_RELEASE_MULTICAST, screenOffReleaseMulticast)
    putBoolean(LspConfigStore.KEY_HOOK_ACTIVE, hookActive)
    putInt(LspConfigStore.KEY_HOOK_COUNT, hookCount)
    putLong(LspConfigStore.KEY_HOOK_LAST_SEEN_MS, hookLastSeenMs)
  }
}

object LspConfigStore {
  private const val PREFS_NAME = "unic_lsp_config"

  const val METHOD_GET_CONFIG = "get_lsp_config"
  const val METHOD_SET_CONFIG = "set_lsp_config"
  const val METHOD_PING_HOOK = "ping_lsp_hook"

  const val KEY_SUPPRESS_PASTE_TOAST = "suppress_paste_toast"
  const val KEY_SCREENSHOT_AUTO_COPY = "screenshot_auto_copy"
  const val KEY_LOCKSCREEN_SYNC = "lockscreen_sync"
  const val KEY_SCREEN_OFF_RELEASE_MULTICAST = "screen_off_release_multicast"

  const val KEY_HOOK_ACTIVE = "hook_active"
  const val KEY_HOOK_COUNT = "hook_count"
  const val KEY_HOOK_LAST_SEEN_MS = "hook_last_seen_ms"

  @Volatile private var hookActiveInSync: Boolean = false
  @Volatile private var hookCountInSync: Int = 0
  @Volatile private var hookLastSeenMsInSync: Long = 0L

  fun providerUri(packageName: String): Uri =
    Uri.parse("content://$packageName${UnicScreenshotStagingProvider.AUTHORITY_SUFFIX}")

  fun configUri(packageName: String): Uri =
    Uri.parse("content://$packageName${UnicScreenshotStagingProvider.AUTHORITY_SUFFIX}/lsp-config")

  fun fromBundle(bundle: Bundle?): LspConfig {
    if (bundle == null) return LspConfig()
    return LspConfig(
      suppressPasteToast = bundle.getBoolean(KEY_SUPPRESS_PASTE_TOAST, true),
      screenshotAutoCopy = bundle.getBoolean(KEY_SCREENSHOT_AUTO_COPY, true),
      lockscreenSync = bundle.getBoolean(KEY_LOCKSCREEN_SYNC, true),
      screenOffReleaseMulticast = bundle.getBoolean(KEY_SCREEN_OFF_RELEASE_MULTICAST, true),
      hookActive = bundle.getBoolean(KEY_HOOK_ACTIVE, false),
      hookCount = bundle.getInt(KEY_HOOK_COUNT, 0),
      hookLastSeenMs = bundle.getLong(KEY_HOOK_LAST_SEEN_MS, 0L),
    )
  }

  /** Called inside `:sync` process when `system_server` calls [METHOD_GET_CONFIG]. */
  internal fun recordSystemServerHeartbeat(hookCount: Int) {
    hookActiveInSync = true
    if (hookCount > 0) {
      hookCountInSync = hookCount
    }
    hookLastSeenMsInSync = System.currentTimeMillis()
  }

  /** Reads persisted preferences inside `:sync` process. */
  internal fun readLocal(context: Context): LspConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return LspConfig(
      suppressPasteToast = prefs.getBoolean(KEY_SUPPRESS_PASTE_TOAST, true),
      screenshotAutoCopy = prefs.getBoolean(KEY_SCREENSHOT_AUTO_COPY, true),
      lockscreenSync = prefs.getBoolean(KEY_LOCKSCREEN_SYNC, true),
      screenOffReleaseMulticast = prefs.getBoolean(KEY_SCREEN_OFF_RELEASE_MULTICAST, true),
      hookActive = hookActiveInSync,
      hookCount = hookCountInSync,
      hookLastSeenMs = hookLastSeenMsInSync,
    )
  }

  /** Persists updated preferences synchronously inside `:sync` process. */
  internal fun writeLocal(context: Context, updates: Bundle): LspConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val editor = prefs.edit()
    if (updates.containsKey(KEY_SUPPRESS_PASTE_TOAST)) {
      editor.putBoolean(KEY_SUPPRESS_PASTE_TOAST, updates.getBoolean(KEY_SUPPRESS_PASTE_TOAST, true))
    }
    if (updates.containsKey(KEY_SCREENSHOT_AUTO_COPY)) {
      editor.putBoolean(KEY_SCREENSHOT_AUTO_COPY, updates.getBoolean(KEY_SCREENSHOT_AUTO_COPY, true))
    }
    if (updates.containsKey(KEY_LOCKSCREEN_SYNC)) {
      editor.putBoolean(KEY_LOCKSCREEN_SYNC, updates.getBoolean(KEY_LOCKSCREEN_SYNC, true))
    }
    if (updates.containsKey(KEY_SCREEN_OFF_RELEASE_MULTICAST)) {
      editor.putBoolean(
        KEY_SCREEN_OFF_RELEASE_MULTICAST,
        updates.getBoolean(KEY_SCREEN_OFF_RELEASE_MULTICAST, true),
      )
    }
    editor.commit()
    return readLocal(context)
  }

  fun isScreenOffReleaseMulticast(context: Context): Boolean =
    readLocal(context).screenOffReleaseMulticast

  /** Safe cross-process read for UI Activity. */
  fun fetchViaProvider(context: Context): LspConfig {
    return runCatching {
      val res = context.contentResolver.call(
        providerUri(context.packageName),
        METHOD_GET_CONFIG,
        null,
        null,
      )
      fromBundle(res)
    }.getOrElse { readLocal(context) }
  }

  /** Safe cross-process write for UI Activity; triggers hot-reload in `:sync` and `system_server`. */
  fun updateViaProvider(context: Context, key: String, value: Boolean): LspConfig {
    val payload = Bundle(1).apply { putBoolean(key, value) }
    return runCatching {
      val res = context.contentResolver.call(
        providerUri(context.packageName),
        METHOD_SET_CONFIG,
        null,
        payload,
      )
      fromBundle(res)
    }.getOrElse { writeLocal(context, payload) }
  }

  /** Prompts `system_server`'s ContentObserver to check in so UI can verify live hook status. */
  fun pingHookViaProvider(context: Context) {
    runCatching {
      context.contentResolver.call(
        providerUri(context.packageName),
        METHOD_PING_HOOK,
        null,
        null,
      )
    }
  }
}
