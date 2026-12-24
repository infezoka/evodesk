#!/system/bin/sh
# Ручной сбор для одного ACC-цикла: logcat, kmsg, D-state + cmdline/fd.
D=/data/local/tmp/evo-sleep
S=$D/manual-$(date +%m%d-%H%M%S)
mkdir -p "$S"
echo "$S" > "$D/current"
cat /proc/sys/kernel/random/boot_id > "$S/boot_id"
logcat -b all -v threadtime -f "$S/logcat.txt" -r 8192 -n 8 &
echo $! > "$S/pid.logcat"
cat /dev/kmsg > "$S/kmsg.txt" &
echo $! > "$S/pid.kmsg"
echo $$ > "$S/pid.main"
i=0
while :; do
  i=$((i+1))
  {
    echo "--- $(date '+%H:%M:%S') wake=$(dumpsys power 2>/dev/null | sed -n 's/^ *mWakefulness=//p' | head -1)"
    ps -A -o STAT,PID,NAME 2>/dev/null | grep '^D' | head -20 | while read st pid nm; do
      echo "D $st $pid $nm cmd=$(tr '\0' ' ' < /proc/$pid/cmdline 2>/dev/null)"
      echo "  wchan=$(cat /proc/$pid/wchan 2>/dev/null)"
      ls -l /proc/$pid/fd 2>/dev/null | grep -E 'logger|\.csv|/storage/' | sed 's/^/  /'
    done
  } >> "$S/ds.txt" 2>&1
  # отдельно: потоки vold (главный подозреваемый в отказе freeze)
  vp=$(ps -A -o PID,NAME 2>/dev/null | grep ' vold$' | sed 's/^ *//' | cut -d' ' -f1)
  if [ -n "$vp" ]; then
    {
      echo "--- vold pid=$vp threads"
      for t in /proc/$vp/task/*; do
        [ -d "$t" ] || continue
        tid=${t##*/}
        st=$(sed 's/.*) //' "$t/stat" 2>/dev/null | cut -d' ' -f1)
        echo "  tid=$tid st=$st wchan=$(cat "$t/wchan" 2>/dev/null) name=$(cat "$t/comm" 2>/dev/null)"
        if [ "$st" = "D" ]; then
          sed 's/^/    /' "$t/stack" 2>/dev/null
        fi
      done
    } >> "$S/ds.txt" 2>&1
  fi
  sleep 1
done
