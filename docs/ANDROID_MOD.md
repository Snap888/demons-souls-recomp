# Android performance and driver options (mod)

## GPU driver selection

The Android launcher offers **System** and **Custom**. Custom packages use the AdrenoTools package format (meta.json plus the library named by libraryName). Import a ZIP from trusted sources only: a Vulkan driver is native code running inside the game process.

The NDK dependency build compiles libadrenotools and its linker hooks and packages them in lib/arm64-v8a. android_main.cpp opens the selected driver before the RSX backend creates its Vulkan instance. The toolkit patch passes the AdrenoTools-created Vulkan loader handle directly to rsx_vulkan_backend.c. If the package, runtime or loader fails, the game keeps the System driver.

The Termux-on-device dependency build does not compile AdrenoTools (it has no NDK sysroot); therefore locally built APKs without those native libraries disable Custom. Use an APK built by the NDK workflow for driver switching.

## Game data storage

The launcher option **Game storage: Shared / Private** selects either the app-specific external files directory (Android/data/.../files) or Context.getFilesDir().

Choosing Private copies the game, HDD directories, no-flash data, saves, caches, input map and optional boss-rush data into the private directory. Before copying, the app runs a 16 MiB sequential read/write comparison in both locations and appends the result to logs/storage_benchmark.txt. Read results may benefit from the OS page cache, so treat this as a comparative smoke test rather than a storage-device benchmark.

The operation:
- checks available space and keeps a 512 MB safety margin;
- runs off the UI thread;
- writes files through temporary names and atomically renames them;
- verifies the game EBOOT after copying;
- never deletes the original shared copy.

Keep the original copy until the private-storage launch has been tested. launcher.ini, des.ini and logs remain in the external app files directory so settings and diagnostics stay accessible.

## Persistent decoded-texture cache

PS3RECOMP_TEXTURE_CACHE points to cache/textures/v1. The Android build patch adds a persistent cache around the RSX draw engine's CPU texture decode path. Cache keys include the source content hash, format, dimensions, mip count, pitch, cube/face/mip and channel-order setting. Cache files contain decoded CPU texture levels, not Vulkan objects.

Animated or guest-rendered/re-written texture data bypasses the disk cache. Vulkan images and device memory are recreated normally each run. The cache is safe to delete at any time; it will be rebuilt. The current cache has no automatic size quota, so clear it from the app's files/cache/textures folder if storage use grows too far.

## CPU and Vulkan diagnostics

The native Android log (logs/last_run_err.txt) includes:
- [profile]: presented FPS, process CPU load and process CPU milliseconds per presented frame;
- [ppu profile]: top six threads by CPU time per second (TID and Linux thread name), useful for identifying PPU/SPU worker saturation;
- [vulkan]: actual Vulkan physical-device name, API version, driver version and selected driver path;
- [RSX FPS]: guest/display FPS and average, p95 and maximum host vkQueuePresentKHR call interval;
- [GPU time]: Vulkan timestamp-query measurements for RSX command-buffer submissions (average and maximum GPU execution time per submission).

GPU timestamp queries are enabled only when the selected graphics queue advertises timestamp support. If unsupported, the game continues without them. Submission GPU time is not identical to an entire frame's GPU time; it isolates actual GPU execution for each submitted command buffer and is useful for finding expensive uploads/draw batches.

The toolkit patch is applied by android/build_so.sh to deps/ps3recomp. If the toolkit source layout changes, the patch script stops rather than silently applying a partial modification.
