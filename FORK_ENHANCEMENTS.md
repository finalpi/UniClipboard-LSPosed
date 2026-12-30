# UniClipboard-LSPosed Fork Enhancements

Minimal-diff Android fork of [UniClipboard/UniClipboard](https://github.com/UniClipboard/UniClipboard) (`finalpi/UniClipboard-LSPosed`, launcher display name `Unic LSP`) with a **built-in standalone LSPosed module**, designed for effortless `git rebase upstream/main`.

## Changes vs Upstream

1. **Built-in Standalone LSPosed Module (`lsposed/*`, `UnicScreenshotStagingProvider.kt`, `META-INF/xposed/*`)**
   - Uses modern `io.github.libxposed:api:102.0.0` (`minApiVersion=101`, `targetApiVersion=102`, `staticScope=true`, `autoHotReload=true`), scoped solely to `system` (`system_server`).
   - **Background & Lockscreen Sync**: Hooks `ClipboardService` (`clipboardAccessAllowed`, `isDeviceLocked`, `sendClipChangedBroadcast`, `ClipboardImpl.*`) strictly for UID-verified `app.uniclipboard.android` (and `.dev`), without leaking lockscreen clips to other apps.
   - **Paste Toast Suppression**: Suppresses `showAccessNotificationLocked` for Unic.
   - **Screenshot Auto-Copy**: Observes MediaStore for newly completed screenshots, stages them via `UnicScreenshotStagingProvider` into `${applicationId}.unic.fileprovider` (`unic-cache/lsp-screenshots/`), and writes them to `ClipboardService` owned by Unic's UID (Android 16 `UriGrantsManagerService` compatible).
   - **Event-Driven Self-Healing (Zero Polling)**: If `:sync` is killed by LMK or refused FGS startup after boot, `system_server` revives `BackgroundSyncService` on boot (+15s) or on clipboard/screenshot activity (60s cooldown), strictly respecting user Pause/Stop and Android Force-Stop.
   - **Coexistence Note**: If you also run Noctis, disable Noctis's "screenshot auto-copy to clipboard" toggle to avoid duplicate screenshot syncs.
2. **`DirectClipboardEnhancer.kt` (new file) + minimal hooks in `UnicEngineHost.kt`**
   - Automatically detects native background `ClipboardManager` access (granted by our built-in LSPosed module or another whitelist module).
   - Switches to pure event-driven `OnPrimaryClipChangedListener` background reads and verified native `setPrimaryClip` background writes for **both text and images**.
   - Stops Shizuku `:clipboard` polling (and skips binding `:clipboard` altogether once Direct mode is active), 1px overlay focus stealing, and `logcat` subprocesses while active.
   - Automatically falls back to upstream's configured Overlay/Shizuku mode if background access is revoked.
3. **Screen-aware `MulticastLock` in `BackgroundSyncService.kt`**
   - Releases `uniclipboard-mdns` `WifiManager.MulticastLock` on `ACTION_SCREEN_OFF` and re-acquires it on `ACTION_SCREEN_ON` / unlock to reduce Wi-Fi standby wakeups.
4. **FD leak fix in `ClipboardUserService.kt`**
   - Closes received `ParcelFileDescriptor` via `destination.use { ... }` in `copyPrimaryClipToFile`.
5. **Fork Identity & Auto-Update Feed**
   - GitHub repo: `finalpi/UniClipboard-LSPosed`; Android launcher display name: `Unic LSP` (package ID remains `app.uniclipboard.android` for compatibility).
   - `AppUpdateManager.kt`, `androidUpdater.ts`, and `AboutSection.tsx` point to `https://github.com/finalpi/UniClipboard-LSPosed/releases/latest/download/android-update-manifest.json` and `finalpi/UniClipboard-LSPosed`.
   - `.github/workflows/build-fork-android.yml` builds `arm64-v8a` APK, verifies `META-INF/xposed/*` entries are packaged, and publishes `android-update-manifest.json` to GitHub Releases automatically on push to `main`.

## Activation (Phone)

1. Install the `Unic LSP` APK from Releases.
2. Open LSPosed Manager → Modules → enable **Unic LSP** → ensure **System Framework (`android`)** is checked.
3. Reboot once. Background + lockscreen sync and screenshot auto-copy will activate automatically (zero Shizuku / overlay permissions required).

## Syncing with Upstream

```bash
git fetch upstream
git rebase upstream/main
git push --force-with-lease origin main
```
