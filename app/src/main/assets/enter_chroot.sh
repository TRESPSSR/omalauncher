#!/system/bin/sh
# Linux KernelSU chroot entrypoint for Omalauncher.

RAW_ROOTFS=${1:-}
ROOTFS=$(realpath "$RAW_ROOTFS" 2>/dev/null || printf '%s' "$RAW_ROOTFS")
TMP_DIR=${2:-}
RUNTIME_DIR=${3:-}
APP_GID=${4:-0}
STORAGE_DIR=${5:-}
CJK_FONT=${6:-}
DATA_BINDS=${7:-}
GUEST_SCRIPT=${8:-}

HOST_DEV_DIR=${OMALAUNCHER_HOST_DEV_DIR:-/dev}
HOST_SYS_DIR=${OMALAUNCHER_HOST_SYS_DIR:-/sys}
OVERRIDE_GUEST="/usr/local/share/omalauncher/vulkan-override/icd.json"
OVERRIDE_LIB=""
RESOLVED_GRAPHICS_ENV=""

STATE_DIR=${OMALAUNCHER_CHROOT_STATE_DIR:-}
if [ -z "$STATE_DIR" ]; then
  case "$ROOTFS" in
    */*) STATE_DIR="${ROOTFS%/*}/chroot-state" ;;
    *) STATE_DIR="$TMP_DIR" ;;
  esac
fi

ensure_state_dir() {
  [ -n "$STATE_DIR" ] || return 0
  mkdir -p "$STATE_DIR" 2>/dev/null || true
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$STATE_DIR" 2>/dev/null || true
  fi
  chmod 700 "$STATE_DIR" 2>/dev/null || true
}

LOG_FILE="$STATE_DIR/chroot-err.log"

log_err() {
  printf '%s\n' "$*" >&2
  ensure_state_dir
  printf '%s\n' "$*" >>"$LOG_FILE" 2>/dev/null || true
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$LOG_FILE" 2>/dev/null || true
  fi
  chmod 600 "$LOG_FILE" 2>/dev/null || true
}

is_mounted() {
  target=$1
  if [ -r /proc/self/mountinfo ]; then
    while read -r _id _pid _dev _root mp _rest; do
      [ "$mp" = "$target" ] && return 0
    done </proc/self/mountinfo
    return 1
  fi
  grep -Fq " $target " /proc/mounts 2>/dev/null
}

is_private_dev_tmpfs() {
  target="$ROOTFS/dev"
  if [ -r /proc/self/mountinfo ]; then
    while read -r _id _pid _dev _root mp _rest; do
      if [ "$mp" = "$target" ]; then
        case "$_rest" in
          *' - tmpfs '*) return 0 ;;
        esac
      fi
    done </proc/self/mountinfo
    return 1
  fi
  grep -Fq " $target tmpfs " /proc/mounts 2>/dev/null
}

bind_dir() {
  src=$1
  dst=$2
  fix_perms=$3
  [ -d "$src" ] || mkdir -p "$src" 2>>"$LOG_FILE" || true
  [ -d "$dst" ] || mkdir -p "$dst" 2>>"$LOG_FILE" || true
  if [ "$fix_perms" = "1" ] && [ -n "$APP_GID" ] && [ "$APP_GID" != "0" ]; then
    chgrp "$APP_GID" "$src" 2>/dev/null || true
    chmod g+rwxs "$src" 2>/dev/null || true
  elif [ "$fix_perms" = "2" ]; then
    chmod 1777 "$src" 2>/dev/null || true
  fi
  if ! is_mounted "$dst"; then
    mount -o bind "$src" "$dst" 2>>"$LOG_FILE" || {
      log_err "bind_dir failed: $src -> $dst"
      return 1
    }
  fi
  return 0
}

copy_dev_node() {
  node=$1
  [ -e "/dev/$node" ] || return 0
  target="$ROOTFS/dev/$node"
  if [ -d "/dev/$node" ]; then
    mkdir -p "$target" 2>/dev/null || return 0
    is_mounted "$target" || mount -o bind "/dev/$node" "$target" 2>>"$LOG_FILE" || true
  else
    [ -c "$target" ] || [ -b "$target" ] && return 0
    rm -f "$target" 2>/dev/null || true
    cp -a "/dev/$node" "$target" 2>>"$LOG_FILE" || true
  fi
}

sync_char_node() {
  src=$1
  dst=$2
  mode=$3
  [ -c "$src" ] || return 0
  src_dev=$(stat -c '%t:%T' "$src" 2>/dev/null || true)
  dst_dev=$(stat -c '%t:%T' "$dst" 2>/dev/null || true)
  if [ ! -c "$dst" ] || [ -z "$src_dev" ] || [ "$src_dev" != "$dst_dev" ]; then
    rm -f "$dst" 2>/dev/null || true
    cp -a "$src" "$dst" 2>>"$LOG_FILE" || true
  fi
  if [ -n "$mode" ] && [ -c "$dst" ]; then
    chmod "$mode" "$dst" 2>/dev/null || true
  fi
}

has_dev_node() {
  [ -c "$1" ] && return 0
  [ "${OMALAUNCHER_PROBE_GPU_ENV:-0}" = "1" ] && [ -e "$1" ]
}

ensure_gpu_dev_nodes() {
  is_private_dev_tmpfs || return 0
  has_gpu=0
  for n in mali0 kgsl-3d0; do
    if [ -c "$HOST_DEV_DIR/$n" ]; then
      sync_char_node "$HOST_DEV_DIR/$n" "$ROOTFS/dev/$n" 666
      has_gpu=1
    fi
  done
  if [ "$has_gpu" = "1" ] && [ -d "$HOST_DEV_DIR/dma_heap" ] && ! is_mounted "$ROOTFS/dev/dma_heap"; then
    mkdir -p "$ROOTFS/dev/dma_heap" 2>/dev/null || true
    chmod 755 "$ROOTFS/dev/dma_heap" 2>/dev/null || true
    for dh in "$HOST_DEV_DIR/dma_heap"/*; do
      [ -c "$dh" ] || continue
      dh_name=${dh##*/}
      case "$dh_name" in
        system | system-uncached) sync_char_node "$dh" "$ROOTFS/dev/dma_heap/$dh_name" 666 ;;
        *) sync_char_node "$dh" "$ROOTFS/dev/dma_heap/$dh_name" "" ;;
      esac
    done
  fi
}

is_mali_csf() {
  has_dev_node "$HOST_DEV_DIR/mali0" || return 1
  mali_dev="$HOST_SYS_DIR/class/misc/mali0/device"
  if [ -e "$mali_dev/csg_scheduling_period" ] || [ -e "$mali_dev/firmware_config" ] || [ -e "$mali_dev/mcu_shader_pwroff_timeout" ]; then
    return 0
  fi
  if [ -r "$mali_dev/gpuinfo" ] && grep -Eq 'Mali-G(710|715|610|615|720|725)|Immortalis-G7' "$mali_dev/gpuinfo" 2>/dev/null; then
    return 0
  fi
  return 1
}

# Vulkan ICD override validation requires readable JSON pointing to an AArch64 ELF shared library.
validate_vulkan_override() {
  OVERRIDE_LIB=""
  [ "${OMA_VK_OVERRIDE:-1}" = "0" ] && return 1
  override_host="$ROOTFS$OVERRIDE_GUEST"
  [ -f "$override_host" ] && [ -r "$override_host" ] || return 1
  flat=$(tr '\r\n' '  ' <"$override_host" 2>/dev/null | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' || true)
  case "$flat" in
    \{*\} ) ;;
    *) return 1 ;;
  esac
  open_b=$(printf '%s' "$flat" | tr -cd '{' | wc -c)
  close_b=$(printf '%s' "$flat" | tr -cd '}' | wc -c)
  [ "$open_b" -gt 0 ] 2>/dev/null && [ "$open_b" -eq "$close_b" ] 2>/dev/null || return 1
  printf '%s' "$flat" | grep -Eq '"ICD"[[:space:]]*:[[:space:]]*\{.*"library_path"[[:space:]]*:' || return 1
  lib_path=$(printf '%s' "$flat" | sed -n 's/.*"library_path"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
  [ -n "$lib_path" ] || return 1
  case "$lib_path" in
    *[[:space:]]* | *..*) return 1 ;;
    /*) ;;
    ./*) lib_path="/usr/local/share/omalauncher/vulkan-override/${lib_path#./}" ;;
    *) lib_path="/usr/local/share/omalauncher/vulkan-override/$lib_path" ;;
  esac
  lib_host="$ROOTFS$lib_path"
  [ -f "$lib_host" ] && [ -r "$lib_host" ] || return 1
  elf_hex=$(od -An -tx1 -N20 "$lib_host" 2>/dev/null | tr -s ' \t\r\n' ' ' | sed 's/^ //;s/ $//')
  case "$elf_hex" in
    "7f 45 4c 46 02 01 "*" 03 00 b7 00")
      OVERRIDE_LIB="$lib_path"
      return 0
      ;;
    *) return 1 ;;
  esac
}

append_zink_if_present() {
  if [ -r "$ROOTFS/usr/local/omalauncher-mesa/lib/libEGL_mesa.so" ] && [ -r "$ROOTFS/usr/local/share/glvnd/egl_vendor.d/50_mesa.json" ]; then
    RESOLVED_GRAPHICS_ENV="${RESOLVED_GRAPHICS_ENV}
MESA_LOADER_DRIVER_OVERRIDE=zink
GALLIUM_DRIVER=zink
LIBGL_DRIVERS_PATH=/usr/local/omalauncher-mesa/lib/dri
__EGL_VENDOR_LIBRARY_FILENAMES=/usr/local/share/glvnd/egl_vendor.d/50_mesa.json"
  fi
}

set_software_env() {
  RESOLVED_GRAPHICS_ENV="LIBGL_ALWAYS_SOFTWARE=1
VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.json
VK_DRIVER_FILES=/usr/share/vulkan/icd.d/lvp_icd.json"
}

resolve_graphics_env() {
  if validate_vulkan_override; then
    RESOLVED_GRAPHICS_ENV="VK_ICD_FILENAMES=$OVERRIDE_GUEST
VK_DRIVER_FILES=$OVERRIDE_GUEST
MESA_VK_WSI_DEBUG=sw"
    if is_mali_csf; then
      case "$OVERRIDE_LIB" in
        *panfrost* | *panvk*)
          RESOLVED_GRAPHICS_ENV="${RESOLVED_GRAPHICS_ENV}
PANVK_KBASE_TILER_IR=0
PANVK_KBASE_HEAP_CHUNKS=10,400"
          ;;
      esac
    fi
    append_zink_if_present
    return 0
  fi

  case "${OMALAUNCHER_GRAPHICS_ENV:-}" in
    *LIBGL_ALWAYS_SOFTWARE=1*)
      set_software_env
      return 0
      ;;
  esac

  panvk_icd="/usr/local/share/vulkan/icd.d/panfrost_icd.aarch64.json"
  if has_dev_node "$HOST_DEV_DIR/mali0" && [ -r "$ROOTFS$panvk_icd" ]; then
    RESOLVED_GRAPHICS_ENV="VK_ICD_FILENAMES=$panvk_icd
VK_DRIVER_FILES=$panvk_icd
MESA_VK_WSI_DEBUG=sw"
    if is_mali_csf; then
      RESOLVED_GRAPHICS_ENV="${RESOLVED_GRAPHICS_ENV}
PANVK_KBASE_TILER_IR=0
PANVK_KBASE_HEAP_CHUNKS=10,400"
    fi
    append_zink_if_present
    return 0
  fi

  turnip_icd="/usr/local/share/vulkan/icd.d/freedreno_icd.aarch64.json"
  if has_dev_node "$HOST_DEV_DIR/kgsl-3d0" && [ -r "$ROOTFS$turnip_icd" ]; then
    case "${OMALAUNCHER_GRAPHICS_ENV:-}" in
      *freedreno_icd.aarch64.json*)
        RESOLVED_GRAPHICS_ENV="VK_ICD_FILENAMES=$turnip_icd
VK_DRIVER_FILES=$turnip_icd
MESA_VK_WSI_DEBUG=sw"
        append_zink_if_present
        return 0
        ;;
    esac
  fi

  set_software_env
}

ensure_chrome_sandbox() {
  for sb in \
    "$ROOTFS/usr/lib/chromium/chrome-sandbox" \
    "$ROOTFS/usr/lib/ungoogled-chromium/chrome-sandbox" \
    "$ROOTFS"/opt/brave.com/*/chrome-sandbox \
    "$ROOTFS"/usr/lib/brave*/chrome-sandbox \
    "$ROOTFS"/opt/vivaldi*/vivaldi-sandbox \
    "$ROOTFS"/usr/lib/vivaldi*/vivaldi-sandbox \
    "$ROOTFS"/opt/google/chrome*/chrome-sandbox; do
    if [ -f "$sb" ]; then
      chown 0:0 "$sb" 2>/dev/null || true
      chmod 4755 "$sb" 2>/dev/null || true
    fi
  done
}

ensure_shared_config() {
  SHARED_DIR="$ROOTFS/var/lib/omalauncher/config"
  mkdir -p "$SHARED_DIR" "$ROOTFS/root/.config" "$ROOTFS/home/alarm/.config" 2>/dev/null || true
  owner_uid=0
  case "${APP_GID:-}" in
    '' | *[!0-9]*) ;;
    *) [ "$APP_GID" -gt 0 ] && owner_uid="$APP_GID" ;;
  esac
  chown "${owner_uid}:961" "$SHARED_DIR" 2>/dev/null || true
  chmod 2775 "$SHARED_DIR" 2>/dev/null || true
  ROOT_CFG="$ROOTFS/root/.config/omalauncher"
  if [ -d "$ROOT_CFG" ] && [ ! -L "$ROOT_CFG" ]; then
    for item in "$ROOT_CFG"/* "$ROOT_CFG"/.[!.]*; do
      [ -e "$item" ] || continue
      is_mounted "$item" && continue
      base=${item##*/}
      if [ ! -e "$SHARED_DIR/$base" ]; then
        cp -a "$item" "$SHARED_DIR/$base" 2>/dev/null || true
      fi
    done
    has_cfg_mount=0
    if [ -r /proc/self/mountinfo ]; then
      while read -r _i _p _d _rt mp _rs; do
        case "$mp" in
          "$ROOT_CFG" | "$ROOT_CFG"/*)
            has_cfg_mount=1
            break
            ;;
        esac
      done </proc/self/mountinfo
    fi
    if [ "$has_cfg_mount" = "0" ]; then
      rm -rf "$ROOT_CFG" 2>/dev/null || true
      ln -sfn ../../var/lib/omalauncher/config "$ROOT_CFG" 2>/dev/null || true
    fi
  elif [ ! -L "$ROOT_CFG" ]; then
    ln -sfn ../../var/lib/omalauncher/config "$ROOT_CFG" 2>/dev/null || true
  fi
  if [ ! -L "$ROOTFS/home/alarm/.config/omalauncher" ]; then
    rm -rf "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
    ln -sfn ../../../var/lib/omalauncher/config "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
    chown -h 961:961 "$ROOTFS/home/alarm/.config/omalauncher" 2>/dev/null || true
  fi
  chmod 700 "$ROOTFS/root" 2>/dev/null || true
  chown 961:961 "$ROOTFS/home/alarm" "$ROOTFS/home/alarm/.config" 2>/dev/null || true
}

setup_mounts() {
  ROOTFS=$(realpath "$RAW_ROOTFS" 2>/dev/null || printf '%s' "$RAW_ROOTFS")
  TMP_DIR=$(realpath "$TMP_DIR" 2>/dev/null || printf '%s' "$TMP_DIR")
  RUNTIME_DIR=$(realpath "$RUNTIME_DIR" 2>/dev/null || printf '%s' "$RUNTIME_DIR")
  mkdir -p "$TMP_DIR" 2>/dev/null || true
  if [ -z "${OMALAUNCHER_CHROOT_STATE_DIR:-}" ]; then
    case "$ROOTFS" in
      */*) STATE_DIR="${ROOTFS%/*}/chroot-state" ;;
      *) STATE_DIR="$TMP_DIR" ;;
    esac
  fi
  ensure_state_dir
  LOG_FILE="$STATE_DIR/chroot-err.log"

  LOCK_DIR="$STATE_DIR/.chroot-mount.lock"
  i=0
  while ! mkdir "$LOCK_DIR" 2>/dev/null; do
    lock_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null || true)
    if [ -n "$lock_pid" ] && ! kill -0 "$lock_pid" 2>/dev/null; then
      rm -rf "$LOCK_DIR" 2>/dev/null || true
      continue
    fi
    i=$((i + 1))
    if [ "$i" -ge 100 ]; then
      rm -rf "$LOCK_DIR" 2>/dev/null || true
      mkdir "$LOCK_DIR" 2>/dev/null || true
      break
    fi
    sleep 0.1 2>/dev/null || sleep 1
  done
  printf '%s\n' "$$" >"$LOCK_DIR/pid" 2>/dev/null || true
  trap 'rm -rf "$LOCK_DIR" 2>/dev/null || true' EXIT INT TERM

  if [ -e "$ROOTFS/dev/.omalauncher-ready" ] && [ -e "$ROOTFS/proc/self" ]; then
    rm -rf "$LOCK_DIR" 2>/dev/null || true
    trap - EXIT INT TERM
    return 0
  fi

  : >"$LOG_FILE" 2>/dev/null || true
  if [ "${APP_GID:-0}" -gt 0 ] 2>/dev/null; then
    chown "$APP_GID:$APP_GID" "$LOG_FILE" 2>/dev/null || true
  fi
  chmod 600 "$LOG_FILE" 2>/dev/null || true

  mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev" "$ROOTFS/tmp" "$ROOTFS/run/user/0" 2>>"$LOG_FILE" || true

  if ! is_mounted "$ROOTFS" && ! is_mounted "$RAW_ROOTFS"; then
    mount -o bind "$ROOTFS" "$ROOTFS" 2>>"$LOG_FILE" || true
  fi
  if is_mounted "$ROOTFS"; then
    mount -o remount,bind,suid,dev "$ROOTFS" 2>>"$LOG_FILE" || true
  elif is_mounted "$RAW_ROOTFS"; then
    mount -o remount,bind,suid,dev "$RAW_ROOTFS" 2>>"$LOG_FILE" || true
  fi

  if ! is_mounted "$ROOTFS/proc"; then
    mount -t proc proc "$ROOTFS/proc" 2>>"$LOG_FILE" || mount -o bind /proc "$ROOTFS/proc" 2>>"$LOG_FILE" || {
      log_err "failed to mount $ROOTFS/proc"
      return 1
    }
  fi

  if ! is_mounted "$ROOTFS/sys"; then
    mount -t sysfs sysfs "$ROOTFS/sys" 2>>"$LOG_FILE" || mount -o bind /sys "$ROOTFS/sys" 2>>"$LOG_FILE" || true
  fi

  # Android /dev is a shared mount; a private tmpfs with copied/mknod device nodes avoids toybox losetup and host propagation.
  fresh_dev=0
  if ! is_mounted "$ROOTFS/dev"; then
    if mount -t tmpfs -o mode=755,nosuid tmpfs "$ROOTFS/dev" 2>>"$LOG_FILE"; then
      fresh_dev=1
      ln -sfn /proc/self/fd "$ROOTFS/dev/fd" 2>/dev/null || true
      ln -sfn /proc/self/fd/0 "$ROOTFS/dev/stdin" 2>/dev/null || true
      ln -sfn /proc/self/fd/1 "$ROOTFS/dev/stdout" 2>/dev/null || true
      ln -sfn /proc/self/fd/2 "$ROOTFS/dev/stderr" 2>/dev/null || true
      for n in null zero full random urandom tty ptmx ashmem mali0 kgsl-3d0 ion tun dri kvm vhost-vsock fuse loop-control; do
        copy_dev_node "$n"
      done
      mkdir -p "$ROOTFS/dev/net" 2>/dev/null || true
      [ -e "$ROOTFS/dev/tun" ] && ln -sfn ../tun "$ROOTFS/dev/net/tun" 2>/dev/null || true
      for lp in /dev/block/loop[0-9]*; do
        [ -b "$lp" ] && [ ! -e "$ROOTFS/dev/${lp#/dev/block/}" ] && cp -a "$lp" "$ROOTFS/dev/${lp#/dev/block/}" 2>/dev/null || true
      done
      mkdir -p /dev/bus "$ROOTFS/dev/bus" 2>/dev/null || true
      mount -o bind /dev/bus "$ROOTFS/dev/bus" 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/null" ] || mknod -m 666 "$ROOTFS/dev/null" c 1 3 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/zero" ] || mknod -m 666 "$ROOTFS/dev/zero" c 1 5 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/full" ] || mknod -m 666 "$ROOTFS/dev/full" c 1 7 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/random" ] || mknod -m 666 "$ROOTFS/dev/random" c 1 8 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/urandom" ] || mknod -m 666 "$ROOTFS/dev/urandom" c 1 9 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/tty" ] || mknod -m 666 "$ROOTFS/dev/tty" c 5 0 2>>"$LOG_FILE" || true
      [ -c "$ROOTFS/dev/ptmx" ] || mknod -m 666 "$ROOTFS/dev/ptmx" c 5 2 2>>"$LOG_FILE" || true
    else
      mount -o bind /dev "$ROOTFS/dev" 2>>"$LOG_FILE" || {
        log_err "failed to mount $ROOTFS/dev"
        return 1
      }
      mount -o rslave "$ROOTFS/dev" 2>/dev/null || mount -o private "$ROOTFS/dev" 2>/dev/null || true
    fi
  fi

  ensure_gpu_dev_nodes

  mkdir -p "$ROOTFS/dev/pts" "$ROOTFS/dev/shm" 2>/dev/null || true
  if [ "$fresh_dev" = "1" ] || [ ! -e "$ROOTFS/dev/pts/ptmx" ] || ! is_mounted "$ROOTFS/dev/pts"; then
    mount -o bind /dev/pts "$ROOTFS/dev/pts" 2>>"$LOG_FILE" || {
      log_err "failed to bind /dev/pts -> $ROOTFS/dev/pts"
      return 1
    }
  fi

  bind_dir "$TMP_DIR" "$ROOTFS/tmp" 2 || return 1
  if [ "$fresh_dev" = "1" ] || ! is_mounted "$ROOTFS/dev/shm"; then
    mount -t tmpfs -o mode=1777,nosuid,nodev,size=512m tmpfs "$ROOTFS/dev/shm" 2>>"$LOG_FILE" \
      || bind_dir "$TMP_DIR" "$ROOTFS/dev/shm" 2 || true
  fi
  # Wayland and XDG clients expect XDG_RUNTIME_DIR to stay 0700 rather than group-writable.
  bind_dir "$RUNTIME_DIR" "$ROOTFS/run/user/0" 0 || return 1

  if ! is_mounted "$ROOTFS/sdcard"; then
    mkdir -p "$ROOTFS/sdcard" 2>/dev/null || true
    for cand in "$STORAGE_DIR" /mnt/user/0/emulated/0 /data/media/0; do
      [ -n "$cand" ] && [ -d "$cand" ] || continue
      if mount -o bind "$cand" "$ROOTFS/sdcard" 2>>"$LOG_FILE"; then
        break
      fi
    done
  fi

  if [ -n "$CJK_FONT" ] && [ -f "$CJK_FONT" ]; then
    dst_font="$ROOTFS/usr/share/fonts/android/NotoSansCJK-Regular.ttc"
    mkdir -p "$(dirname "$dst_font")" 2>/dev/null || true
    [ -f "$dst_font" ] || touch "$dst_font" 2>/dev/null || true
    is_mounted "$dst_font" || mount -o bind "$CJK_FONT" "$dst_font" 2>>"$LOG_FILE" || true
  fi

  ensure_shared_config

  if [ -n "$DATA_BINDS" ]; then
    old_ifs=$IFS
    IFS='
'
    for pair in $DATA_BINDS; do
      [ -n "$pair" ] || continue
      host_path=${pair%%:*}
      guest_path=${pair#*:}
      [ -n "$host_path" ] && [ -n "$guest_path" ] || continue
      case "$guest_path" in
        /root/.config/omalauncher/*)
          guest_path="/var/lib/omalauncher/config/${guest_path#/root/.config/omalauncher/}"
          ;;
      esac
      bind_dir "$host_path" "$ROOTFS$guest_path" 1 || true
    done
    IFS=$old_ifs
  fi

  # proot --link2symlink stores targets under $ROOTFS/var/lib/proot/l2s; mirror that path inside chroot.
  if [ -d "$ROOTFS/var/lib/proot/l2s" ]; then
    for base in "$ROOTFS" "$RAW_ROOTFS"; do
      [ -n "$base" ] || continue
      l2s_parent="$ROOTFS$base/var/lib/proot"
      if [ ! -e "$l2s_parent/l2s" ]; then
        mkdir -p "$l2s_parent" 2>/dev/null || true
        ln -sfn /var/lib/proot/l2s "$l2s_parent/l2s" 2>/dev/null || true
      fi
    done
  fi

  ensure_chrome_sandbox
  : >"$ROOTFS/dev/.omalauncher-ready" 2>/dev/null || true

  rm -rf "$LOCK_DIR" 2>/dev/null || true
  trap - EXIT INT TERM
  return 0
}

# Android SELinux MCS blocks untrusted_app (proot/Wayland/MCP/agent-status) from accessing app_data_file:s0 files created by KSU chroot without the app's categories.
ensure_selinux_mcs() {
  ensure_state_dir
  LOCK_MCS="$STATE_DIR/.chroot-mcs.lock"
  i=0
  while ! mkdir "$LOCK_MCS" 2>/dev/null; do
    [ -e "$ROOTFS/dev/.omalauncher-ctx-ready" ] && return 0
    lock_pid=$(cat "$LOCK_MCS/pid" 2>/dev/null || true)
    if [ -n "$lock_pid" ] && ! kill -0 "$lock_pid" 2>/dev/null; then
      rm -rf "$LOCK_MCS" 2>/dev/null || true
      continue
    fi
    i=$((i + 1))
    if [ "$i" -ge 150 ]; then
      rm -rf "$LOCK_MCS" 2>/dev/null || true
      mkdir "$LOCK_MCS" 2>/dev/null || true
      break
    fi
    sleep 0.1 2>/dev/null || sleep 1
  done
  printf '%s\n' "$$" >"$LOCK_MCS/pid" 2>/dev/null || true
  trap 'rm -rf "$LOCK_MCS" 2>/dev/null || true' EXIT INT TERM
  if [ -e "$ROOTFS/dev/.omalauncher-ctx-ready" ]; then
    rm -rf "$LOCK_MCS" 2>/dev/null || true
    trap - EXIT INT TERM
    return 0
  fi

  APP_CTX=$(stat -c %C "$RUNTIME_DIR" 2>/dev/null || stat -c %C "$TMP_DIR" 2>/dev/null || true)
  case "$APP_CTX" in
    u:object_r:app_data_file:s0:c*)
      if [ "$(cat "$ROOTFS/var/lib/omalauncher-mcs" 2>/dev/null || true)" != "$APP_CTX" ]; then
        find "$ROOTFS" -xdev -user root -exec chcon -h "$APP_CTX" {} + 2>/dev/null || true
        chcon -Rh "$APP_CTX" "$TMP_DIR" "$RUNTIME_DIR" 2>/dev/null || true
        if [ -n "$DATA_BINDS" ]; then
          old_ifs=$IFS
          IFS='
'
          for pair in $DATA_BINDS; do
            host_path=${pair%%:*}
            [ -d "$host_path" ] && chcon -Rh "$APP_CTX" "$host_path" 2>/dev/null || true
          done
          IFS=$old_ifs
        fi
        mkdir -p "$ROOTFS/var/lib" 2>/dev/null || true
        printf '%s\n' "$APP_CTX" >"$ROOTFS/var/lib/omalauncher-mcs" 2>/dev/null || true
        chcon -h "$APP_CTX" "$ROOTFS/var/lib/omalauncher-mcs" 2>/dev/null || true
      fi
      chcon -h "$APP_CTX" "$LOG_FILE" 2>/dev/null || true
      CUR_CTX=$(tr -d '\0' </proc/self/attr/current 2>/dev/null || true)
      case "$CUR_CTX" in
        u:r:*:s0)
          CAND_CTX="${CUR_CTX%:s0}:${APP_CTX#u:object_r:*:}"
          if [ -x /system/bin/runcon ] && /system/bin/runcon "$CAND_CTX" /system/bin/true 2>/dev/null; then
            printf '%s\n' "$CAND_CTX" >"$ROOTFS/dev/.omalauncher-ctx" 2>/dev/null || true
          else
            rm -f "$ROOTFS/dev/.omalauncher-ctx" 2>/dev/null || true
          fi
          ;;
      esac
      ;;
  esac
  : >"$ROOTFS/dev/.omalauncher-ctx-ready" 2>/dev/null || true
  rm -rf "$LOCK_MCS" 2>/dev/null || true
  trap - EXIT INT TERM
}

ensure_wayland_sepolicy() {
  [ -e "$ROOTFS/dev/.omalauncher-wl-sepolicy-v3" ] && return 0
  WL_POLICY="allow untrusted_app tmpfs file { read write getattr map }; allow untrusted_app ksu fd use; allow untrusted_app ksu fifo_file { read write getattr }"
  KSUD_BIN=""
  for c in /data/adb/ksu/bin/ksud /data/adb/ksud; do
    if [ -x "$c" ]; then
      KSUD_BIN=$c
      break
    fi
  done
  if [ -z "$KSUD_BIN" ]; then
    KSUD_BIN=$(command -v ksud 2>/dev/null || true)
  fi
  if [ -n "$KSUD_BIN" ] && [ -x "$KSUD_BIN" ]; then
    "$KSUD_BIN" sepolicy patch "$WL_POLICY" >/dev/null 2>&1 \
      && : >"$ROOTFS/dev/.omalauncher-wl-sepolicy-v3" 2>/dev/null || true
  elif command -v magiskpolicy >/dev/null 2>&1; then
    magiskpolicy --live \
      "allow untrusted_app tmpfs file { read write getattr map }" \
      "allow untrusted_app ksu fd use" \
      "allow untrusted_app ksu fifo_file { read write getattr }" >/dev/null 2>&1 \
      && : >"$ROOTFS/dev/.omalauncher-wl-sepolicy-v3" 2>/dev/null || true
  else
    : >"$ROOTFS/dev/.omalauncher-wl-sepolicy-v3" 2>/dev/null || true
  fi
}

reopen_ksu_pty() {
  for fd in 0 1 2; do
    [ -t "$fd" ] || continue
    tty_link=$(readlink "/proc/self/fd/$fd" 2>/dev/null || true)
    case "$tty_link" in
      /dev/pts/[0-9]* | "$ROOTFS"/dev/pts/[0-9]* | "$RAW_ROOTFS"/dev/pts/[0-9]*)
        tty_num=${tty_link##*/}
        case "$tty_num" in
          *[!0-9]* | '') continue ;;
        esac
        real_tty="$HOST_DEV_DIR/pts/$tty_num"
        [ -c "$real_tty" ] || continue
        fd_rdev=$(stat -L -c '%t:%T' "/proc/self/fd/$fd" 2>/dev/null || true)
        [ "$fd_rdev" = "0:0" ] || continue
        ( : <>"$real_tty" ) 2>/dev/null || continue
        case "$fd" in
          0) exec 0<>"$real_tty" ;;
          1) exec 1<>"$real_tty" ;;
          2) exec 2<>"$real_tty" ;;
        esac
        ;;
    esac
  done
}

if [ "${OMALAUNCHER_PROBE_GPU_ENV:-0}" = "1" ]; then
  resolve_graphics_env
  printf '%s\n' "$RESOLVED_GRAPHICS_ENV"
  exit 0
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-ready" ] || [ ! -e "$ROOTFS/proc/self" ]; then
  setup_mounts || exit 1
else
  ensure_gpu_dev_nodes
  if ! is_mounted "$ROOTFS/var/lib/omalauncher/config/widgets" && [ -n "$DATA_BINDS" ]; then
    case "$DATA_BINDS" in
      */root/.config/omalauncher/*)
        ensure_shared_config
        old_ifs=$IFS
        IFS='
'
        for pair in $DATA_BINDS; do
          [ -n "$pair" ] || continue
          host_path=${pair%%:*}
          guest_path=${pair#*:}
          case "$guest_path" in
            /root/.config/omalauncher/*)
              bind_dir "$host_path" "$ROOTFS/var/lib/omalauncher/config/${guest_path#/root/.config/omalauncher/}" 1 || true
              ;;
          esac
        done
        IFS=$old_ifs
        ;;
    esac
  fi
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-ctx-ready" ]; then
  ensure_selinux_mcs
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-wl-sepolicy-v3" ]; then
  ensure_wayland_sepolicy
fi

CHROOT_BIN=/system/bin/chroot
if [ ! -x "$CHROOT_BIN" ]; then
  CHROOT_BIN=$(command -v chroot 2>/dev/null || true)
  if [ -z "$CHROOT_BIN" ]; then
    for c in /sbin/chroot /debug_ramdisk/chroot; do
      if [ -x "$c" ]; then
        CHROOT_BIN=$c
        break
      fi
    done
  fi
fi
if [ -z "$CHROOT_BIN" ] || [ ! -x "$CHROOT_BIN" ]; then
  log_err "chroot binary not found in PATH=$PATH"
  exit 127
fi

if [ ! -e "$ROOTFS/dev/.omalauncher-cfg-acl-v1" ] && [ -d "$ROOTFS/var/lib/omalauncher/config" ]; then
  if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
    "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
      appgid=$1
      d="/var/lib/omalauncher/config"
      [ -d "$d" ] || exit 0
      /usr/bin/setfacl -R -m "u:961:rwX,g:961:rwX" "$d" 2>/dev/null || true
      find "$d" -type d -exec /usr/bin/setfacl -m "d:u:961:rwX,d:g:961:rwX" {} + 2>/dev/null || true
      if [ "${appgid:-0}" -gt 0 ] 2>/dev/null; then
        /usr/bin/setfacl -R -m "u:${appgid}:rwX,g:${appgid}:rwX" "$d" 2>/dev/null || true
        find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${appgid}:rwX,d:g:${appgid}:rwX" {} + 2>/dev/null || true
      fi
    ' _ "$APP_GID" 2>/dev/null || true
  fi
  : >"$ROOTFS/dev/.omalauncher-cfg-acl-v1" 2>/dev/null || true
fi

ALARM_UID=961
ALARM_GID=961

ensure_guest_ids() {
  [ -d "$ROOTFS/etc" ] || return 0
  need_ids=0
  grep -q "^alarm:" "$ROOTFS/etc/passwd" 2>/dev/null || need_ids=1
  grep -q "^alarm:" "$ROOTFS/etc/group" 2>/dev/null || need_ids=1
  grep -q ":3003:" "$ROOTFS/etc/group" 2>/dev/null || need_ids=1
  grep -q ":1023:" "$ROOTFS/etc/group" 2>/dev/null || need_ids=1
  [ "$need_ids" -eq 0 ] && return 0

  write_guest_ids() {
    if ! grep -q "^alarm:" "$ROOTFS/etc/passwd" 2>/dev/null; then
      printf 'alarm:x:%s:%s::/home/alarm:/bin/bash\n' "$ALARM_UID" "$ALARM_GID" >>"$ROOTFS/etc/passwd" 2>/dev/null || true
    fi
    if ! grep -q "^alarm:" "$ROOTFS/etc/group" 2>/dev/null; then
      printf 'alarm:x:%s:\n' "$ALARM_GID" >>"$ROOTFS/etc/group" 2>/dev/null || true
    fi
    if ! grep -q ":3003:" "$ROOTFS/etc/group" 2>/dev/null; then
      printf 'aid_inet:x:3003:\n' >>"$ROOTFS/etc/group" 2>/dev/null || true
    fi
    if ! grep -q ":1023:" "$ROOTFS/etc/group" 2>/dev/null; then
      printf 'aid_media_rw:x:1023:\n' >>"$ROOTFS/etc/group" 2>/dev/null || true
    fi
  }

  if command -v flock >/dev/null 2>&1; then
    (
      flock -x 9
      write_guest_ids
    ) 9>>"$ROOTFS/etc/.oma-passwd.lock" 2>/dev/null || true
  else
    ensure_state_dir
    passwd_lock="$STATE_DIR/.passwd.lock"
    li=0
    while ! mkdir "$passwd_lock" 2>/dev/null; do
      lpid=$(cat "$passwd_lock/pid" 2>/dev/null || true)
      if [ -n "$lpid" ] && ! kill -0 "$lpid" 2>/dev/null; then
        rm -rf "$passwd_lock" 2>/dev/null || true
        continue
      fi
      li=$((li + 1))
      if [ "$li" -ge 100 ]; then
        rm -rf "$passwd_lock" 2>/dev/null || true
        mkdir "$passwd_lock" 2>/dev/null || true
        break
      fi
      sleep 0.1 2>/dev/null || sleep 1
    done
    printf '%s\n' "$$" >"$passwd_lock/pid" 2>/dev/null || true
    write_guest_ids
    rm -rf "$passwd_lock" 2>/dev/null || true
  fi
}

GUEST_HOME="/root"
GUEST_XDG_RUNTIME_DIR="/run/user/0"
USER_NAME="root"
ALARM_GROUPS="961,3003,1023"
if [ "${OMALAUNCHER_RUN_AS_ALARM:-0}" = "1" ]; then
  if [ ! -x "$ROOTFS/usr/bin/setpriv" ]; then
    log_err "cannot drop uid for guest app"
    exit 1
  fi
  USER_NAME="alarm"
  GUEST_HOME="/home/alarm"
  ensure_guest_ids
  ensure_shared_config
  if [ -r "$ROOTFS/etc/group" ]; then
    wheel_gid=$(awk -F: '$1 == "wheel" { print $3; exit }' "$ROOTFS/etc/group" 2>/dev/null || true)
    case "$wheel_gid" in
      '' | *[!0-9]*) ;;
      *) ALARM_GROUPS="$ALARM_GROUPS,$wheel_gid" ;;
    esac
  fi
  GUEST_XDG_RUNTIME_DIR="/run/user/$ALARM_UID"
  ALARM_RUN="$ROOTFS$GUEST_XDG_RUNTIME_DIR"
  mkdir -p "$ALARM_RUN" "$ROOTFS/home/alarm/.config" "$ROOTFS/home/alarm/.local/share/pki" "$ROOTFS/home/alarm/.cache" "$ROOTFS/home/alarm/Downloads" 2>/dev/null || true
  chown "$ALARM_UID:$ALARM_GID" "$ALARM_RUN" "$ROOTFS/home/alarm" "$ROOTFS/home/alarm/.config" "$ROOTFS/home/alarm/.local" "$ROOTFS/home/alarm/.local/share" "$ROOTFS/home/alarm/.local/share/pki" "$ROOTFS/home/alarm/.cache" "$ROOTFS/home/alarm/Downloads" 2>/dev/null || true
  chmod 700 "$ALARM_RUN" 2>/dev/null || true
  for s in "$ROOTFS"/run/user/0/wayland-* "$ROOTFS"/run/user/0/pipewire-* "$ROOTFS"/run/user/0/bus "$ROOTFS"/run/user/0/sway-ipc.*.sock "$ROOTFS"/run/user/0/phone.sock; do
    case "$s" in
      *.lock) continue ;;
    esac
    if [ -S "$s" ]; then
      s_base=${s##*/}
      ln -sfn "/run/user/0/$s_base" "$ALARM_RUN/$s_base" 2>/dev/null || true
      chown -h "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/$s_base" 2>/dev/null || true
    fi
  done
  if [ -S "$ROOTFS/run/user/0/pulse/native" ]; then
    mkdir -p "$ALARM_RUN/pulse" 2>/dev/null || true
    chown "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/pulse" 2>/dev/null || true
    chmod 700 "$ALARM_RUN/pulse" 2>/dev/null || true
    ln -sfn /run/user/0/pulse/native "$ALARM_RUN/pulse/native" 2>/dev/null || true
    chown -h "$ALARM_UID:$ALARM_GID" "$ALARM_RUN/pulse/native" 2>/dev/null || true
  fi
  if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
    "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
      auid=$1
      for d in /run/user /run/user/0 /run/user/0/pulse; do
        [ -e "$d" ] && /usr/bin/setfacl -m "u:${auid}:x" "$d" 2>/dev/null || true
      done
      [ -d /run/user/0/agent-status-replies ] && /usr/bin/setfacl -m "u:${auid}:rx" /run/user/0/agent-status-replies 2>/dev/null || true
      for s in /run/user/0/wayland-* /run/user/0/pipewire-* /run/user/0/bus /run/user/0/sway-ipc.*.sock /run/user/0/phone.sock /run/user/0/pulse/native; do
        case "$s" in *.lock) continue ;; esac
        [ -S "$s" ] && /usr/bin/setfacl -m "u:${auid}:rw" "$s" 2>/dev/null || true
      done
    ' _ "$ALARM_UID" 2>/dev/null || true
  fi
  if [ ! -e "$ROOTFS/dev/.omalauncher-uid-fixed-v6" ]; then
    ensure_chrome_sandbox
    chmod 700 "$ROOTFS/root" 2>/dev/null || true
    for d in "$ROOTFS/home/alarm" "$ROOTFS/home/alarm/.config" "$ROOTFS/home/alarm/.local" "$ROOTFS/home/alarm/.local/share" "$ROOTFS/home/alarm/.local/share/pki" "$ROOTFS/home/alarm/.cache" "$ROOTFS/home/alarm/Downloads"; do
      [ -e "$d" ] && find "$d" -user 0 -exec chown -h "$ALARM_UID:$ALARM_GID" {} + 2>/dev/null || true
    done
    if [ -x "$ROOTFS/usr/bin/setfacl" ]; then
      "$CHROOT_BIN" "$ROOTFS" /bin/sh -c '
        auid=$1; agid=$2; appgid=$3
        d="/var/lib/omalauncher/config"
        if [ -d "$d" ]; then
          /usr/bin/setfacl -R -m "u:${auid}:rwX,g:${agid}:rwX" "$d" 2>/dev/null || true
          find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${auid}:rwX,d:g:${agid}:rwX" {} + 2>/dev/null || true
          if [ "${appgid:-0}" -gt 0 ] 2>/dev/null; then
            /usr/bin/setfacl -R -m "u:${appgid}:rwX,g:${appgid}:rwX" "$d" 2>/dev/null || true
            find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${appgid}:rwX,d:g:${appgid}:rwX" {} + 2>/dev/null || true
          fi
        fi
        for d in /home/alarm/Downloads /home/alarm/.cache /home/alarm/.local/share/pki; do
          if [ -d "$d" ]; then
            /usr/bin/setfacl -R -m "u:${auid}:rwX,g:${agid}:rwX" "$d" 2>/dev/null || true
            find "$d" -type d -exec /usr/bin/setfacl -m "d:u:${auid}:rwX,d:g:${agid}:rwX" {} + 2>/dev/null || true
          fi
        done
      ' _ "$ALARM_UID" "$ALARM_GID" "$APP_GID" 2>/dev/null || true
    fi
    : >"$ROOTFS/dev/.omalauncher-uid-fixed-v6" 2>/dev/null || true
  fi
fi

umask 0002
set -- \
  HOME="$GUEST_HOME" \
  USER="$USER_NAME" \
  LANG="C.UTF-8" \
  TZ="${OMALAUNCHER_TZ:-UTC}" \
  TERM="xterm-256color" \
  PATH="/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:${GUEST_HOME}/.local/bin:${GUEST_HOME}/.local/share/mise/shims" \
  MISE_NPM_PACKAGE_MANAGER="npm" \
  DISABLE_AUTOUPDATER="1" \
  OPENCODE_DISABLE_AUTOUPDATE="1" \
  GROK_DISABLE_AUTOUPDATER="1" \
  BROWSER="xdg-open" \
  EDITOR="${OMALAUNCHER_EDITOR:-omarchy-edit}" \
  VISUAL="${OMALAUNCHER_EDITOR:-omarchy-edit}" \
  XDG_RUNTIME_DIR="$GUEST_XDG_RUNTIME_DIR" \
  DBUS_SESSION_BUS_ADDRESS="${OMALAUNCHER_DBUS:-unix:path=/run/user/0/bus}" \
  PULSE_SERVER="unix:/run/user/0/pulse/native" \
  GIT_CONFIG_COUNT="1" \
  GIT_CONFIG_KEY_0="safe.directory" \
  GIT_CONFIG_VALUE_0="*" \
  WAYLAND_DISPLAY="${OMALAUNCHER_WAYLAND:-wayland-0}" \
  XDG_SESSION_TYPE="wayland" \
  GDK_BACKEND="wayland" \
  QT_QPA_PLATFORM="wayland" \
  MOZ_ENABLE_WAYLAND="1" \
  SDL_VIDEODRIVER="wayland" \
  OMALAUNCHER_ROOT="ksu"

resolve_graphics_env
if [ -n "$RESOLVED_GRAPHICS_ENV" ]; then
  old_ifs=$IFS
  IFS='
'
  for kv in $RESOLVED_GRAPHICS_ENV; do
    if [ -n "$kv" ]; then
      set -- "$@" "$kv"
    fi
  done
  IFS=$old_ifs
fi

reopen_ksu_pty

TARGET_CTX=""
if [ -r "$ROOTFS/dev/.omalauncher-ctx" ]; then
  read -r TARGET_CTX <"$ROOTFS/dev/.omalauncher-ctx" 2>/dev/null || true
fi
if [ "$USER_NAME" = "alarm" ]; then
  if [ -n "$TARGET_CTX" ] && [ -x /system/bin/runcon ]; then
    exec /system/bin/runcon "$TARGET_CTX" "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /usr/bin/setpriv --reuid="$ALARM_UID" --regid="$ALARM_GID" --groups="$ALARM_GROUPS" /bin/sh -c 'cd "$HOME" 2>/dev/null || cd /; exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
  fi
  exec "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /usr/bin/setpriv --reuid="$ALARM_UID" --regid="$ALARM_GID" --groups="$ALARM_GROUPS" /bin/sh -c 'cd "$HOME" 2>/dev/null || cd /; exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
fi
if [ -n "$TARGET_CTX" ] && [ -x /system/bin/runcon ]; then
  exec /system/bin/runcon "$TARGET_CTX" "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /bin/sh -c 'cd /root && exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
fi
exec "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i "$@" /bin/sh -c 'cd /root && exec /bin/sh -c "$1"' _ "$GUEST_SCRIPT"
