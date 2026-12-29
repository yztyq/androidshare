package com.androidshare.vircomm;

import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayDeque;

/**
 * vircomm 进程内的 TCP 桥。
 *
 * 帧格式：4 字节大端长度 + payload。这样和上层 DmtpFrame 的内部布局解耦，
 * 手机端拿到的是「一次 send 的原始字节」。
 *
 * 本进程监听 127.0.0.1:PORT，由平板上的 com.androidshare 主动连进来；
 * 未连上时 send 的数据先入队，最多保留 256 帧，避免握手帧丢失。
 */
public final class TcpBridge {

    private static final String TAG = "AndroidShareVircomm";

    public interface Listener {
        void onBytes(byte[] data);
    }

    private final int port;
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();

    private volatile Listener listener;
    private volatile Socket socket;
    private volatile DataOutputStream out;

    public TcpBridge(int port) {
        this.port = port;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void start() {
        Thread t = new Thread(this::acceptLoop, "as-vircomm-accept");
        t.setDaemon(true);
        t.start();
    }

    public int pendingCount() {
        synchronized (this) {
            return pending.size();
        }
    }

    private void acceptLoop() {
        while (true) {
            // 绑通配地址而不是 127.0.0.1：手机在热点网段那一头，
            // 环回地址它连不进来。端口没有特权要求，system uid 可以直接绑。
            try (ServerSocket ss = new ServerSocket(port, 4, null)) {
                Log.i(TAG, "listening 0.0.0.0:" + port);
                //noinspection InfiniteLoopStatement
                while (true) {
                    Socket s = ss.accept();
                    attach(s);
                }
            } catch (Throwable t) {
                Log.e(TAG, "accept loop error: " + t);
                sleepQuiet();
            }
        }
    }

    private void attach(Socket s) {
        try {
            s.setTcpNoDelay(true);
        } catch (Throwable ignored) {
            // 尽力而为
        }
        synchronized (this) {
            closeQuiet(socket);
            socket = s;
            try {
                out = new DataOutputStream(s.getOutputStream());
            } catch (IOException e) {
                Log.e(TAG, "getOutputStream failed", e);
                out = null;
            }
            flushPendingLocked();
        }
        Log.i(TAG, "peer attached from " + s.getRemoteSocketAddress());
        Thread r = new Thread(() -> readLoop(s), "as-vircomm-read");
        r.setDaemon(true);
        r.start();
    }

    private void readLoop(Socket s) {
        try (DataInputStream in = new DataInputStream(s.getInputStream())) {
            while (true) {
                int len = in.readInt();
                if (len <= 0 || len > 4 * 1024 * 1024) {
                    Log.w(TAG, "bad frame length " + len + ", dropping peer");
                    return;
                }
                byte[] buf = new byte[len];
                in.readFully(buf);
                Listener l = listener;
                if (l != null) {
                    l.onBytes(buf);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "read loop ended: " + t);
        } finally {
            synchronized (this) {
                if (socket == s) {
                    closeQuiet(socket);
                    socket = null;
                    out = null;
                }
            }
        }
    }

    public void write(byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        synchronized (this) {
            if (out == null) {
                if (pending.size() >= 256) {
                    pending.pollFirst();
                }
                pending.addLast(data.clone());
                return;
            }
            try {
                out.writeInt(data.length);
                out.write(data);
                out.flush();
            } catch (IOException e) {
                Log.w(TAG, "write failed, buffering: " + e);
                closeQuiet(socket);
                socket = null;
                out = null;
                if (pending.size() >= 256) {
                    pending.pollFirst();
                }
                pending.addLast(data.clone());
            }
        }
    }

    private void flushPendingLocked() {
        while (!pending.isEmpty() && out != null) {
            byte[] d = pending.pollFirst();
            try {
                out.writeInt(d.length);
                out.write(d);
                out.flush();
            } catch (IOException e) {
                pending.addFirst(d);
                break;
            }
        }
    }

    private static void closeQuiet(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
    }

    private static void sleepQuiet() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
