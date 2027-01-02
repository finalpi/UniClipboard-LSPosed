package app.uniclipboard.engine.lsposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * Built-in LSPosed (libxposed API 101/102) entrypoint for UniClipboard-LSPosed (`Unic LSP`).
 *
 * Scoped exclusively to `system` (`system_server`) so Unic LSP works completely standalone
 * without requiring Noctis, Shizuku, overlay permissions, or ADB grants.
 */
class UnicLsposedModule : XposedModule() {

  @Volatile
  private var systemHook: UnicClipboardSystemHook? = null

  override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
    log(Log.INFO, TAG, "Loaded in process=${param.processName}, isSystemServer=${param.isSystemServer}")
  }

  override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
    val hook = UnicClipboardSystemHook(this, param.classLoader)
    systemHook = hook
    hook.start(savedState = null)
  }

  override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
    log(Log.INFO, TAG, "Hot reloading requested; preserving runtime references")
    val state = systemHook?.captureState()
    systemHook?.stop()
    systemHook = null
    if (!state.isNullOrEmpty()) {
      param.setSavedInstanceState(state)
    }
    return true
  }

  @Suppress("UNCHECKED_CAST")
  override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
    if (!param.isSystemServer) return
    log(Log.INFO, TAG, "Hot reload complete in system_server")
    val saved = param.savedInstanceState as? Map<String, Any?>
    val cl = (saved?.get(UnicClipboardSystemHook.STATE_CLASS_LOADER) as? ClassLoader)
      ?: Thread.currentThread().contextClassLoader
      ?: ClassLoader.getSystemClassLoader()
    val hook = UnicClipboardSystemHook(this, cl)
    systemHook = hook
    hook.start(savedState = saved)
  }

  companion object {
    private const val TAG = "UnicLsp"
  }
}
