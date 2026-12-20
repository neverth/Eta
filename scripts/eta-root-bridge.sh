#!/system/bin/sh
# Eta 本地回环 Root 守护桥（放置于 /data/adb/service.d/eta-root-bridge.sh）
# 以 uid=0 运行 RootBridgeDaemonMain，绕过 ColorOS 17 oplus_secure_guard_new 对非 root UID 执行 /data/adb/ksud 的拦截。

PKG="io.github.mangi.eta"
DATA_FILES="/data/data/$PKG/files"
CONFIG_FILE="$DATA_FILES/.eta_root_bridge.json"
INTERNAL_DIR="/data/local/tmp/eta"
LOG_FILE="$INTERNAL_DIR/root-bridge.log"
PID_FILE="$INTERNAL_DIR/root-bridge.pid"

mkdir -p "$INTERNAL_DIR"

start_loop() {
  # 防止重复拉起多个守护循环
  if [ -f "$PID_FILE" ]; then
    OLD_PID="$(cat "$PID_FILE" 2>/dev/null)"
    if [ -n "$OLD_PID" ] && [ -d "/proc/$OLD_PID" ] && grep -q "eta-root-bridge" "/proc/$OLD_PID/cmdline" 2>/dev/null; then
      exit 0
    fi
  fi
  echo "$$" > "$PID_FILE"

  # 等待系统与包管理就绪
  i=0
  while [ "$i" -lt 60 ]; do
    APK="$(pm path "$PKG" 2>/dev/null | head -n 1 | sed 's/^package://')"
    if [ -n "$APK" ] && [ -f "$APK" ] && [ -d "$DATA_FILES" ]; then
      break
    fi
    sleep 2
    i=$((i + 1))
  done

  while true; do
    APK="$(pm path "$PKG" 2>/dev/null | head -n 1 | sed 's/^package://')"
    if [ -z "$APK" ] || [ ! -f "$APK" ] || [ ! -d "$DATA_FILES" ]; then
      sleep 5
      continue
    fi
    OWNER_UID="$(stat -c '%u' "$DATA_FILES" 2>/dev/null || echo "")"
    OWNER_GID="$(stat -c '%g' "$DATA_FILES" 2>/dev/null || echo "")"
    if [ -z "$OWNER_UID" ] || [ -z "$OWNER_GID" ]; then
      sleep 5
      continue
    fi

    echo "[$(date '+%F %T')] starting RootBridgeDaemonMain apk=$APK owner=$OWNER_UID:$OWNER_GID" >> "$LOG_FILE"
    CLASSPATH="$APK" /system/bin/app_process / io.github.mangi.eta.agent.device.RootBridgeDaemonMain \
      "$CONFIG_FILE" "$OWNER_UID" "$OWNER_GID" >> "$LOG_FILE" 2>&1
    RC="$?"
    echo "[$(date '+%F %T')] RootBridgeDaemonMain exited rc=$RC, restarting in 3s" >> "$LOG_FILE"
    sleep 3
  done
}

case "${1:-}" in
  --daemon-loop)
    start_loop
    ;;
  --restart)
    if [ -f "$PID_FILE" ]; then
      OLD_PID="$(cat "$PID_FILE" 2>/dev/null)"
      [ -n "$OLD_PID" ] && kill "$OLD_PID" 2>/dev/null || true
    fi
    pkill -f "RootBridgeDaemonMain" 2>/dev/null || true
    rm -f "$PID_FILE" "$CONFIG_FILE"
    nohup /system/bin/sh "$0" --daemon-loop >/dev/null 2>&1 &
    ;;
  *)
    nohup /system/bin/sh "$0" --daemon-loop >/dev/null 2>&1 &
    ;;
esac
