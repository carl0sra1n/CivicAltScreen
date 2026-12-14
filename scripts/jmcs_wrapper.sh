#!/system/bin/sh
export LD_PRELOAD=/data/local/tmp/libcp_p2.so
exec /data/local/tmp/jmcs.real >/data/local/tmp/jmcs_p2.log 2>&1
