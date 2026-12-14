#!/bin/bash
set -euo pipefail
HU="${HU_ADDR:-192.168.1.20:5555}"

adb connect "$HU" >/dev/null 2>&1 || true
adb -s "$HU" shell "su -mm -c '
setprop ctl.stop jmcs
sleep 2
/system/xbin/busybox umount /system/bin/jmcs 2>/dev/null || true
/system/xbin/busybox mount --bind /data/local/tmp/jmcs_p2_wrapper.sh /system/bin/jmcs
setprop ctl.start jmcs
sleep 3
echo svc=\$(getprop init.svc.jmcs)
ps | /system/xbin/busybox grep jmcs
'"
