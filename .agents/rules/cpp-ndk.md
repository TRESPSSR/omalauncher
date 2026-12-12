---
trigger: glob
globs: "*.c, *.cpp, *.h"
---

# C / C++ NDK Rules for Omalauncher Extended

- Run `./scripts/sanitize-c.sh` after editing any C, C++, or header files.
- Explicitly `close()` all transferred or duplicated file descriptors (`SCM_RIGHTS` sockets, `dma-buf`, `sync_file`, PTY FDs) on both success and error paths.
- Never cast `AHardwareBuffer_getNativeHandle()` to `cros_gralloc_handle*` on ARM Android devices (Pixel Mali-G715 uses a proprietary handle layout with `numFds=2, numInts=77`).
- Require `AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY` on `AHardwareBuffer` allocations passed to `ASurfaceTransaction`.
- Preserve existing comment counts in `app/src/test/resources/comment-baseline.txt` and never introduce disallowed comments.
