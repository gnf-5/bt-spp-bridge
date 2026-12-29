package com.pocketnt.btbridge;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 服务和界面共享的运行状态（同一进程，静态单例即可）。 */
final class BridgeState {

    private static final BridgeState INSTANCE = new BridgeState();

    static BridgeState get() {
        return INSTANCE;
    }

    volatile boolean running;
    volatile String listenText = "";
    volatile boolean btConnected;
    volatile String btName = "";
    volatile int tcpClients;
    volatile long txBytes;
    volatile long rxBytes;
    volatile String lastError = "";

    private final Object logLock = new Object();
    private final StringBuilder log = new StringBuilder();

    private BridgeState() {
    }

    void reset() {
        running = false;
        listenText = "";
        btConnected = false;
        btName = "";
        tcpClients = 0;
        txBytes = 0;
        rxBytes = 0;
        lastError = "";
        synchronized (logLock) {
            log.setLength(0);
        }
    }

    void log(String line) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (logLock) {
            log.append(ts).append(' ').append(line).append('\n');
            if (log.length() > 8000) {
                log.delete(0, log.length() - 6000);
            }
        }
    }

    String getLog() {
        synchronized (logLock) {
            return log.toString();
        }
    }
}
