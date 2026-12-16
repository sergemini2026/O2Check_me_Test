package com.local.o2test;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

@SuppressLint("MissingPermission")
public class O2BleManager {

    public interface BleListener {
        void onLog(String message);
        void onDataReceived(byte[] data);
        void onPolarDeviceFound(BluetoothDevice device);
    }

    private static final UUID SERVICE_UUID = UUID.fromString("14839ac4-7d7e-415c-9a42-167340cf2339");
    private static final UUID WRITE_CHAR_UUID = UUID.fromString("8b00ace7-eb0b-49b0-bbe9-9aee0a26e1a3");
    private static final UUID NOTIFY_CHAR_UUID = UUID.fromString("0734594a-a8e7-4b1a-a6b1-cd5243059a57");
    private static final UUID CLIENT_CONFIG_DESCRIPTOR = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context context;
    private final BleListener listener;

    private BluetoothLeScanner scanner;
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic writeChar;

    private final Set<String> discoveredDevices = new HashSet<>();
    private final Set<String> discoveredPolarDevices = new HashSet<>();
    private boolean isConnecting = false;

    // Очередь дескрипторов 0x2902 для последовательной записи (ожидание каждого onDescriptorWrite)
    private final Queue<BluetoothGattDescriptor> pendingNotifyDescriptors = new LinkedList<>();
    // Счётчик тиков опроса для периодической проверки ответа на sendPpgRequest()
    private int pollTickCounter = 0;

    private final ByteArrayOutputStream packetBuffer = new ByteArrayOutputStream();

    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private Runnable timerRunnable;

    public O2BleManager(Context context, BleListener listener) {
        this.context = context;
        this.listener = listener;
    }

    public boolean isConnected() {
        return bluetoothGatt != null;
    }

    public void initAndStartScan() {
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager != null ? manager.getAdapter() : null;

        if (adapter == null || !adapter.isEnabled()) {
            listener.onLog("ОШИБКА: Bluetooth выключен!");
            return;
        }

        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            listener.onLog("ОШИБКА: BLE-сканер недоступен.");
            return;
        }

        startScanning();
    }

    private void startScanning() {
        discoveredDevices.clear();
        discoveredPolarDevices.clear();
        try {
            scanner.startScan(new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    BluetoothDevice device = result.getDevice();
                    if (device == null) return;

                    String address = device.getAddress();
                    String name = device.getName();
                    if (name == null || name.trim().isEmpty()) return;

                    boolean isO2 = name.contains("O2") || name.contains("Viatom") || name.contains("Checkme");
                    boolean isPolar = name.contains("Polar") || name.contains("H10");

                    // 1. Игнорируем сторонние устройства (Xiaomi, SmartTV и т.д.)
                    if (!isO2 && !isPolar) {
                        return;
                    }

                    // 2. Логируем только наши целевые устройства при первичном обнаружении
                    if (discoveredDevices.add(address)) {
                        listener.onLog("Найдено целевое устройство: " + name + " [" + address + "]");
                    }

                    // 3. Подключение к датчику O2
                    if (isO2 && !isConnecting) {
                        isConnecting = true;
                        listener.onLog(">>> ДАТЧИК O2 ОБНАРУЖЕН: " + name + " <<<");
                        connectToDevice(device);
                    }
                    // 4. Передача Polar H10 (СТРОГО ОДИН РАЗ на каждый MAC-адрес)
                    else if (isPolar) {
                        if (discoveredPolarDevices.add(address)) {
                            listener.onLog("Найден Polar H10 [" + address + "]. Инициализация подключения...");
                            listener.onPolarDeviceFound(device);
                        }
                    }
                }
            });
        } catch (SecurityException e) {
            listener.onLog("Ошибка разрешений: " + e.getMessage());
        }
    }

    private void connectToDevice(BluetoothDevice device) {
        try {
            bluetoothGatt = device.connectGatt(context, false, new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        listener.onLog("O2: Соединение установлено. Поиск сервисов...");
                        try {
                            gatt.discoverServices();
                        } catch (SecurityException ignored) {}
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        listener.onLog("O2: Соединение разорвано.");
                        isConnecting = false;
                        pendingNotifyDescriptors.clear();
                        pollTickCounter = 0;
                        stopTimer();
                    }
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        pendingNotifyDescriptors.clear();
                        pollTickCounter = 0;

                        List<BluetoothGattService> services = gatt.getServices();
                        listener.onLog("O2: Найдено сервисов: " + (services != null ? services.size() : 0));

                        BluetoothGattCharacteristic priorityNotifyChar = null;
                        List<BluetoothGattCharacteristic> allNotifyChars = new ArrayList<>();

                        if (services != null) {
                            for (BluetoothGattService svc : services) {
                                UUID svcUuid = svc.getUuid();
                                boolean isTargetService = SERVICE_UUID.equals(svcUuid);
                                listener.onLog("  [SVC] " + svcUuid + (isTargetService ? " (TARGET)" : ""));

                                for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
                                    UUID chUuid = ch.getUuid();
                                    int props = ch.getProperties();
                                    boolean canNotify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                                    boolean canIndicate = (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                                    boolean canRead = (props & BluetoothGattCharacteristic.PROPERTY_READ) != 0;
                                    boolean canWrite = (props & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;

                                    listener.onLog(String.format(
                                            Locale.US,
                                            "    [CHR] %s | props: N=%b I=%b R=%b W=%b",
                                            chUuid, canNotify, canIndicate, canRead, canWrite
                                    ));

                                    if (isTargetService && WRITE_CHAR_UUID.equals(chUuid)) {
                                        writeChar = ch;
                                    }
                                    if (isTargetService && NOTIFY_CHAR_UUID.equals(chUuid)) {
                                        priorityNotifyChar = ch;
                                    }
                                    if (canNotify || canIndicate) {
                                        allNotifyChars.add(ch);
                                    }
                                }
                            }
                        }

                        // Сначала ставим приоритетную характеристику NOTIFY_CHAR_UUID, затем остальные найденные notify/indicate-характеристики
                        if (priorityNotifyChar != null) {
                            enqueueCharacteristicNotification(gatt, priorityNotifyChar);
                        }
                        for (BluetoothGattCharacteristic ch : allNotifyChars) {
                            if (ch != priorityNotifyChar) {
                                enqueueCharacteristicNotification(gatt, ch);
                            }
                        }

                        if (!pendingNotifyDescriptors.isEmpty()) {
                            listener.onLog("O2: Запуск подписки на характеристик уведомлений: " + pendingNotifyDescriptors.size());
                            processNextNotifyDescriptor(gatt);
                        } else {
                            listener.onLog("O2: Характеристики с NOTIFY/INDICATE не найдены; запуск опроса...");
                            startPeriodicRequest();
                        }
                    }
                }

                @Override
                public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                    UUID charUuid = (descriptor != null && descriptor.getCharacteristic() != null)
                            ? descriptor.getCharacteristic().getUuid()
                            : null;
                    listener.onLog("O2: onDescriptorWrite char=" + charUuid + " status=" + status);
                    processNextNotifyDescriptor(gatt);
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
                    if (characteristic != null) {
                        byte[] val = characteristic.getValue();
                        listener.onLog("[O2_CHR_RX] uuid=" + characteristic.getUuid()
                                + " len=" + (val != null ? val.length : 0));
                        handleIncomingChunk(val);
                    }
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
                    if (characteristic != null) {
                        listener.onLog("[O2_CHR_RX] uuid=" + characteristic.getUuid()
                                + " len=" + (value != null ? value.length : 0));
                    }
                    handleIncomingChunk(value);
                }
            });
        } catch (SecurityException e) {
            listener.onLog("Ошибка подключения O2: " + e.getMessage());
        }
    }

    private void enqueueCharacteristicNotification(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (gatt == null || characteristic == null) return;
        try {
            gatt.setCharacteristicNotification(characteristic, true);
            BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CLIENT_CONFIG_DESCRIPTOR);
            if (descriptor != null) {
                pendingNotifyDescriptors.offer(descriptor);
            } else {
                listener.onLog("O2: Включен local notify без 0x2902 для char=" + characteristic.getUuid());
            }
        } catch (SecurityException e) {
            listener.onLog("O2: Ошибка подписки на char=" + characteristic.getUuid() + ": " + e.getMessage());
        }
    }

    private void processNextNotifyDescriptor(BluetoothGatt gatt) {
        BluetoothGattDescriptor nextDescriptor = pendingNotifyDescriptors.poll();
        if (nextDescriptor == null) {
            listener.onLog("O2: Все подписки на уведомления оформлены. Запуск интервала опроса...");
            startPeriodicRequest();
            return;
        }

        UUID ownerCharUuid = nextDescriptor.getCharacteristic() != null
                ? nextDescriptor.getCharacteristic().getUuid()
                : null;
        try {
            int props = nextDescriptor.getCharacteristic() != null
                    ? nextDescriptor.getCharacteristic().getProperties()
                    : 0;
            boolean isIndicateOnly = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                    && (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;

            nextDescriptor.setValue(isIndicateOnly
                    ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            boolean started = gatt.writeDescriptor(nextDescriptor);
            listener.onLog("O2: Запись дескриптора 0x2902 для char=" + ownerCharUuid + " (started=" + started + ")");
            if (!started) {
                processNextNotifyDescriptor(gatt);
            }
        } catch (SecurityException e) {
            listener.onLog("O2: Ошибка записи дескриптора для char=" + ownerCharUuid + ": " + e.getMessage());
            processNextNotifyDescriptor(gatt);
        }
    }

    private synchronized void handleIncomingChunk(byte[] chunk) {
        if (chunk == null || chunk.length == 0) return;

        if ((chunk[0] & 0xFF) == 0x55) {
            packetBuffer.reset();
        }

        packetBuffer.write(chunk, 0, chunk.length);
        byte[] fullData = packetBuffer.toByteArray();

        if (fullData.length >= 21) {
            listener.onDataReceived(fullData);
            packetBuffer.reset();
        } else if (fullData.length >= 16 && (fullData[0] & 0xFF) == 0x55) {
            listener.onDataReceived(fullData);
        }
    }

    private void startPeriodicRequest() {
        stopTimer();
        pollTickCounter = 0;
        timerRunnable = new Runnable() {
            @Override
            public void run() {
                sendRtDataRequest();
                pollTickCounter++;
                if (pollTickCounter % 3 == 0) {
                    sendPpgRequest();
                }
                timerHandler.postDelayed(this, 3000);
            }
        };
        timerHandler.post(timerRunnable);
    }

    public void stopTimer() {
        if (timerRunnable != null) {
            timerHandler.removeCallbacks(timerRunnable);
        }
    }

    public void sendRtDataRequest() {
        if (bluetoothGatt == null || writeChar == null) return;
        try {
            byte[] cmd = new byte[]{(byte) 0xAA, 0x17, (byte) 0xE8, 0x00, 0x00, 0x00, 0x00, 0x1B};
            writeChar.setValue(cmd);
            bluetoothGatt.writeCharacteristic(writeChar);
        } catch (SecurityException ignored) {}
    }

    public void sendPpgRequest() {
        if (bluetoothGatt == null || writeChar == null) return;
        try {
            byte[] cmd = new byte[]{(byte) 0xAA, 0x14, (byte) 0xEB, 0x00, 0x00, 0x00, 0x00, 0x18};
            writeChar.setValue(cmd);
            bluetoothGatt.writeCharacteristic(writeChar);
            listener.onLog(">>> Отправлен запрос PPG (0x14) <<<");
        } catch (SecurityException ignored) {}
    }

    public void close() {
        stopTimer();
        pendingNotifyDescriptors.clear();
        pollTickCounter = 0;
        if (bluetoothGatt != null) {
            try {
                bluetoothGatt.close();
            } catch (SecurityException ignored) {}
            bluetoothGatt = null;
        }
    }
}
