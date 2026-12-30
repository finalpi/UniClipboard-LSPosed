# UniClipboard-LSPosed Fork Enhancements

Minimal-diff Android fork of [UniClipboard/UniClipboard](https://github.com/UniClipboard/UniClipboard) (`finalpi/UniClipboard-LSPosed`, launcher display name `Unic LSP`) designed for effortless `git rebase upstream/main`.

## Changes vs Upstream

1. **`DirectClipboardEnhancer.kt` (new file) + minimal hooks in `UnicEngineHost.kt`**
   - Automatically detects native background `ClipboardManager` access (granted via LSPosed / Noctis clipboard whitelist).
   - Switches to pure event-driven `OnPrimaryClipChangedListener` background reads and verified native `setPrimaryClip` background writes for **both text and images**.
   - Stops Shizuku `:clipboard` polling, 1px overlay focus stealing, and `logcat` subprocesses while active.
   - Automatically falls back to upstream's configured Overlay/Shizuku mode if background access is revoked.
2. **Screen-aware `MulticastLock` in `BackgroundSyncService.kt`**
   - Releases `uniclipboard-mdns` `WifiManager.MulticastLock` on `ACTION_SCREEN_OFF` and re-acquires it on `ACTION_SCREEN_ON` / unlock to reduce Wi-Fi standby wakeups.
3. **FD leak fix in `ClipboardUserService.kt`**
   - Closes received `ParcelFileDescriptor` via `destination.use { ... }` in `copyPrimaryClipToFile`.
4. **Fork Identity & Auto-Update Feed**
   - GitHub repo: `finalpi/UniClipboard-LSPosed`; Android launcher display name: `Unic LSP` (package ID remains `app.uniclipboard.android` for compatibility).
   - `AppUpdateManager.kt`, `androidUpdater.ts`, and `AboutSection.tsx` point to `https://github.com/finalpi/UniClipboard-LSPosed/releases/latest/download/android-update-manifest.json` and `finalpi/UniClipboard-LSPosed`.
   - `.github/workflows/build-fork-android.yml` builds `arm64-v8a` APK and publishes `android-update-manifest.json` to GitHub Releases automatically on push to `main`.

## Syncing with Upstream

```bash
git fetch upstream
git rebase upstream/main
git push --force-with-lease origin main
```
