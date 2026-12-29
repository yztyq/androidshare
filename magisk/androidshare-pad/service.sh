#!/system/bin/sh
# 特权应用的运行时权限是空的（没走 install -g），开机后补一遍。
# priv-app 只解决 signature|privileged 那批；CALL_PHONE / SEND_SMS 这类
# 运行时权限还是得逐条 grant，否则第一次拨号就 SecurityException。

PKG=com.androidshare

until [ "$(getprop sys.boot_completed)" = "1" ]; do
    sleep 1
done
sleep 5

for p in CALL_PHONE SEND_SMS RECEIVE_SMS READ_SMS READ_PHONE_STATE READ_PHONE_NUMBERS \
         READ_CALL_LOG ANSWER_PHONE_CALLS POST_NOTIFICATIONS \
         ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION NEARBY_WIFI_DEVICES \
         BLUETOOTH_CONNECT BLUETOOTH_SCAN BLUETOOTH_ADVERTISE RECORD_AUDIO; do
    pm grant $PKG android.permission.$p 2>/dev/null
done

# 设备重启后账号可能被系统置为未启用；App 启动时会自己 enable 一次，
# 这里不重复调 Telecom，避免开机阶段和 TelecomService 抢初始化。
