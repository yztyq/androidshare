package com.androidshare.vircomm;

import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 在 com.oplus.subsys（system uid）进程里注入一个假的 IVirtualCommTransport，
 * 交给 OPPO vircomm 业务层，让平板以为对面是一台真 ColorOS 手机。
 *
 * 关键事实：
 *  - 平板上 VirtualCommService.apk 没有独立进程，它被 com.oplus.subsys 当插件加载
 *    （/proc/<subsys>/maps 里能看到该 apk），IVirtualComm binder 也由该进程注册。
 *  - 插件类走的是私有 DexClassLoader，app ClassLoader 里找不到，所以不靠 findClass：
 *    直接 ServiceManager.getService("IVirtualComm") 拿到本进程内那个 Binder 对象，
 *    再反射它的宿主字段，得到 VirtualCommService 实例与它真正的 ClassLoader。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "AndroidShareVircomm";
    private static final String PKG = "com.oplus.subsys";
    private static final String PLUGIN_PREFIX = "com.oplus.virtualcomm2.";
    private static final String SVC_CLS = "com.oplus.virtualcomm2.VirtualCommService";
    private static final String TRANSPORT_IF =
            "com.oplus.virtualcomm2.common.IVirtualCommTransport";
    private static final String BINDER_NAME = "IVirtualComm";
    private static final int PORT = 7302;
    /** 我们伪造的那台"手机"在 vircomm 里的协议设备 ID，必须与 transport 上报的一致。 */
    private static final String PEER_ID = "androidshare-pad";

    private final Binder binder = new Binder();

    /** 实验开关：由本端 send 出去的业务帧，按"对端应答"变形后回灌给我方 receiver。 */
    private static final boolean PEER_SIM = true;

    private Handler simHandler;

    /** 本端（充当"手机"）自己的通道 serial 计数器，避免与 commcenterd 本地 serial 撞车。 */
    private static final java.util.concurrent.atomic.AtomicInteger PEER_SERIAL =
            new java.util.concurrent.atomic.AtomicInteger(1000);

    private TcpBridge bridge;
    private volatile Object receiver;
    private volatile boolean injecting;
    private volatile boolean injected;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        String pkg = lp.packageName != null ? lp.packageName : lp.processName;
        if (!PKG.equals(pkg)) {
            return;
        }
        // 应急开关：设备上有 /data/local/tmp/as_off 时完全不注入，
        // 用于让平板回到"只有真实设备 transport"的干净状态（对拍真 OPPO 设备行为）。
        if (new java.io.File("/data/local/tmp/as_off").exists()) {
            Log.i(TAG, "as_off present, hook skipped");
            return;
        }
        try {
            bridge = new TcpBridge(PORT);
            bridge.setListener(this::deliverToReceiver);
            bridge.start();
            simHandler = new Handler(Looper.getMainLooper());

            // 记录插件类第一次被加载的 ClassLoader，作为后续找接口类的兜底
            try {
                XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                        String.class, boolean.class, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam p) {
                                String n = (String) p.args[0];
                                if (n != null && n.startsWith(PLUGIN_PREFIX)) {
                                    Log.i(TAG, "plugin class loaded: " + n);
                                }
                            }
                        });
            } catch (Throwable t) {
                Log.w(TAG, "loadClass hook failed: " + t);
            }

            scheduleAttach(4000);
            XposedBridge.log("bootstrapped in " + pkg);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void scheduleAttach(long delayMs) {
        if (injecting || injected) {
            return;
        }
        injecting = true;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            injecting = false;
            tryAttach();
        }, delayMs);
    }

    private void tryAttach() {
        if (injected) {
            return;
        }
        try {
            Object b = binderOf(BINDER_NAME);
            if (b == null) {
                Log.i(TAG, "no " + BINDER_NAME + " binder yet, retry");
                scheduleAttach(1500);
                return;
            }
            Object svc = hostOf(b);
            if (svc == null) {
                Log.i(TAG, "binder has no host service: " + b.getClass().getName());
                scheduleAttach(1500);
                return;
            }
            ClassLoader cl = svc.getClass().getClassLoader();
            Class<?> iface = XposedHelpers.findClass(TRANSPORT_IF, cl);
            Object fake = Proxy.newProxyInstance(cl, new Class<?>[]{iface},
                    new TransportHandler());

            // 先让业务层"发现"一台手机，否则 onTransportConnected 匹配不到设备、
            // DistributedCommDev.onChannelConnectd 永远不会被调用。
            fakeDiscoverDevice(svc, cl);

            XposedHelpers.callMethod(svc, "onTransportConnected", fake);
            injected = true;
            Log.i(TAG, "onTransportConnected(fake) ok, service=" + svc);
            dumpState(svc);
        } catch (Throwable t) {
            Log.e(TAG, "attach failed", t);
            scheduleAttach(2500);
        }
    }

    private Object binderOf(String name) {
        Class<?> sm = XposedHelpers.findClass("android.os.ServiceManager", null);
        return XposedHelpers.callStaticMethod(sm, "getService", name);
    }

    /** 从本地 Binder 对象反查它持有的 VirtualCommService 实例。 */
    private Object hostOf(Object b) {
        for (Class<?> c = b.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                String tn = f.getType().getName();
                if (!tn.startsWith(PLUGIN_PREFIX)) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(b);
                    if (v != null && SVC_CLS.equals(v.getClass().getName())) {
                        Log.i(TAG, "host found via field " + c.getSimpleName() + "." + f.getName());
                        return v;
                    }
                } catch (Throwable ignored) {
                    // 下一个字段
                }
            }
        }
        return null;
    }

    /**
     * 往业务层的设备发现结果里塞一台"手机"。
     *
     * OPPO 自己的 LSP 之外没有别的入口：DcDeviceDiscovery 收到设备列表后
     * (lambda$updateONetDeviceList$2) 才会 new DistributedCommDev 并 put 进
     * DcDeviceManager.mDiscoveryDevs，那时 onTransportConnected 才找得到设备。
     * 这里把同一段逻辑复用一次，参数是我们自造的 DisplayDeviceWrapper。
     */
    private boolean fakeDiscoverDevice(Object svc, ClassLoader cl) {
        try {
            Object discovery = XposedHelpers.getObjectField(svc, "mDeviceDiscovery");
            if (discovery == null) {
                Log.w(TAG, "mDeviceDiscovery=null, skip fake discovery");
                return false;
            }

            Class<?> typeCls = XposedHelpers.findClass(
                    "com.oplus.pantaconnect.sdk.DeviceType", cl);
            Object phone = XposedHelpers.getStaticObjectField(typeCls, "PHONE");

            Class<?> deviceCls = XposedHelpers.findClass(
                    "com.oplus.pantaconnect.sdk.connectionservice.connection.DisplayDevice", cl);
            Object device = XposedHelpers.newInstance(deviceCls, PEER_ID, phone);

            // 入参是 List<DisplayDevice>，不是 List<DisplayDeviceWrapper>：
            // 该 lambda 内部先 stream().map(x -> (DisplayDevice) x) 再包 wrapper。
            List<Object> devices = new java.util.ArrayList<>();
            devices.add(device);

            Method m = discovery.getClass().getDeclaredMethod(
                    "lambda$updateONetDeviceList$2", List.class);
            m.setAccessible(true);
            m.invoke(discovery, devices);

            Log.i(TAG, "fake device injected: " + PEER_ID);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "fakeDiscoverDevice failed", t);
            return false;
        }
    }

    private void dumpState(Object svc) {
        try {
            Object list = XposedHelpers.getObjectField(svc, "mConnectionTransports");
            Log.i(TAG, "mConnectionTransports.size="
                    + (list instanceof List ? ((List<?>) list).size() : "n/a"));

            Object dm = XposedHelpers.getObjectField(svc, "mDcDeviceManager");
            if (dm == null) {
                Log.i(TAG, "mDcDeviceManager=null");
                return;
            }
            Object transports = XposedHelpers.getObjectField(dm, "mTransports");
            Log.i(TAG, "dm.mTransports.size="
                    + (transports instanceof List ? ((List<?>) transports).size() : "n/a"));

            Object devs = XposedHelpers.getObjectField(dm, "mDiscoveryDevs");
            Log.i(TAG, "dm.mDiscoveryDevs.size="
                    + (devs instanceof Map ? ((Map<?, ?>) devs).size() : "n/a"));

            Object peer = XposedHelpers.getObjectField(dm, "mDefaultPeerDev");
            Log.i(TAG, "dm.mDefaultPeerDev=" + peer);
        } catch (Throwable t) {
            Log.w(TAG, "dumpState failed: " + t);
        }
    }

    private void deliverToReceiver(byte[] data) {
        Object r = receiver;
        if (r == null) {
            Log.w(TAG, "rx " + data.length + "B but no receiver yet, dropped");
            return;
        }
        Log.i(TAG, "rx " + data.length + "B firstByte=0x"
                + Integer.toHexString(data[0] & 0xFF));
        try {
            // ITransportReceiver 的真实签名是 onReceive(long connId, byte[] data, int type)
            Method m3 = findDeclared(r.getClass(), "onReceive",
                    long.class, byte[].class, int.class);
            if (m3 != null) {
                m3.setAccessible(true);
                m3.invoke(r, 0L, data, 0);
                Log.i(TAG, "delivered via onReceive(J[BI):type=0");
                return;
            }
            Method m = findDeclared(r.getClass(), "onReceive", byte[].class);
            if (m == null) {
                Log.e(TAG, "receiver has no usable onReceive: " + r.getClass());
                return;
            }
            m.setAccessible(true);
            m.invoke(r, (Object) data);
            Log.i(TAG, "delivered via onReceive(byte[])");
        } catch (Throwable t) {
            Log.e(TAG, "deliver failed", t);
        }
    }

    private static Method findDeclared(Class<?> c, String name, Class<?>... types) {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, types);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /** 只播报一次对端状态（SIM 状态 / comm 可用）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean ANNOUNCED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 组装一帧"对端发来"的 DMTP 帧。indication 用 msgType=2、reply=0。 */
    private static byte[] buildFrame(int businessId, int msgId, byte[] payload) {
        int n = payload == null ? 0 : payload.length;
        byte[] f = new byte[12 + n];
        f[0] = 0x55;
        f[1] = (byte) (n & 0xff);
        f[2] = (byte) ((n >> 8) & 0xff);
        f[3] = 1;                       // topicId = 1
        f[4] = (byte) businessId;
        f[5] = 2;                       // msgType = 2 (请求/通知)
        f[6] = 0;
        f[7] = 0;
        int s = PEER_SERIAL.incrementAndGet() & 0x7fff;
        f[8] = (byte) (s & 0xff);
        f[9] = (byte) ((s >> 8) & 0xff);
        f[10] = (byte) (msgId & 0xff);
        f[11] = (byte) ((msgId >> 8) & 0xff);
        if (n > 0) {
            System.arraycopy(payload, 0, f, 12, n);
        }
        return f;
    }

    /**
     * 播报"对端 comm 可用"。平板 RadioSimManager 里 isCommAavalible 为 0 时
     * 根本不会向对端要 SIM 状态（直接自己造一个 absent 回 RIL），所以必须先把它顶起来。
     */
    private void announcePeerState() {
        if (!ANNOUNCED.compareAndSet(false, true)) {
            return;
        }
        Handler h = simHandler;
        if (h == null) {
            return;
        }
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 14000 = RADIO_IMS_COMM_AVAILABLE_CHANGED，载荷 {1:true}
                byte[] available = new byte[]{0x08, 0x01};
                deliverToReceiver(buildFrame(2, 14000, available));
                deliverToReceiver(buildFrame(3, 14000, available));
                Log.i(TAG, "announced peer comm available");
            }
        }, 3000);
    }

    /**
     * 传输层 ACK：commcenterd 每发一帧都要等对端回 topicId=170/businessId=1/msgType=5 的确认帧，
     * 否则 DmtpQueue 会 send timeout 并丢弃。载荷是 (peerSerial, msgId) 的 4 字节组。
     */
    private void simPeerAck(byte[] d) {
        if (!PEER_SIM || d.length < 12) {
            return;
        }
        if ((d[0] & 0xFF) != 0x55) {
            return;
        }
        if ((d[5] & 0xFF) != 2) { // 只对"请求"回 ACK
            return;
        }
        Handler h = simHandler;
        if (h == null) {
            return;
        }
        int serial = (d[8] & 0xFF) | ((d[9] & 0xFF) << 8);
        int msgId = (d[10] & 0xFF) | ((d[11] & 0xFF) << 8);
        final byte[] ack = new byte[16];
        ack[0] = 0x55;
        ack[1] = 4;                       // dataSize = 4
        ack[2] = 0;
        ack[3] = (byte) 0xAA;             // topicId = 170
        ack[4] = 1;                       // businessId = 1
        ack[5] = 5;                       // msgType = 5 (ACK)
        ack[6] = 0;
        ack[7] = 0;
        int mySerial = PEER_SERIAL.incrementAndGet() & 0x7fff;
        ack[8] = (byte) (mySerial & 0xff);
        ack[9] = (byte) ((mySerial >> 8) & 0xff);
        ack[10] = 0;
        ack[11] = 0;
        ack[12] = (byte) (serial & 0xff);
        ack[13] = (byte) ((serial >> 8) & 0xff);
        ack[14] = (byte) (msgId & 0xff);
        ack[15] = (byte) ((msgId >> 8) & 0xff);
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                deliverToReceiver(ack);
            }
        }, 5);
    }

    /**
     * 构造 IccCardStatusResponse（对应 RADIO_SIM_STATUS_RESPONSE = 3003）。
     * 结构从平板"comm 不可用"时自己造的那份响应反推：
     *   field1 = 2
     *   field2 = serial（取自请求）
     *   field4 = CardStatus{...}，其中首个 0x08 就是 cardState：0=ABSENT，这里改成 1=PRESENT
     */
    private static byte[] iccCardStatusResponse(byte[] req) {
        int serial = 0;
        int i = 12;
        while (i + 1 < req.length) {
            int tag = req[i] & 0xFF;
            if (tag == 0x10) { // field2 = serial
                i++;
                int val = 0;
                int shift = 0;
                while (i < req.length) {
                    int b = req[i] & 0xFF;
                    val |= (b & 0x7f) << shift;
                    i++;
                    if ((b & 0x80) == 0) {
                        break;
                    }
                    shift += 7;
                }
                serial = val;
                break;
            }
            i++;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(64);
        out.write(0x08);
        out.write(0x02);
        out.write(0x10);
        int v = serial;
        do {
            int b = v & 0x7f;
            v >>>= 7;
            if (v != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (v != 0);
        out.write(0x22); // field4
        out.write(0x2D); // len 45
        byte[] st = new byte[]{
                0x10, 0x25, 0x08, 0x01, 0x10, 0x00,
                0x18, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x01,
                0x20, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x01,
                0x28, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x01,
                0x10, 0x01, 0x1A, 0x00, 0x22, 0x00
        };
        out.write(st, 0, st.length);
        return out.toByteArray();
    }

    /**
     * 仿真对端：把本端发出去的 DmtpFrame 变形为"应答"再回灌给 receiver，
     * 用来探明 msgType / reply 语义（本机未接入真手机时驱动 commcenterd 的状态机）。
     * 帧头布局：0x55 | dataSize(2,LE) | topicId | businessId | msgType | reply(2,LE) | serialNumb(2,LE) | msgId(2,LE)
     * 所以 reply 落在 offset 6..7。
     */
    private void simPeerReply(byte[] d) {
        if (!PEER_SIM || d.length < 12) {
            return;
        }
        if ((d[0] & 0xFF) != 0x55) {
            return;
        }
        if ((d[5] & 0xFF) != 2) {
            return; // 只对 msgType=2（请求）做应答
        }
        byte[] rsp = d.clone();
        rsp[5] = 3;   // msgType: 请求(2) -> 应答(3)
        // mReply 指向被应答的请求 serial
        rsp[6] = d[8];
        rsp[7] = d[9];
        // mSerialNumb 换成"对端自己的"递增 serial，不能用请求的，否则会被当成回声丢掉
        int mySerial = PEER_SERIAL.incrementAndGet() & 0x7fff;
        rsp[8] = (byte) (mySerial & 0xff);
        rsp[9] = (byte) ((mySerial >> 8) & 0xff);
        // mMsgId: DmtpRILMsgId 里请求/应答成对，应答恒为 请求+1（3002->3003, 3004->3005, 0->1 ...）
        int reqMsgId = (d[10] & 0xFF) | ((d[11] & 0xFF) << 8);
        int rspMsgId = (reqMsgId + 1) & 0xffff;
        rsp[10] = (byte) (rspMsgId & 0xff);
        rsp[11] = (byte) ((rspMsgId >> 8) & 0xff);
        // 3002 = RADIO_SIM_STATUS_REQUEST：回 3003，载荷必须是 IccCardStatusResponse
        // （直接 echo 请求载荷会被 commcenterd 判成空响应 → 平板只拿到 "timeout"）
        if (reqMsgId == 3002) {
            byte[] body = iccCardStatusResponse(d);
            byte[] f = new byte[12 + body.length];
            System.arraycopy(rsp, 0, f, 0, 12);
            f[1] = (byte) (body.length & 0xff);
            f[2] = (byte) ((body.length >> 8) & 0xff);
            System.arraycopy(body, 0, f, 12, body.length);
            rsp = f;
        }
        Handler h = simHandler;
        if (h == null) {
            return;
        }
        Log.i(TAG, "sim-peer reply " + hex(rsp));
        final byte[] outgoing = rsp;
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                deliverToReceiver(outgoing);
            }
        }, 10);
        announcePeerState();
    }

    private final class TransportHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "send":
                    if (args != null && args.length > 0 && args[0] instanceof byte[]) {
                        byte[] d = (byte[]) args[0];
                        if (d.length > 0) {
                            Log.i(TAG, "tx " + d.length + "B " + hex(d)
                                    + " pending=" + bridge.pendingCount());
                            bridge.write(d);
                            simPeerAck(d);
                            simPeerReply(d);
                        }
                    }
                    return null;
                case "onReceive":
                    return null;
                case "setReceiver":
                    receiver = args != null && args.length > 0 ? args[0] : null;
                    Log.i(TAG, "receiver set: " + receiver);
                    return null;
                case "getReceiver":
                    return receiver;
                case "hasConnection":
                case "isNormal":
                    return true;
                case "getTransportType":
                    return 4;
                case "getScore":
                    return 80;
                case "getDelay":
                    return 10;
                case "getPeerDeviceId":
                    return PEER_ID;
                case "getAddress":
                    return "127.0.0.1";
                case "getAccessoryId":
                    return 0L;
                case "getLastDisconnectReason":
                    return 0;
                case "asBinder":
                    return binder;
                case "toString":
                    return "AndroidShareTransport";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args != null && args.length > 0 ? args[0] : null);
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(d.length, 64);
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02x", d[i] & 0xFF));
        }
        if (d.length > n) {
            sb.append("...");
        }
        return sb.toString();
    }

    private static Object defaultValue(Class<?> type) {        if (type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }
}
