package com.pocketnt.btbridge;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 10;

    private Spinner deviceSpinner;
    private EditText portEdit;
    private CheckBox lanCheck;
    private Button refreshButton;
    private Button startButton;
    private Button stopButton;
    private TextView statusText;
    private TextView logText;
    private ScrollView logScroll;

    private final List<BluetoothDevice> devices = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        deviceSpinner = findViewById(R.id.spinnerDevice);
        portEdit = findViewById(R.id.editPort);
        lanCheck = findViewById(R.id.checkLan);
        refreshButton = findViewById(R.id.btnRefresh);
        startButton = findViewById(R.id.btnStart);
        stopButton = findViewById(R.id.btnStop);
        statusText = findViewById(R.id.txtStatus);
        logText = findViewById(R.id.txtLog);
        logScroll = findViewById(R.id.scrollLog);

        logText.setTypeface(Typeface.MONOSPACE);

        deviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                // 仅用于展示
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                // 仅用于展示
            }
        });

        refreshButton.setOnClickListener(v -> {
            if (ensureBluetoothPermission()) {
                loadDevices();
            }
        });

        startButton.setOnClickListener(v -> startBridge());
        stopButton.setOnClickListener(v -> {
            Intent intent = new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_STOP);
            startService(intent);
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        requestMissingPermissions();
        if (ensureBluetoothPermission()) {
            loadDevices();
        }
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    private void requestMissingPermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private boolean ensureBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            loadDevices();
        }
    }

    private void loadDevices() {
        devices.clear();
        List<String> labels = new ArrayList<>();

        if (!ensureBluetoothPermission()) {
            labels.add("需要蓝牙权限，请先授权");
        } else {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null) {
                labels.add("此手机没有蓝牙适配器");
            } else {
                if (!adapter.isEnabled()) {
                    labels.add("请先在系统设置中打开蓝牙");
                }
                try {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded != null) {
                        for (BluetoothDevice d : bonded) {
                            String name;
                            try {
                                name = d.getName();
                            } catch (SecurityException e) {
                                name = null;
                            }
                            if (name == null || name.isEmpty()) {
                                name = "(未命名)";
                            }
                            devices.add(d);
                            labels.add(name + "  " + d.getAddress());
                        }
                    }
                } catch (SecurityException e) {
                    labels.add("读取已配对设备被拒绝，请检查蓝牙权限");
                }
                if (devices.isEmpty() && labels.isEmpty()) {
                    labels.add("没有已配对设备，请先在系统蓝牙里配对 console 线");
                }
            }
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        deviceSpinner.setAdapter(adapter);
    }

    private void startBridge() {
        if (!ensureBluetoothPermission()) {
            requestMissingPermissions();
            return;
        }
        int pos = deviceSpinner.getSelectedItemPosition();
        if (pos < 0 || pos >= devices.size()) {
            toast("请先在系统蓝牙中配对，并选择一个设备");
            return;
        }
        int port;
        try {
            port = Integer.parseInt(portEdit.getText().toString().trim());
        } catch (NumberFormatException e) {
            port = -1;
        }
        if (port < 1024 || port > 65535) {
            toast("端口需在 1024–65535 之间");
            return;
        }
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            toast("请先打开系统蓝牙");
            return;
        }
        BluetoothDevice device = devices.get(pos);
        String name;
        try {
            name = device.getName();
        } catch (SecurityException e) {
            name = null;
        }
        if (name == null || name.isEmpty()) {
            name = device.getAddress();
        }

        Intent intent = new Intent(this, BridgeService.class)
                .setAction(BridgeService.ACTION_START)
                .putExtra(BridgeService.EXTRA_ADDRESS, device.getAddress())
                .putExtra(BridgeService.EXTRA_NAME, name)
                .putExtra(BridgeService.EXTRA_PORT, port)
                .putExtra(BridgeService.EXTRA_LAN, lanCheck.isChecked());
        startForegroundService(intent);
        toast("已启动桥接");
    }

    private void updateStatus() {
        BridgeState st = BridgeState.get();
        StringBuilder sb = new StringBuilder();
        sb.append("桥接状态：").append(st.running ? "运行中" : "未运行");
        if (st.running) {
            sb.append('\n').append("TCP 监听：")
                    .append(st.listenText.isEmpty() ? "启动中…" : st.listenText);
            sb.append('\n').append("蓝牙 SPP：")
                    .append(st.btConnected ? "已连接 " + st.btName : "未连接");
            sb.append('\n').append("客户端：").append(st.tcpClients)
                    .append("    RX ").append(st.rxBytes).append(" B")
                    .append(" / TX ").append(st.txBytes).append(" B");
        }
        if (!st.lastError.isEmpty()) {
            sb.append('\n').append("提示：").append(st.lastError);
        }
        statusText.setText(sb.toString());

        String log = st.getLog();
        if (!log.contentEquals(logText.getText())) {
            logText.setText(log);
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}
