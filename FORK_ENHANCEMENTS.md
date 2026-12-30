# Fork Enhancements (LSPosed / Root Power & Clipboard)

This fork keeps all custom logic isolated in minimal-diff Android native files so rebasing onto upstream `UniClipboard/UniClipboard` remains clean.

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
4. **Fork CI workflow (`.github/workflows/build-fork-android.yml`)**
   - Builds `arm64-v8a` Android release APK on push to `main` (Android native path changes), `fork-*` tags, or manual dispatch.

## Syncing with Upstream

```bash
git fetch upstream
git rebase upstream/main
git push --force-with-lease origin main
```
