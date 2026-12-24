#!/system/bin/sh
# Сдвиг idle maintenance (FITRIM) из окна ACC off.
#
# Проблема: на ACC off Android запускает MountServiceIdler (job 808) -> vold делает
# FITRIM по свободному месту. Discard'ы забивают очередь virtio-диска, freeze не
# успевает за 20 с, QNX делает AllReboot (холодный старт). Если обрезка уже
# отработала при ACC on, повторной почти нет.
#
# Использование (root):
#   sh fstrim-shift.sh once     # один раз: отработать job 808 / fstrim, если нужно
#   sh fstrim-shift.sh abort    # на ACC off: sm idle-maint abort (страховка)
#   sh fstrim-shift.sh cancel   # убрать job 808 из очереди до ребута
#   sh fstrim-shift.sh status   # состояние: last-fstrim, состояние job 808
#
# Ограничения:
#   - ioctl FITRIM не прерывается abort'ом; abort помогает только между этапами;
#   - pm disable MountServiceIdler не делать (bootloop);
#   - не запускать в движении: обрезка грузит I/O на несколько секунд.

LOG=/data/local/tmp/evo-fstrim.log
MAX_AGE_SEC=72000   # 20 ч
JOB=808

log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG" 2>/dev/null; }

last_trim() { stat -c %Y /data/system/last-fstrim 2>/dev/null; }

job_state() { cmd jobscheduler get-job-state android "$JOB" 2>/dev/null | tr '\n' ' '; }

uidle() { dumpsys $1 2>/dev/null; }

case "$1" in
  status)
    echo "last-fstrim: $(last_trim)"
    echo "job $JOB: $(job_state)"
    echo "mount: $(dumpsys mount 2>/dev/null | grep -iE 'maint|trim' | head -3)"
    exit 0
    ;;
  abort)
    log "abort: sm idle-maint abort (job $(job_state))"
    sm idle-maint abort 2>&1 | while read -r l; do log "  $l"; done
    exit 0
    ;;
  cancel)
    # только пакет (shell cmd): cmd jobscheduler cancel android 808
    log "cancel: отмена job $JOB (до ребута/перепланирования)"
    cmd jobscheduler cancel android "$JOB" 2>&1 | while read -r l; do log "  $l"; done
    log "cancel: job=[$(job_state)]"
    exit 0
    ;;
  once)
    now=$(date +%s)
    lt=$(last_trim)
    if [ -n "$lt" ]; then
      age=$((now - lt))
    else
      age=999999
    fi
    log "once: last-fstrim=${lt:-none} age=${age}s job=[$(job_state)]"
    if [ "$age" -lt "$MAX_AGE_SEC" ]; then
      log "once: свежая обрезка, пропуск"
      exit 0
    fi
    # 1) отработать системное задание штатным путём
    log "once: cmd jobscheduler run -f android $JOB"
    cmd jobscheduler run -f android "$JOB" 2>&1 | while read -r l; do log "  $l"; done
    sleep 5
    lt2=$(last_trim)
    if [ -n "$lt2" ] && [ "$lt2" != "$lt" ]; then
      log "once: задание отработало, last-fstrim=$lt2 job=[$(job_state)]"
      exit 0
    fi
    # 2) запасной путь — прямой fstrim
    log "once: задание не сдвинуло last-fstrim, запускаю sm fstrim"
    sm fstrim 2>&1 | while read -r l; do log "  $l"; done
    log "once: готово, last-fstrim=$(last_trim) job=[$(job_state)]"
    exit 0
    ;;
  *)
    echo "usage: $0 once|abort|cancel|status" >&2
    exit 2
    ;;
esac
