package app.uniclipboard.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fork enhancement for LSPosed / privileged clipboard-whitelist environments (e.g. Noctis).
 *
 * Keeps all fork-specific logic isolated in a single file so rebasing onto upstream
 * UniClipboard stays nearly conflict-free:
 * - Auto-detects when Android natively allows background ClipboardManager reads (via an
 *   LSPosed/system whitelist), then switches to pure event-driven `OnPrimaryClipChangedListener`
 *   reads and native background `setPrimaryClip` writes (text AND images).
 * - Eliminates Shizuku 1-2s polling / `:clipboard` process, 1px overlay focus stealing, and
 *   background `logcat` subprocesses while active.
 * - Falls back automatically to upstream's configured Overlay/Shizuku mode if background
 *   clipboard access is ever revoked.
 */
internal object DirectClipboardEnhancer {
  private const val TAG = "UnicDirectClip"
  private const val PREFS_FILE = "unic.direct-enhancer"
  private const val KEY_VERIFIED = "direct_verified"
  private const val PROBE_DELAY_MS = 650L
  private const val MAX_CONSECUTIVE_NULL_CALLBACKS = 3

  private val mainHandler = Handler(Looper.getMainLooper())
  private val consecutiveNullCallbacks = AtomicInteger(0)

  @Volatile private var cachedVerified: Boolean? = null
  @Volatile private var lastDirectVersion: String? = null
  @Volatile private var pendingProbe: Runnable? = null

  private fun prefs(context: Context) =
    context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

  fun isActive(context: Context?): Boolean {
    if (context == null) return cachedVerified == true
    cachedVerified?.let { return it }
    val persisted = runCatching { prefs(context).getBoolean(KEY_VERIFIED, false) }.getOrDefault(false)
    cachedVerified = persisted
    return persisted
  }

  private fun setVerified(context: Context, verified: Boolean, onStateChanged: () -> Unit) {
    val previous = isActive(context)
    cachedVerified = verified
    runCatching { prefs(context).edit().putBoolean(KEY_VERIFIED, verified).apply() }
    if (previous != verified) {
      Log.i(TAG, "Direct background clipboard mode ${if (verified) "ENABLED" else "DISABLED"}")
      onStateChanged()
    }
  }

  /**
   * Schedules a delayed read probe while backgrounded (after focus handoff settles) so an
   * LSPosed/whitelisted device activates Direct mode automatically without needing UI changes.
   */
  fun scheduleBackgroundProbe(
    app: Context,
    isStillBackground: () -> Boolean,
    onStateChanged: () -> Unit,
  ) {
    if (isActive(app)) return
    cancelPendingProbe()
    val probe = Runnable {
      pendingProbe = null
      if (!isStillBackground()) return@Runnable
      val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@Runnable
      val clip = runCatching { cm.primaryClip }.getOrNull()
      if (clip != null && clip.itemCount > 0) {
        consecutiveNullCallbacks.set(0)
        Log.i(TAG, "Background direct clipboard read succeeded; activating event-driven mode")
        setVerified(app, true, onStateChanged)
      }
    }
    pendingProbe = probe
    mainHandler.postDelayed(probe, PROBE_DELAY_MS)
  }

  fun cancelPendingProbe() {
    pendingProbe?.let { mainHandler.removeCallbacks(it) }
    pendingProbe = null
  }

  /**
   * Seeds `observedClipboardVersion` once when headless `:sync` starts or enters background
   * with Direct mode already persisted, preventing `allowWrite` from deferring incoming
   * syncs against a `null` baseline.
   */
  fun seedBaselineIfNeeded(
    app: Context,
    observedVersion: String?,
    readClipboard: () -> Pair<AndroidClipSnapshot, String?>,
    onEmptyBaseline: () -> Unit,
    onBaselineSnapshot: (AndroidClipSnapshot, String) -> Unit,
  ) {
    if (!isActive(app) || observedVersion != null) return
    val (snapshot, version) = runCatching { readClipboard() }.getOrElse { return }
    if (version == EMPTY_CLIPBOARD_VERSION) {
      consecutiveNullCallbacks.set(0)
      lastDirectVersion = EMPTY_CLIPBOARD_VERSION
      onEmptyBaseline()
      Log.i(TAG, "Direct background baseline seeded (empty)")
    } else if (version != null && snapshot !is AndroidClipSnapshot.Empty) {
      consecutiveNullCallbacks.set(0)
      lastDirectVersion = version
      onBaselineSnapshot(snapshot, version)
      Log.i(TAG, "Direct background baseline seeded (${snapshot.javaClass.simpleName})")
    }
  }

  /**
   * Handles Android's native `OnPrimaryClipChangedListener` callback while backgrounded.
   * Returns `true` when Direct mode consumed the event (suppressing upstream's overlay-event path).
   */
  fun onBackgroundClipChanged(
    app: Context,
    observedVersion: String?,
    readClipboard: () -> Pair<AndroidClipSnapshot, String?>,
    onCaptured: (AndroidClipSnapshot) -> Unit,
    onEmptyObserved: () -> Unit,
    onStateChanged: () -> Unit,
  ): Boolean {
    val (snapshot, version) = runCatching { readClipboard() }.getOrElse {
      return isActive(app)
    }

    if (snapshot !is AndroidClipSnapshot.Empty) {
      consecutiveNullCallbacks.set(0)
      if (!isActive(app)) {
        setVerified(app, true, onStateChanged)
      }
      if (version != null && (version == observedVersion || version == lastDirectVersion)) {
        return true
      }
      lastDirectVersion = version
      Log.d(TAG, "Direct background clip captured (${snapshot.javaClass.simpleName})")
      onCaptured(snapshot)
      return true
    }

    if (version == EMPTY_CLIPBOARD_VERSION) {
      consecutiveNullCallbacks.set(0)
      if (observedVersion != EMPTY_CLIPBOARD_VERSION || lastDirectVersion != EMPTY_CLIPBOARD_VERSION) {
        lastDirectVersion = EMPTY_CLIPBOARD_VERSION
        onEmptyObserved()
        Log.d(TAG, "Direct background clip cleared (empty); baseline synced")
      }
      return isActive(app)
    }

    // `version == null` means `cm.primaryClip` returned null (OS denied read).
    if (isActive(app) && version == null) {
      val misses = consecutiveNullCallbacks.incrementAndGet()
      if (misses >= MAX_CONSECUTIVE_NULL_CALLBACKS) {
        consecutiveNullCallbacks.set(0)
        Log.w(TAG, "Direct background read returned null $misses times consecutively; falling back")
        setVerified(app, false, onStateChanged)
      }
      return isActive(app)
    }

    return isActive(app)
  }

  /**
   * Attempts a verified native `ClipboardManager.setPrimaryClip` write while backgrounded
   * (supports both text and FileProvider image URIs without overlay focus or Shizuku).
   */
  fun tryDirectWrite(
    app: Context,
    clip: ClipData,
    allowWrite: ((String?) -> Boolean)?,
    syncStaleBaseline: ((String) -> Boolean)? = null,
    onMainSync: ((() -> Boolean) -> Boolean),
    rememberWrite: (String?) -> Unit,
    onFallbackNeeded: () -> Unit,
  ): Boolean {
    if (!isActive(app)) return false
    var fallbackTriggered = false
    val succeeded = onMainSync {
      val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@onMainSync false
      val writeId = clip.markClipboardWrite()
      if (allowWrite != null) {
        val currentVersion = runCatching { androidClipboardVersion(cm.primaryClip) }.getOrNull()
        if (!allowWrite(currentVersion)) {
          val resynced = currentVersion != null && syncStaleBaseline?.invoke(currentVersion) == true
          if (!resynced || !allowWrite(currentVersion)) {
            Log.i(TAG, "Direct background write deferred by allowWrite (current=${currentVersion?.take(24)})")
            return@onMainSync false
          }
        }
      }
      val written = runCatching {
        cm.setPrimaryClip(clip)
        true
      }.getOrDefault(false)
      if (!written) {
        fallbackTriggered = true
        return@onMainSync false
      }
      val verified = runCatching { verifiedClipboardWriteVersion(cm.primaryClip, writeId) }.getOrNull()
      if (verified == null) {
        fallbackTriggered = true
        return@onMainSync false
      }
      consecutiveNullCallbacks.set(0)
      lastDirectVersion = verified
      rememberWrite(verified)
      val mime = if (clip.description.mimeTypeCount > 0) clip.description.getMimeType(0) else "unknown"
      Log.i(TAG, "Direct background write succeeded ($mime)")
      true
    }
    if (fallbackTriggered) {
      Log.w(TAG, "Direct background write verification failed; falling back to upstream mode")
      setVerified(app, false, onFallbackNeeded)
    }
    return succeeded
  }
}
