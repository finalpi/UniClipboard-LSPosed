package app.uniclipboard.engine.lsposed

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.util.Log
import app.uniclipboard.engine.UnicScreenshotStagingProvider
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Self-contained `system_server` ClipboardService hook for UniClipboard-LSPosed (`Unic LSP`):
 * 1. Allows ONLY Unic (`app.uniclipboard.android` / `.dev`, UID-verified) to read, write, and
 *    receive `OnPrimaryClipChangedListener` callbacks in the background and while locked.
 * 2. Suppresses "App pasted from your clipboard" access toast notifications for Unic.
 * 3. Observes newly completed screenshots in MediaStore, stages them into Unic's own
 *    `FileProvider` (`UnicScreenshotStagingProvider`), and writes them to `ClipboardService`
 *    owned by Unic's app UID so both Unic sync and all Android apps can paste them natively.
 */
internal class UnicClipboardSystemHook(
  private val xposed: XposedInterface,
  private val classLoader: ClassLoader,
) {
  private val hookHandles = mutableListOf<XposedInterface.HookHandle>()

  @Volatile private var clipboardServiceInstance: Any? = null
  @Volatile private var systemContext: Context? = null
  @Volatile private var workerThread: HandlerThread? = null
  @Volatile private var workerHandler: Handler? = null
  @Volatile private var screenshotObserver: ContentObserver? = null
  @Volatile private var configObserver: ContentObserver? = null
  @Volatile private var pendingScreenshotCheck: Runnable? = null

  @Volatile private var suppressPasteToast: Boolean = true
  @Volatile private var screenshotAutoCopy: Boolean = true
  @Volatile private var lockscreenSync: Boolean = true
  @Volatile private var installedHookCount: Int = 0

  private val bootCompleted = AtomicBoolean(false)
  private val bootRecoveryScheduled = AtomicBoolean(false)
  private val lastAutoCopiedScreenshotId = AtomicLong(-1L)
  private val lastSelfHealAttemptMs = AtomicLong(0L)

  private val lockscreenBypassDepth = ThreadLocal.withInitial { 0 }
  private val inClipChangedBroadcastDepth = ThreadLocal.withInitial { 0 }

  fun start(savedState: Map<String, Any?>?) {
    if (savedState != null) {
      clipboardServiceInstance = savedState[STATE_CLIPBOARD_SERVICE]
      systemContext = savedState[STATE_SYSTEM_CONTEXT] as? Context
      (savedState[STATE_LAST_SCREENSHOT_ID] as? Long)?.let { lastAutoCopiedScreenshotId.set(it) }
      (savedState[STATE_SUPPRESS_PASTE_TOAST] as? Boolean)?.let { suppressPasteToast = it }
      (savedState[STATE_SCREENSHOT_AUTO_COPY] as? Boolean)?.let { screenshotAutoCopy = it }
      (savedState[STATE_LOCKSCREEN_SYNC] as? Boolean)?.let { lockscreenSync = it }
      if (savedState[STATE_BOOT_COMPLETED] == true) {
        bootCompleted.set(true)
      }
    }

    val thread = HandlerThread("UnicLspWorker").apply {
      isDaemon = true
      start()
    }
    workerThread = thread
    workerHandler = Handler(thread.looper)

    installClipboardHooks()

    if (bootCompleted.get()) {
      ensureSystemContext()
      startScreenshotObserverIfReady()
    }
  }

  fun captureState(): Map<String, Any?> = hashMapOf(
    STATE_CLASS_LOADER to classLoader,
    STATE_CLIPBOARD_SERVICE to clipboardServiceInstance,
    STATE_SYSTEM_CONTEXT to systemContext,
    STATE_BOOT_COMPLETED to bootCompleted.get(),
    STATE_LAST_SCREENSHOT_ID to lastAutoCopiedScreenshotId.get(),
    STATE_SUPPRESS_PASTE_TOAST to suppressPasteToast,
    STATE_SCREENSHOT_AUTO_COPY to screenshotAutoCopy,
    STATE_LOCKSCREEN_SYNC to lockscreenSync,
  )

  fun stop() {
    val handler = workerHandler
    val ctx = systemContext
    if (handler != null) {
      pendingScreenshotCheck?.let { handler.removeCallbacks(it) }
      pendingScreenshotCheck = null
    }
    screenshotObserver?.let { obs ->
      if (ctx != null) {
        runCatching { ctx.contentResolver.unregisterContentObserver(obs) }
      }
    }
    screenshotObserver = null
    configObserver?.let { obs ->
      if (ctx != null) {
        runCatching { ctx.contentResolver.unregisterContentObserver(obs) }
      }
    }
    configObserver = null

    hookHandles.forEach { handle -> runCatching { handle.unhook() } }
    hookHandles.clear()

    workerThread?.quitSafely()
    workerThread = null
    workerHandler = null
  }

  private class LambdaHooker(
    private val block: (XposedInterface.Chain) -> Any?,
  ) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? = block(chain)
  }

  private fun registerHook(executable: Executable, block: (XposedInterface.Chain) -> Any?) {
    val handle = xposed.hook(executable)
      .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
      .intercept(LambdaHooker(block))
    hookHandles += handle
  }

  private fun installClipboardHooks() {
    runCatching {
      val serviceClazz = Class.forName("com.android.server.clipboard.ClipboardService", false, classLoader)
      var hooked = 0

      // 0a. Hook ActivityManagerService.finishBooting so screenshot observer always starts after boot
      runCatching {
        val amsClazz = Class.forName("com.android.server.am.ActivityManagerService", false, classLoader)
        amsClazz.declaredMethods
          .filter { it.name == "finishBooting" }
          .forEach { method ->
            registerHook(method) { chain ->
              val result = chain.proceed()
              if (bootCompleted.compareAndSet(false, true)) {
                startScreenshotObserverIfReady()
              }
              result
            }
            hooked++
          }
      }

      // 0b. Capture ClipboardService instance & boot completion phase
      serviceClazz.declaredMethods
        .filter { it.name == "onBootPhase" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
        .forEach { method ->
          registerHook(method) { chain ->
            captureServiceAndContext(chain.thisObject)
            val result = chain.proceed()
            val phase = (chain.args.getOrNull(0) as? Int) ?: 0
            if (phase >= PHASE_BOOT_COMPLETED && bootCompleted.compareAndSet(false, true)) {
              startScreenshotObserverIfReady()
            }
            result
          }
          hooked++
        }

      // 1. Hook clipboardAccessAllowed(...) — allow Unic in background & lockscreen; never leak to others
      serviceClazz.declaredMethods
        .filter { it.name == "clipboardAccessAllowed" }
        .forEach { method ->
          val params = method.parameterTypes
          val strIdx = params.indexOfFirst { it == String::class.java }
          val intsAfterStr = params.indices.filter { it > strIdx && params[it] == Int::class.javaPrimitiveType }
          if (params.isNotEmpty() && params[0] == Int::class.javaPrimitiveType && strIdx >= 1 && intsAfterStr.isNotEmpty()) {
            val uidIdx = intsAfterStr[0]
            val userIdx = intsAfterStr.getOrNull(1) ?: -1
            registerHook(method) { chain ->
              captureServiceAndContext(chain.thisObject)
              val args = chain.args
              val pkg = (args.getOrNull(strIdx) as? String) ?: return@registerHook chain.proceed()
              val uid = (args.getOrNull(uidIdx) as? Int) ?: return@registerHook chain.proceed()
              if (uid < 10000) return@registerHook chain.proceed()

              val userId = if (userIdx >= 0) {
                (args.getOrNull(userIdx) as? Int)?.let { if (it < 0) uid / 100000 else it } ?: (uid / 100000)
              } else {
                uid / 100000
              }

              if (pkg in TARGET_PACKAGES && isUidOwnerOfPkg(uid, pkg)) {
                if (!isRealDeviceLocked(userId) || lockscreenSync) {
                  return@registerHook true
                }
                return@registerHook chain.proceed()
              }

              // Prevent lockscreen clip-change broadcasts from leaking to non-Unic apps
              if ((inClipChangedBroadcastDepth.get() ?: 0) > 0 && isRealDeviceLocked(userId)) {
                return@registerHook false
              }
              chain.proceed()
            }
            hooked++
          }
        }

      // 2. Hook isDeviceLocked(...) — bypassed strictly inside Unic's call stacks when enabled
      serviceClazz.declaredMethods
        .filter { it.name == "isDeviceLocked" }
        .forEach { method ->
          registerHook(method) { chain ->
            captureServiceAndContext(chain.thisObject)
            if (lockscreenSync && (lockscreenBypassDepth.get() ?: 0) > 0) {
              return@registerHook false
            }
            chain.proceed()
          }
          hooked++
        }

      // 3. Hook sendClipChangedBroadcast(...) — deliver clip updates to Unic even while locked
      serviceClazz.declaredMethods
        .filter { it.name == "sendClipChangedBroadcast" }
        .forEach { method ->
          registerHook(method) { chain ->
            captureServiceAndContext(chain.thisObject)
            val bypassLock = lockscreenSync
            if (bypassLock) {
              lockscreenBypassDepth.set((lockscreenBypassDepth.get() ?: 0) + 1)
              inClipChangedBroadcastDepth.set((inClipChangedBroadcastDepth.get() ?: 0) + 1)
            }
            try {
              chain.proceed()
            } finally {
              if (bypassLock) {
                inClipChangedBroadcastDepth.set(((inClipChangedBroadcastDepth.get() ?: 1) - 1).coerceAtLeast(0))
                lockscreenBypassDepth.set(((lockscreenBypassDepth.get() ?: 1) - 1).coerceAtLeast(0))
              }
              scheduleSelfHealCheck("clip_changed")
            }
          }
          hooked++
        }

      // 4. Hook showAccessNotificationLocked(...) — hide noisy paste toast for Unic when enabled
      serviceClazz.declaredMethods
        .filter { it.name == "showAccessNotificationLocked" }
        .forEach { method ->
          val params = method.parameterTypes
          val strIdx = params.indexOfFirst { it == String::class.java }
          if (strIdx >= 0) {
            registerHook(method) { chain ->
              val pkg = (chain.args.getOrNull(strIdx) as? String) ?: return@registerHook chain.proceed()
              if (suppressPasteToast && pkg in TARGET_PACKAGES) {
                return@registerHook defaultEmptyResult(method)
              }
              chain.proceed()
            }
            hooked++
          }
        }

      // 5. Hook ClipboardImpl binder entrypoints so Unic can read/write/listen while locked
      val implClazz = runCatching {
        Class.forName("com.android.server.clipboard.ClipboardService\$ClipboardImpl", false, classLoader)
      }.getOrNull()
      if (implClazz != null) {
        val targetMethods = setOf(
          "getPrimaryClip",
          "getPrimaryClipDescription",
          "hasPrimaryClip",
          "hasClipboardText",
          "getPrimaryClipSource",
          "setPrimaryClip",
          "setPrimaryClipAsPackage",
          "addPrimaryClipChangedListener",
        )
        implClazz.declaredMethods
          .filter { it.name in targetMethods }
          .forEach { method ->
            val strIdx = method.parameterTypes.indexOfFirst { it == String::class.java }
            if (strIdx >= 0) {
              registerHook(method) { chain ->
                if (clipboardServiceInstance == null) {
                  chain.thisObject?.let { impl ->
                    readField(impl, "this\$0")?.let { captureServiceAndContext(it) }
                  }
                }
                val callingUid = Binder.getCallingUid()
                if (callingUid < 10000) return@registerHook chain.proceed()
                val pkg = (chain.args.getOrNull(strIdx) as? String) ?: return@registerHook chain.proceed()
                if (pkg !in TARGET_PACKAGES || !isUidOwnerOfPkg(callingUid, pkg)) {
                  return@registerHook chain.proceed()
                }
                val bypassLock = lockscreenSync
                if (bypassLock) {
                  lockscreenBypassDepth.set((lockscreenBypassDepth.get() ?: 0) + 1)
                }
                try {
                  chain.proceed()
                } finally {
                  if (bypassLock) {
                    lockscreenBypassDepth.set(((lockscreenBypassDepth.get() ?: 1) - 1).coerceAtLeast(0))
                  }
                }
              }
              hooked++
            }
          }
      }

      installedHookCount = hooked
      xposed.log(Log.INFO, TAG, "Installed $hooked ClipboardService hooks")
    }.onFailure { err ->
      xposed.log(Log.WARN, TAG, "Failed to install ClipboardService hooks", err)
    }
  }

  private fun captureServiceAndContext(serviceObj: Any?) {
    if (serviceObj == null) return
    if (clipboardServiceInstance == null) {
      clipboardServiceInstance = serviceObj
    }
    if (systemContext == null) {
      val ctx = runCatching {
        val m = serviceObj.javaClass.getMethod("getContext")
        m.invoke(serviceObj) as? Context
      }.getOrNull()
      if (ctx != null) {
        systemContext = ctx
        if (!bootCompleted.get() && isSystemBootCompleted()) {
          bootCompleted.set(true)
        }
        if (bootCompleted.get() && (screenshotObserver == null || configObserver == null)) {
          startScreenshotObserverIfReady()
        }
      }
    } else if ((screenshotObserver == null || configObserver == null) && (bootCompleted.get() || isSystemBootCompleted())) {
      bootCompleted.set(true)
      startScreenshotObserverIfReady()
    }
  }

  private fun isSystemBootCompleted(): Boolean = runCatching {
    val sp = Class.forName("android.os.SystemProperties")
    val get = sp.getMethod("get", String::class.java, String::class.java)
    (get.invoke(null, "sys.boot_completed", "0") as? String) == "1"
  }.getOrDefault(false)

  private fun ensureSystemContext(): Context? {
    systemContext?.let { return it }
    clipboardServiceInstance?.let { captureServiceAndContext(it) }
    systemContext?.let { return it }
    val ctx = runCatching {
      val at = Class.forName("android.app.ActivityThread")
      val current = at.getMethod("currentActivityThread").invoke(null)
      at.getMethod("getSystemContext").invoke(current) as? Context
    }.getOrNull()
    if (ctx != null) systemContext = ctx
    return ctx
  }

  private fun startScreenshotObserverIfReady() {
    val handler = workerHandler ?: return
    val ctx = ensureSystemContext() ?: return
    handler.post {
      startConfigObserverLocked(ctx, handler)
      refreshConfigFromProvider(ctx, "startup")

      if (screenshotObserver != null) return@post
      seedLatestScreenshotId(ctx)
      val obs = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
          if (!screenshotAutoCopy) return
          scheduleScreenshotScan(handler, retryIfPending = true)
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
          if (!screenshotAutoCopy) return
          scheduleScreenshotScan(handler, retryIfPending = true)
        }
      }
      runCatching {
        ctx.contentResolver.registerContentObserver(
          MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
          true,
          obs,
        )
        screenshotObserver = obs
        xposed.log(Log.INFO, TAG, "Screenshot auto-copy ContentObserver active")
        if (bootRecoveryScheduled.compareAndSet(false, true)) {
          handler.postDelayed(
            {
              startConfigObserverLocked(ctx, handler)
              refreshConfigFromProvider(ctx, "boot_fallback")
              ensureSyncAliveIfNeeded("boot_fallback")
            },
            BOOT_RECOVERY_DELAY_MS,
          )
        }
      }.onFailure { err ->
        xposed.log(Log.WARN, TAG, "Failed to register screenshot ContentObserver", err)
      }
    }
  }

  private fun startConfigObserverLocked(ctx: Context, handler: Handler) {
    if (configObserver != null) return
    val targetPkg = resolveInstalledTargetPackage(ctx) ?: return
    val obs = object : ContentObserver(handler) {
      override fun onChange(selfChange: Boolean) {
        refreshConfigFromProvider(ctx, "observer")
      }

      override fun onChange(selfChange: Boolean, uri: Uri?) {
        refreshConfigFromProvider(ctx, "observer")
      }
    }
    val token = Binder.clearCallingIdentity()
    try {
      ctx.contentResolver.registerContentObserver(
        LspConfigStore.configUri(targetPkg),
        true,
        obs,
      )
      configObserver = obs
      xposed.log(Log.INFO, TAG, "LSP config ContentObserver registered for $targetPkg")
    } catch (t: Throwable) {
      xposed.log(Log.WARN, TAG, "Failed to register LSP config ContentObserver", t)
    } finally {
      Binder.restoreCallingIdentity(token)
    }
  }

  private fun refreshConfigFromProvider(ctx: Context, reason: String) {
    val token = Binder.clearCallingIdentity()
    try {
      val targetPkg = resolveInstalledTargetPackage(ctx) ?: return
      if (isPackageForceStopped(ctx, targetPkg)) return
      val extras = Bundle(1).apply {
        putInt(LspConfigStore.KEY_HOOK_COUNT, installedHookCount)
      }
      val res = ctx.contentResolver.call(
        LspConfigStore.providerUri(targetPkg),
        LspConfigStore.METHOD_GET_CONFIG,
        reason,
        extras,
      ) ?: return
      val cfg = LspConfigStore.fromBundle(res)
      val wasScreenshotEnabled = screenshotAutoCopy
      suppressPasteToast = cfg.suppressPasteToast
      screenshotAutoCopy = cfg.screenshotAutoCopy
      lockscreenSync = cfg.lockscreenSync
      if (!wasScreenshotEnabled && screenshotAutoCopy) {
        // Re-seed so turning screenshot auto-copy back on never copies stale older screenshots.
        seedLatestScreenshotId(ctx)
      }
      xposed.log(
        Log.INFO,
        TAG,
        "Applied LSP config ($reason): suppressPasteToast=$suppressPasteToast screenshotAutoCopy=$screenshotAutoCopy lockscreenSync=$lockscreenSync",
      )
    } catch (t: Throwable) {
      xposed.log(Log.WARN, TAG, "Failed refreshing LSP config ($reason)", t)
    } finally {
      Binder.restoreCallingIdentity(token)
    }
  }

  private fun scheduleSelfHealCheck(reason: String) {
    if (!bootCompleted.get()) return
    val now = SystemClock.elapsedRealtime()
    val last = lastSelfHealAttemptMs.get()
    if (last != 0L && (now - last) < SELF_HEAL_COOLDOWN_MS) return
    workerHandler?.post { ensureSyncAliveIfNeeded(reason) }
  }

  private fun ensureSyncAliveIfNeeded(reason: String) {
    val ctx = ensureSystemContext() ?: return
    val now = SystemClock.elapsedRealtime()
    val last = lastSelfHealAttemptMs.get()
    if (last != 0L && (now - last) < SELF_HEAL_COOLDOWN_MS) return

    val token = Binder.clearCallingIdentity()
    try {
      val targetPkg = resolveInstalledTargetPackage(ctx) ?: return
      if (isPackageForceStopped(ctx, targetPkg)) return
      if (isSyncProcessRunning(ctx, targetPkg)) return

      if (!lastSelfHealAttemptMs.compareAndSet(last, now)) return
      val stagingUri = Uri.parse("content://$targetPkg${UnicScreenshotStagingProvider.AUTHORITY_SUFFIX}")
      val res = ctx.contentResolver.call(
        stagingUri,
        UnicScreenshotStagingProvider.METHOD_ENSURE_SYNC_ALIVE,
        reason,
        null,
      )
      val started = res?.getBoolean(UnicScreenshotStagingProvider.RESULT_STARTED, false) ?: false
      val resReason = res?.getString(UnicScreenshotStagingProvider.RESULT_REASON) ?: "null"
      xposed.log(Log.INFO, TAG, "Self-heal ($reason) for $targetPkg: started=$started reason=$resReason")
    } catch (t: Throwable) {
      xposed.log(Log.WARN, TAG, "Self-heal ($reason) failed", t)
    } finally {
      Binder.restoreCallingIdentity(token)
    }
  }

  private fun isPackageForceStopped(ctx: Context, targetPkg: String): Boolean = runCatching {
    val info = ctx.packageManager.getApplicationInfo(targetPkg, 0)
    (info.flags and ApplicationInfo.FLAG_STOPPED) != 0
  }.getOrDefault(false)

  private fun isSyncProcessRunning(ctx: Context, targetPkg: String): Boolean {
    val am = ctx.getSystemService(ActivityManager::class.java) ?: return true
    val targetProc = "$targetPkg:sync"
    return runCatching {
      am.runningAppProcesses?.any { it.processName == targetProc } == true
    }.getOrDefault(true)
  }

  private fun scheduleScreenshotScan(handler: Handler, retryIfPending: Boolean) {
    pendingScreenshotCheck?.let { handler.removeCallbacks(it) }
    val r = Runnable {
      val sawPending = scanAndCopyLatestScreenshot()
      if (sawPending && retryIfPending) {
        scheduleScreenshotScan(handler, retryIfPending = false)
      }
    }
    pendingScreenshotCheck = r
    handler.postDelayed(r, if (retryIfPending) 280L else 650L)
  }

  private fun seedLatestScreenshotId(ctx: Context) {
    val token = Binder.clearCallingIdentity()
    try {
      ctx.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.Images.Media._ID),
        null,
        null,
        "${MediaStore.Images.Media._ID} DESC",
      )?.use { cursor ->
        if (cursor.moveToFirst()) {
          val latestId = cursor.getLong(0)
          if (latestId > lastAutoCopiedScreenshotId.get()) {
            lastAutoCopiedScreenshotId.set(latestId)
          }
        }
      }
    } catch (_: Throwable) {
    } finally {
      Binder.restoreCallingIdentity(token)
    }
  }

  private fun scanAndCopyLatestScreenshot(): Boolean {
    if (!screenshotAutoCopy) return false
    val ctx = ensureSystemContext() ?: return false
    var sawPendingScreenshot = false
    val token = Binder.clearCallingIdentity()
    try {
      val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.RELATIVE_PATH,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.IS_PENDING,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.DATE_ADDED,
        MediaStore.Images.Media.DATE_MODIFIED,
      )
      val nowSec = System.currentTimeMillis() / 1000L
      ctx.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        projection,
        "${MediaStore.Images.Media.DATE_ADDED} >= ?",
        arrayOf((nowSec - 30L).toString()),
        "${MediaStore.Images.Media._ID} DESC",
      )?.use { cursor ->
        var inspected = 0
        while (cursor.moveToNext() && inspected < 8) {
          inspected++
          val id = cursor.getLong(0)
          if (id <= lastAutoCopiedScreenshotId.get()) continue
          val relPath = cursor.getString(1)
          val displayName = cursor.getString(2)
          val mimeType = cursor.getString(3).takeUnless { it.isNullOrBlank() } ?: "image/png"
          val isPending = cursor.getInt(4)
          val sizeBytes = cursor.getLong(5)
          val dateAdded = cursor.getLong(6)
          val dateModified = cursor.getLong(7)

          if (!looksLikeScreenshot(relPath, displayName)) continue
          if (isPending != 0 || sizeBytes <= 0L) {
            sawPendingScreenshot = true
            continue
          }
          val newestTs = maxOf(dateAdded, dateModified)
          if (newestTs <= 0L || (nowSec - newestTs) > 15L) continue

          lastAutoCopiedScreenshotId.set(id)
          val mediaUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
          stageAndWriteScreenshotToClipboard(ctx, id, mediaUri, displayName, mimeType)
          break
        }
      }
    } catch (t: Throwable) {
      xposed.log(Log.WARN, TAG, "Screenshot auto-copy scan failed", t)
    } finally {
      Binder.restoreCallingIdentity(token)
    }
    return sawPendingScreenshot
  }

  private fun looksLikeScreenshot(relativePath: String?, displayName: String?): Boolean {
    val rel = (relativePath ?: "").trim().replace('\\', '/').lowercase()
    val name = (displayName ?: "").trim().lowercase()
    return rel.contains("screenshot") || name.startsWith("screenshot") || name.contains("screenshot")
  }

  private fun stageAndWriteScreenshotToClipboard(
    ctx: Context,
    mediaId: Long,
    mediaUri: Uri,
    displayName: String?,
    mimeType: String,
  ) {
    val ownerPkg = resolveInstalledTargetPackage(ctx) ?: return
    val ownerUid = runCatching { ctx.packageManager.getPackageUid(ownerPkg, 0) }.getOrDefault(-1)
    if (ownerUid < 10000) return

    val staged = stageScreenshotViaUnicProvider(ctx, ownerPkg, mediaId, mediaUri, displayName, mimeType)
      ?: return
    val (stagedUri, resolvedMime) = staged

    val clip = ClipData(
      ClipDescription("Screenshot", arrayOf(resolvedMime)),
      ClipData.Item(stagedUri),
    )
    val svc = clipboardServiceInstance
    var written = if (svc != null) {
      writeClipViaServiceReflection(svc, clip, ownerUid, ownerPkg)
    } else {
      false
    }
    if (!written) {
      written = runCatching {
        ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        true
      }.getOrDefault(false)
    }
    xposed.log(
      Log.INFO,
      TAG,
      "Auto-copied screenshot mediaId=$mediaId written=$written pkg=$ownerPkg mime=$resolvedMime",
    )
  }

  private fun ensureMediaReadPermission(ctx: Context, targetPkg: String) {
    val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      "android.permission.READ_MEDIA_IMAGES"
    } else {
      "android.permission.READ_EXTERNAL_STORAGE"
    }
    val alreadyGranted = runCatching {
      ctx.packageManager.checkPermission(perm, targetPkg) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
    if (alreadyGranted) return

    runCatching {
      val grantMethod = PackageManager::class.java.getMethod(
        "grantRuntimePermission",
        String::class.java,
        String::class.java,
        UserHandle::class.java,
      )
      val user0 = UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType).invoke(null, 0) as UserHandle
      grantMethod.invoke(ctx.packageManager, targetPkg, perm, user0)
      xposed.log(Log.INFO, TAG, "Auto-granted $perm to $targetPkg for screenshot staging")
    }.onFailure { err ->
      xposed.log(Log.WARN, TAG, "Failed to auto-grant $perm to $targetPkg", err)
    }
  }

  private fun stageScreenshotViaUnicProvider(
    ctx: Context,
    targetPkg: String,
    mediaId: Long,
    mediaUri: Uri,
    displayName: String?,
    mimeType: String,
  ): Pair<Uri, String>? {
    ensureMediaReadPermission(ctx, targetPkg)
    val stagingUri = Uri.parse("content://$targetPkg${UnicScreenshotStagingProvider.AUTHORITY_SUFFIX}")
    return try {
      val extras = Bundle(4).apply {
        putString(UnicScreenshotStagingProvider.EXTRA_MEDIA_URI, mediaUri.toString())
        putLong(UnicScreenshotStagingProvider.EXTRA_MEDIA_ID, mediaId)
        putString(UnicScreenshotStagingProvider.EXTRA_DISPLAY_NAME, displayName)
        putString(UnicScreenshotStagingProvider.EXTRA_MIME_TYPE, mimeType)
      }
      val result = ctx.contentResolver.call(
        stagingUri,
        UnicScreenshotStagingProvider.METHOD_STAGE,
        null,
        extras,
      )
      if (result == null) {
        xposed.log(Log.WARN, TAG, "Staging provider returned null for mediaId=$mediaId via $targetPkg")
        return null
      }
      val uriStr = result.getString(UnicScreenshotStagingProvider.RESULT_URI)
        ?.takeIf { it.isNotBlank() } ?: return null
      val resolvedMime = result.getString(UnicScreenshotStagingProvider.RESULT_MIME_TYPE)
        ?.takeIf { it.isNotBlank() } ?: mimeType
      Uri.parse(uriStr) to resolvedMime
    } catch (t: Throwable) {
      xposed.log(Log.WARN, TAG, "Staging screenshot via $targetPkg failed for mediaId=$mediaId", t)
      null
    }
  }

  private fun resolveInstalledTargetPackage(ctx: Context): String? {
    for (pkg in TARGET_PACKAGES) {
      val uid = runCatching { ctx.packageManager.getPackageUid(pkg, 0) }.getOrDefault(-1)
      if (uid >= 10000) return pkg
    }
    return null
  }

  private fun writeClipViaServiceReflection(
    svc: Any,
    clip: ClipData?,
    ownerUid: Int,
    sourcePkg: String?,
  ): Boolean {
    return runCatching {
      val clazz = svc.javaClass
      val lock = readField(svc, "mLock") ?: svc
      val getClip = clazz.declaredMethods.firstOrNull { m ->
        m.name == "getClipboardLocked" && (m.parameterTypes.size == 1 || m.parameterTypes.size == 2)
      }?.apply { isAccessible = true }

      val setMethods = clazz.declaredMethods.filter { it.name == "setPrimaryClipInternalLocked" }
      val setWithClipObj4 = setMethods.firstOrNull { m ->
        val p = m.parameterTypes
        p.size == 4 &&
          p[1] == ClipData::class.java &&
          p[2] == Int::class.javaPrimitiveType &&
          p[3] == String::class.java
      }?.apply { isAccessible = true }
      val setWithClipObj3 = setMethods.firstOrNull { m ->
        val p = m.parameterTypes
        p.size == 3 &&
          p[1] == ClipData::class.java &&
          p[2] == Int::class.javaPrimitiveType
      }?.apply { isAccessible = true }
      val setDirect4 = setMethods.firstOrNull { m ->
        val p = m.parameterTypes
        p.size == 4 &&
          p[0] == ClipData::class.java &&
          p[1] == Int::class.javaPrimitiveType &&
          p[2] == Int::class.javaPrimitiveType &&
          p[3] == String::class.java
      }?.apply { isAccessible = true }

      if (getClip != null && (setWithClipObj4 != null || setWithClipObj3 != null)) {
        synchronized(lock) {
          val clipObj = when (getClip.parameterTypes.size) {
            2 -> getClip.invoke(svc, 0, 0)
            else -> getClip.invoke(svc, 0)
          } ?: return@synchronized
          if (setWithClipObj4 != null) {
            setWithClipObj4.invoke(svc, clipObj, clip, ownerUid, sourcePkg)
          } else {
            setWithClipObj3!!.invoke(svc, clipObj, clip, ownerUid)
          }
        }
        return@runCatching true
      }
      if (setDirect4 != null) {
        synchronized(lock) {
          setDirect4.invoke(svc, clip, ownerUid, 0, sourcePkg)
        }
        return@runCatching true
      }
      false
    }.getOrDefault(false)
  }

  private fun isUidOwnerOfPkg(uid: Int, pkg: String): Boolean {
    if (uid < 10000) return false
    val ctx = ensureSystemContext() ?: return false
    val token = Binder.clearCallingIdentity()
    val pkgs = try {
      ctx.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
    } catch (_: Throwable) {
      emptyList()
    } finally {
      Binder.restoreCallingIdentity(token)
    }
    return pkg in pkgs
  }

  private fun isRealDeviceLocked(userId: Int): Boolean {
    val ctx = ensureSystemContext() ?: return false
    val km = ctx.getSystemService(KeyguardManager::class.java) ?: return false
    return runCatching {
      val perUser = KeyguardManager::class.java.methods.firstOrNull {
        it.name == "isDeviceLocked" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
      }
      if (perUser != null) {
        (perUser.invoke(km, userId) as? Boolean) ?: km.isDeviceLocked
      } else {
        km.isDeviceLocked
      }
    }.getOrElse { km.isDeviceLocked }
  }

  private fun readField(target: Any, name: String): Any? {
    var cur: Class<*>? = target.javaClass
    while (cur != null) {
      val f: Field? = runCatching { cur.getDeclaredField(name) }.getOrNull()
      if (f != null) {
        f.isAccessible = true
        return runCatching { f.get(target) }.getOrNull()
      }
      cur = cur.superclass
    }
    return null
  }

  private fun defaultEmptyResult(method: Method): Any? = when (method.returnType) {
    Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
    Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
    else -> null
  }

  companion object {
    private const val TAG = "UnicLspClip"
    private const val PHASE_BOOT_COMPLETED = 1000
    private const val BOOT_RECOVERY_DELAY_MS = 15_000L
    private const val SELF_HEAL_COOLDOWN_MS = 60_000L

    private val TARGET_PACKAGES = listOf(
      "app.uniclipboard.android",
      "app.uniclipboard.android.dev",
    )

    const val STATE_CLASS_LOADER = "classLoader"
    const val STATE_CLIPBOARD_SERVICE = "clipboardService"
    const val STATE_SYSTEM_CONTEXT = "systemContext"
    const val STATE_BOOT_COMPLETED = "bootCompleted"
    const val STATE_LAST_SCREENSHOT_ID = "lastScreenshotId"
    const val STATE_SUPPRESS_PASTE_TOAST = "suppressPasteToast"
    const val STATE_SCREENSHOT_AUTO_COPY = "screenshotAutoCopy"
    const val STATE_LOCKSCREEN_SYNC = "lockscreenSync"
  }
}
