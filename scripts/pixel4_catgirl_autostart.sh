#!/system/bin/sh
# Pixel 4 Unattended Boot & Watchdog for Standalone CatgirlDesk APK (小鱼桌面)
# Installed at /data/adb/service.d/pixel4_catgirl_autostart.sh (chmod 755)

(
  while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
  done
  sleep 10

  # Allow true hardware display sleep when CatgirlDesk clears FLAG_KEEP_SCREEN_ON
  settings put global stay_on_while_plugged_in 0 >/dev/null 2>&1 || true
  settings put system screen_off_timeout 30000 >/dev/null 2>&1 || true

  launch_app() {
    input keyevent 224 >/dev/null 2>&1 || true
    wm dismiss-keyguard >/dev/null 2>&1 || true
    am start -n com.xiaoyu.catgirldesk/.MainActivity >/dev/null 2>&1 || true
  }

  launch_app

  # Silent 20-second watchdog loop (auto-recovers app if closed)
  while true; do
    sleep 20
    if [ -z "$(pidof com.xiaoyu.catgirldesk 2>/dev/null)" ]; then
      launch_app
    fi
  done
) &
