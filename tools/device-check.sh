#!/usr/bin/env bash
# device-check.sh — 判断一台 Android 设备属于 AndroidShare 哪一档
#
# 用法:
#   ./device-check.sh                 # 用当前唯一的 adb 设备
#   ./device-check.sh <serial>        # 指定设备
#   ./device-check.sh --role tablet   # 按平板侧标准判定
#   ./device-check.sh --role phone    # 按手机侧标准判定
#
# 只读，不改设备。可以放心跑。

set -u

SERIAL=""
ROLE="tablet"
while [ $# -gt 0 ]; do
    case "$1" in
        --role) ROLE="$2"; shift 2 ;;
        -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
        *) SERIAL="$1"; shift ;;
    esac
done

if ! command -v adb >/dev/null 2>&1; then
    echo "错误: 找不到 adb，请先安装 platform-tools 并加入 PATH" >&2
    exit 1
fi

if [ -n "$SERIAL" ]; then
    ADB="adb -s $SERIAL"
else
    ADB="adb"
fi

if ! $ADB get-state >/dev/null 2>&1; then
    echo "错误: 设备未连接或未授权（adb devices 看一下）" >&2
    exit 1
fi

sh_() { $ADB shell "$@" 2>/dev/null; }

hr() { printf '%s\n' "------------------------------------------------------------"; }

echo
echo "安卓互联 AndroidShare 设备自查   角色=$ROLE"
hr

# ── 基本信息 ──
MODEL=$(sh_ getprop ro.product.model | tr -d '\r')
DEVICE=$(sh_ getprop ro.product.device | tr -d '\r')
SDK=$(sh_ getprop ro.build.version.sdk | tr -d '\r')
SOC=$(sh_ getprop ro.soc.model | tr -d '\r')
[ -z "$SOC" ] && SOC=$(sh_ getprop ro.board.platform | tr -d '\r')
echo "型号      : $MODEL"
echo "代号      : $DEVICE"
echo "SoC       : $SOC"
echo "SDK       : $SDK"
hr

# ── 基带 ──
PHONE_COUNT=$(sh_ dumpsys telephony.registry | grep -oE 'mPhoneCount=[0-9]+' | head -1 | cut -d= -f2)
[ -z "$PHONE_COUNT" ] && PHONE_COUNT=0

SIM_STATE=$(sh_ dumpsys telephony.registry | grep -oE 'mSimState=[A-Z_]+' | head -1 | cut -d= -f2)
GSM_SIM=$(sh_ getprop gsm.sim.state | tr -d '\r')

echo "mPhoneCount : $PHONE_COUNT"
echo "mSimState   : ${SIM_STATE:-未知}"
echo "gsm.sim.state: ${GSM_SIM:-空}"

if [ "$PHONE_COUNT" = "0" ] && [ -z "$GSM_SIM" ]; then
    HAS_MODEM="no"
    echo "→ 判定: 无物理基带"
else
    HAS_MODEM="yes"
    echo "→ 判定: 有基带（需屏蔽或评估代理方案）"
fi
hr

# ── radio HAL 形态 ──
MANIFEST=""
for p in /vendor/etc/vintf/manifest.xml /vendor/etc/vintf/manifest/*.xml; do
    if sh_ "test -f $p" ; then
        MANIFEST="$MANIFEST $p"
    fi
done

AIDL_HIT=0
HIDL_HIT=0
if [ -n "$MANIFEST" ]; then
    AIDL_HIT=$(sh_ "grep -h 'format=\"aidl\"' $MANIFEST 2>/dev/null | wc -l" | tr -d ' \r')
    HIDL_HIT=$(sh_ "grep -h 'android.hardware.radio@1' $MANIFEST 2>/dev/null | wc -l" | tr -d ' \r')
fi
case "$AIDL_HIT" in ''|*[!0-9]*) AIDL_HIT=0 ;; esac
case "$HIDL_HIT" in ''|*[!0-9]*) HIDL_HIT=0 ;; esac

HAL_BINS=$(sh_ "ls /vendor/bin/hw/ 2>/dev/null | grep -i radio" | tr -d '\r' | tr '\n' ' ')
echo "radio HAL 服务: ${HAL_BINS:-未发现}"

if [ "$AIDL_HIT" -gt 0 ]; then
    HAL_FORM="aidl"
    echo "→ 判定: AIDL（工作量大，+4 周）"
elif [ "$HIDL_HIT" -gt 0 ]; then
    HAL_FORM="hidl"
    echo "→ 判定: HIDL（可直接移植 template-hidl）"
else
    HAL_FORM="unknown"
    echo "→ 判定: 未识别，需手工确认"
fi
hr

# ── /dev/net/tun ──
if sh_ "test -c /dev/net/tun"; then
    HAS_TUN="yes"
    echo "/dev/net/tun : 存在 → 可做 L2 数据共享"
else
    HAS_TUN="no"
    echo "/dev/net/tun : 不存在 → 只能做 L1 短信"
fi
hr

# ── root ──
if sh_ "su -c 'id' 2>/dev/null | grep -q uid=0"; then
    HAS_ROOT="yes"
    echo "root        : 可用"
else
    HAS_ROOT="no"
    echo "root        : 不可用"
fi

# ── priv-app 能力（侧面判断）──
if sh_ "test -d /system/priv-app"; then
    echo "priv-app    : 目录存在（可装特权应用）"
fi
hr

# ── 正在跑的 radio 服务（P-1 要处理的清单）──
echo "当前 radio 相关进程:"
sh_ "ps -A | grep -iE 'radio|rild|modem' | awk '{print \"  \"\$9}'" | head -15
echo
echo "相关 init 入口:"
sh_ "ls /vendor/etc/init/ 2>/dev/null | grep -iE 'radio|ril'" | sed 's/^/  /'
hr

# ── 结论 ──
echo "结论"
echo
if [ "$ROLE" = "tablet" ]; then
    if [ "$HAS_ROOT" = "no" ]; then
        echo "  档位: D —— 不可行"
        echo "  原因: 不能 root，无法写 radio HAL 与 SELinux"
    elif [ "$HAS_MODEM" = "no" ] && [ "$HAL_FORM" = "hidl" ]; then
        echo "  档位: A —— 理想目标"
        echo "  L1 工期: 2–3 周"
    elif [ "$HAS_MODEM" = "no" ] && [ "$HAL_FORM" = "aidl" ]; then
        echo "  档位: B —— 可行但重"
        echo "  L1 工期: 6–8 周（需先写 AIDL 版 HAL）"
    elif [ "$HAS_MODEM" = "yes" ]; then
        echo "  档位: C —— 需先屏蔽原厂 radio"
        echo "  L1 工期: 4–6 周"
    else
        echo "  档位: 待定 —— HAL 形态未识别"
        echo "  建议: 手工检查 /vendor/etc/vintf/manifest.xml"
    fi
    [ "$HAS_TUN" = "no" ] && echo "  注意: 无 /dev/net/tun，L2 数据共享不可做"
else
    case "$SDK" in ''|*[!0-9]*) SDK_NUM=0 ;; *) SDK_NUM=$SDK ;; esac
    if [ "$SDK_NUM" -lt 26 ]; then
        echo "  档位: C —— 不可行（Android < 8）"
    elif [ "$HAS_ROOT" = "yes" ]; then
        echo "  档位: A —— 完整宿主（L1/L2/L3）"
    else
        echo "  档位: B —— 仅 L1 短信（无 APDU 转发、无数据）"
    fi
fi
echo
hr
echo "下一步: 若档位为 A/C，先做 P-1 空壳试验（docs/04-roadmap.md）"
