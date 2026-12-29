package com.pocketnt.btbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * 前台服务：经典蓝牙 SPP (RFCOMM) <-> 本机 TCP。
 *
 * 监听 127.0.0.1:port（或勾选允许局域网时的 0.0.0.0:port），
 * 把 TCP 客户端 (SecureCRT) 发出的字节原样写到蓝牙串口，反向同理。
 * 自动识别 Telnet 客户端（首个字节为 0xFF）：应答并剥离 IAC 协商，
 * 这样 SecureCRT 用 Telnet 或 Raw 都能连。
 */
public class BridgeService extends Service {

    static final String ACTION_START = "com.pocketnt.btbridge.START";
    static final String ACTION_STOP = "com.pocketnt.btbridge.STOP";
    static final String EXTRA_ADDRESS = "address";
    static final String EXTRA_NAME = "name";
    static final String EXTRA_PORT = "port";
    static final String EXTRA_LAN = "lan";

    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIFICATION_ID = 1;
    /** 标准 SPP (Serial Port Profile) 的 RFCOMM UUID。 */
    private static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private volatile boolean active;
    private volatile BluetoothSocket btSocket;
    private volatile ServerSocket serverSocket;

    private final Object btWriteLock = new Object();
    private final Object clientsLock = new Object();
    private final List<Client> clients = new ArrayList<>();

    private static final class Client {
        final Socket socket;
        final Object writeLock = new Object();
        final TelnetFilter filter = new TelnetFilter();
        volatile boolean telnet;

        Client(Socket socket) {
            this.socket = socket;
        }
    }

    /** 够用的 Telnet 过滤：拒绝选项协商，剥离 IAC 序列，转义 0xFF。 */
    private static final class TelnetFilter {
        private static final int NORMAL = 0, IAC = 1, OPT = 2, SB = 3, SB_IAC = 4;
        private int state = NORMAL;
        private int verb;

        byte[] filter(byte[] buf, int n, OutputStream toClient) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(n);
            for (int i = 0; i < n; i++) {
                int b = buf[i] & 0xFF;
                switch (state) {
                    case NORMAL:
                        if (b == 0xFF) {
                            state = IAC;
                        } else {
                            out.write(b);
                        }
                        break;
                    case IAC:
                        if (b == 0xFF) {
                            out.write(0xFF);
                            state = NORMAL;
                        } else if (b == 0xFA) {          // SB
                            state = SB;
                        } else if (b >= 251 && b <= 254) { // WILL/WONT/DO/DONT
                            verb = b;
                            state = OPT;
                        } else {                          // NOP/GA/... 丢弃
                            state = NORMAL;
                        }
                        break;
                    case OPT:
                        // 251 WILL -> 254 DONT; 253 DO -> 252 WONT; 其余忽略
                        if (verb == 251 || verb == 253) {
                            int reply = (verb == 251) ? 254 : 252;
                            toClient.write(new byte[]{(byte) 0xFF, (byte) reply, (byte) b});
                            toClient.flush();
                        }
                        state = NORMAL;
                        break;
                    case SB:
                        if (b == 0xFF) {
                            state = SB_IAC;
                        }
                        break;
                    case SB_IAC:
                        if (b == 0xF0) {                 // SE
                            state = NORMAL;
                        } else if (b == 0xFF) {
                            state = SB;                  // 子协商里的转义 0xFF
                        } else {
                            state = SB;
                        }
                        break;
                    default:
                        state = NORMAL;
                        break;
                }
            }
            return out.toByteArray();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_STOP;
        if (ACTION_START.equals(action) && intent != null) {
            String address = intent.getStringExtra(EXTRA_ADDRESS);
            String name = intent.getStringExtra(EXTRA_NAME);
            int port = intent.getIntExtra(EXTRA_PORT, 2323);
            boolean lan = intent.getBooleanExtra(EXTRA_LAN, false);
            startForegroundCompat();
            startBridge(address, name != null ? name : address, port, lan);
        } else {
            stopBridge();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopBridge();
        super.onDestroy();
    }

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "蓝牙 SPP 桥", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("蓝牙 SPP 转 TCP 运行中")
                .setContentText("在 SecureCRT 中连接 127.0.0.1 的监听端口")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void startBridge(String address, String name, int port, boolean lan) {
        stopBridge();
        BridgeState st = BridgeState.get();
        st.reset();
        st.running = true;
        st.btName = name == null ? "" : name;
        active = true;

        Thread acceptThread = new Thread(() -> acceptLoop(port, lan), "tcp-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        Thread btThread = new Thread(() -> btLoop(address), "bt-spp");
        btThread.setDaemon(true);
        btThread.start();
    }

    private void acceptLoop(int port, boolean lan) {
        BridgeState st = BridgeState.get();
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            InetAddress bind = InetAddress.getByName(lan ? "0.0.0.0" : "127.0.0.1");
            ss.bind(new InetSocketAddress(bind, port));
            serverSocket = ss;
            st.listenText = (lan ? "0.0.0.0:" : "127.0.0.1:") + port;
            st.log("TCP 监听 " + st.listenText);
            while (active) {
                Socket socket = ss.accept();
                socket.setTcpNoDelay(true);
                Client client = new Client(socket);
                synchronized (clientsLock) {
                    clients.add(client);
                    st.tcpClients = clients.size();
                }
                st.log("TCP 客户端已连接: " + socket.getRemoteSocketAddress());
                Thread t = new Thread(() -> clientLoop(client), "tcp-client");
                t.setDaemon(true);
                t.start();
            }
        } catch (IOException e) {
            if (active) {
                st.lastError = "TCP 监听失败: " + e.getMessage();
                st.log(st.lastError);
                active = false;
                st.running = false;
                closeQuietly(btSocket);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
    }

    private void clientLoop(Client client) {
        BridgeState st = BridgeState.get();
        byte[] buf = new byte[4096];
        try {
            InputStream in = client.socket.getInputStream();
            OutputStream toClient = client.socket.getOutputStream();
            boolean first = true;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (first) {
                    first = false;
                    if ((buf[0] & 0xFF) == 0xFF) {
                        client.telnet = true;
                        st.log("检测到 Telnet 协商，按 Telnet 模式处理");
                    }
                }
                byte[] data;
                if (client.telnet) {
                    data = client.filter.filter(buf, n, toClient);
                } else {
                    data = Arrays.copyOf(buf, n);
                }
                if (data.length > 0) {
                    writeToBt(data);
                }
            }
        } catch (IOException ignored) {
            // 客户端断开或服务停止
        } finally {
            closeQuietly(client.socket);
            synchronized (clientsLock) {
                clients.remove(client);
                st.tcpClients = clients.size();
            }
            st.log("TCP 客户端断开");
        }
    }

    private void writeToBt(byte[] data) {
        BluetoothSocket socket = btSocket;
        if (socket == null) {
            return; // 蓝牙还没连上，丢弃
        }
        try {
            synchronized (btWriteLock) {
                OutputStream os = socket.getOutputStream();
                os.write(data);
                os.flush();
            }
            BridgeState.get().txBytes += data.length;
        } catch (IOException e) {
            BridgeState.get().log("蓝牙发送失败: " + e.getMessage());
        }
    }

    private void btLoop(String address) {
        BridgeState st = BridgeState.get();
        int failures = 0;
        while (active) {
            BluetoothSocket socket = null;
            try {
                BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter == null) {
                    throw new IOException("手机没有蓝牙适配器");
                }
                if (!adapter.isEnabled()) {
                    throw new IOException("蓝牙未开启");
                }
                BluetoothDevice device = adapter.getRemoteDevice(address);
                                BluetoothDevice device = adapter.getRemoteDevice(address);
                // cancelDiscovery() 需要 BLUETOOTH_SCAN 权限；本 App 只申请了 BLUETOOTH_CONNECT，
                // 没有扫描权限时会抛 SecurityException，忽略即可（本 App 自己也从不发起扫描）。
                try {
                    adapter.cancelDiscovery();
                } catch (SecurityException ignored) {
                    // 忽略：没有扫描权限
                }


                socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
                try {
                    socket.connect();
                } catch (IOException first) {
                    closeQuietly(socket);
                    socket = connectChannel1(device);
                }

                btSocket = socket;
                st.btConnected = true;
                st.lastError = "";
                failures = 0;
                st.btName = safeName(device, address);
                st.log("蓝牙 SPP 已连接: " + st.btName + " (" + address + ")");

                InputStream in = socket.getInputStream();
                byte[] buf = new byte[4096];
                int n;
                while (active && (n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        st.rxBytes += n;
                        broadcastToClients(buf, n);
                    }
                }
                if (active) {
                    st.log("蓝牙连接已断开");
                }
            } catch (SecurityException e) {
                st.lastError = "缺少蓝牙权限或连接被系统拒绝";
                if (failures == 0) {
                    st.log(st.lastError);
                }
                failures++;
                sleepQuietly(2000);
            } catch (IOException e) {
                if (active) {
                    st.lastError = "蓝牙连接失败: " + e.getMessage();
                    if (failures % 10 == 0) {
                        st.log(st.lastError + "，2 秒后重试");
                    }
                    failures++;
                }
                sleepQuietly(2000);
            } finally {
                closeQuietly(socket);
                if (btSocket == socket) {
                    btSocket = null;
                }
                st.btConnected = false;
            }
        }
    }

    /** 有些模块用标准 UUID 连不上，退回到通道 1。 */
    private BluetoothSocket connectChannel1(BluetoothDevice device) throws IOException {
        try {
            Method m = device.getClass().getMethod("createRfcommSocket", int.class);
            BluetoothSocket socket = (BluetoothSocket) m.invoke(device, 1);
            socket.connect();
            return socket;
        } catch (Exception e) {
            throw new IOException("SPP 通道 1 也失败: " + e.getMessage());
        }
    }

    private void broadcastToClients(byte[] buf, int n) {
        List<Client> snapshot;
        synchronized (clientsLock) {
            snapshot = new ArrayList<>(clients);
        }
        for (Client client : snapshot) {
            try {
                byte[] data = client.telnet ? escapeForTelnet(buf, n) : Arrays.copyOf(buf, n);
                synchronized (client.writeLock) {
                    OutputStream os = client.socket.getOutputStream();
                    os.write(data);
                    os.flush();
                }
            } catch (IOException e) {
                closeQuietly(client.socket);
            }
        }
    }

    private static byte[] escapeForTelnet(byte[] buf, int n) {
        int extra = 0;
        for (int i = 0; i < n; i++) {
            if (buf[i] == (byte) 0xFF) {
                extra++;
            }
        }
        if (extra == 0) {
            return Arrays.copyOf(buf, n);
        }
        byte[] out = new byte[n + extra];
        int j = 0;
        for (int i = 0; i < n; i++) {
            out[j++] = buf[i];
            if (buf[i] == (byte) 0xFF) {
                out[j++] = (byte) 0xFF;
            }
        }
        return out;
    }

    private String safeName(BluetoothDevice device, String fallback) {
        try {
            String name = device.getName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        } catch (SecurityException ignored) {
            // 没有权限读名字，用地址代替
        }
        return fallback;
    }

    private void stopBridge() {
        boolean wasRunning = active;
        active = false;
        closeQuietly(serverSocket);
        serverSocket = null;
        closeQuietly(btSocket);
        btSocket = null;
        synchronized (clientsLock) {
            for (Client client : clients) {
                closeQuietly(client.socket);
            }
            clients.clear();
        }
        BridgeState st = BridgeState.get();
        st.running = false;
        st.btConnected = false;
        st.tcpClients = 0;
        st.listenText = "";
        if (wasRunning) {
            st.log("桥接已停止");
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // 忽略关闭异常
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
