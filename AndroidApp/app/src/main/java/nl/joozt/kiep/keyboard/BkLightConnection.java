package nl.joozt.kiep.keyboard;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Calendar;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BK Light (Action ACT1025, 64x16) panel running its stock iPIXEL firmware,
 * driven with {@link BkLightProtocol}. Handshake-then-retry approach after
 * Pupariaa/Bk-Light-AppBypass (MIT).
 *
 * The panel cannot clear itself when the link drops and has no pairing; the
 * app blanks it after an idle period and on a real app exit. Live frames are
 * static (centered by the panel), messages scroll, word mode shows the
 * static page holding the newest word. Flashes are a sequence of full-panel images; new text
 * cuts a running flash short.
 */
@SuppressLint("MissingPermission") // ExternalDisplay only connects with the Bluetooth permissions granted
class BkLightConnection extends ExternalDisplay.Connection {
    private static final String TAG = BkLightConnection.class.getSimpleName();
    private static final long ACK_TIMEOUT_MS = 5000;
    private static final long ATTENTION_STEP_MS = 80; // Ulanzi attention rhythm
    private static final long ANSWER_MS = 400; // ~ the strong-color part of the phone's yes/no highlight (YesNo)
    private static final long IDLE_CLEAR_MS = 10 * 60 * 1000; // Ulanzi IDLE_CLEAR_MS parity
    private static final long FINAL_BLANK_TIMEOUT_MS = 1000;
    private static final int AMBER = 0xFFB000;
    private static final int GREEN = 0x009800;
    private static final int RED = 0xBE0000;
    private static final int BLACK = 0x000000;

    /**
     * Notepad and the File editor each own an ExternalDisplay, and the Notepad
     * stays alive under the File editor: two connections to one panel. Only
     * the one in front may write; multi-chunk uploads must not interleave.
     * Main thread only.
     */
    // ponytail: an upload still in flight when ownership moves can overlap the
    // new owner's first one; the ACK timeout reconnects and restores
    private static final Map<String, BkLightConnection> OWNERS = new HashMap<>();

    /** One data command upload, then a pause before the next one starts. */
    private static final class Transfer {
        final byte[] type;
        final byte[] payload;
        final long holdMillis;

        Transfer(byte[] type, byte[] payload, long holdMillis) {
            this.type = type;
            this.payload = payload;
            this.holdMillis = holdMillis;
        }
    }

    /** Flash step placeholder: show the last text again (or blank) when the flash ends. */
    private static final Transfer RESTORE = new Transfer(null, null, 0);

    private final Handler handler;
    private final Runnable onConnectionChanged;
    private final Map<Integer, byte[]> images = new HashMap<>();
    private BluetoothGattCharacteristic write;
    private int chunkSize = 20;
    private boolean handshaking = false;
    private boolean writing = false; // one GATT operation at a time, ACKs can beat the write callback
    private boolean reconnectAfterDisconnect = false;
    private Transfer finalBlank = null; // set on a real app exit: close once this one is shown

    // Pump state: the latest text wins and goes before any remaining flash step
    private Transfer pendingText = null;
    private final Deque<Transfer> flashSteps = new ArrayDeque<>();
    private Transfer lastText = null;
    private Transfer current = null;
    private final Deque<byte[]> windows = new ArrayDeque<>();
    private final Deque<byte[]> chunks = new ArrayDeque<>();
    private boolean holding = false;

    private final Runnable ackTimeout = () -> {
        Log.w(TAG, "No answer from " + name + ", reconnecting");
        reconnectAfterDisconnect = true;
        if (gatt != null) {
            gatt.disconnect();
        }
    };
    private final Runnable endHold = () -> {
        holding = false;
        pump();
    };
    private final Runnable idleClear = () -> {
        Log.d(TAG, "Idle, blanking " + name);
        lastText = null;
        flashSteps.clear();
        pendingText = blankImage();
        pump();
    };
    private final Runnable close = this::close;

    BkLightConnection(Handler handler, Runnable onConnectionChanged) {
        this.handler = handler;
        this.onConnectionChanged = onConnectionChanged;
    }

    private boolean owner() {
        return OWNERS.get(name) == this;
    }

    @Override
    void onForeground() {
        OWNERS.put(name, this);
        if (lastText != null) {
            pendingText = lastText; // the other activity may have shown something else
        }
        pump();
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            handler.post(() -> {
                Log.d(TAG, "Connection state " + newState + " (status " + status + ") for " + name);
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!gatt.requestMtu(247)) {
                        gatt.discoverServices();
                    }
                    return;
                }
                ready = false;
                handshaking = false;
                writing = false;
                // A yes/no or attention replayed minutes later would mislead
                flashSteps.clear();
                resetTransfer();
                onConnectionChanged.run();
                if (reconnectAfterDisconnect && BkLightConnection.this.gatt != null) {
                    // Our own disconnect cancels autoConnect; a link loss doesn't
                    reconnectAfterDisconnect = false;
                    BkLightConnection.this.gatt.connect();
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            handler.post(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    chunkSize = Math.min(BkLightProtocol.CHUNK_SIZE, mtu - 3);
                }
                gatt.discoverServices();
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            handler.post(() -> {
                write = null;
                BluetoothGattCharacteristic notify = null;
                for (BluetoothGattService service : gatt.getServices()) {
                    if (service.getCharacteristic(BkLightProtocol.WRITE_UUID) != null) {
                        write = service.getCharacteristic(BkLightProtocol.WRITE_UUID);
                        notify = service.getCharacteristic(BkLightProtocol.NOTIFY_UUID);
                    }
                }
                BluetoothGattDescriptor cccd = notify == null ? null : notify.getDescriptor(BkLightProtocol.CCCD_UUID);
                if (write == null || cccd == null) {
                    Log.w(TAG, name + " is not an iPIXEL panel (status " + status + ")");
                    return;
                }
                gatt.setCharacteristicNotification(notify, true);
                if (!writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                    Log.w(TAG, "Enabling notifications refused for " + name);
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            handler.post(() -> {
                // Handshake: set the clock; the reply carries the device type
                Calendar now = Calendar.getInstance();
                handshaking = true;
                handler.postDelayed(ackTimeout, ACK_TIMEOUT_MS);
                writeValue(BkLightProtocol.setTime(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), now.get(Calendar.SECOND)));
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            handler.post(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "Write failed with status " + status);
                }
                writing = false;
                if (!chunks.isEmpty()) {
                    writeNextChunk();
                } else if (current == null) {
                    pump(); // an ACK arrived before this write's callback
                }
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            handler.post(() -> onNotification(value));
        }

        @SuppressWarnings("deprecation") // Before API 33 the value comes from the characteristic
        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            byte[] value = characteristic.getValue();
            handler.post(() -> onNotification(value));
        }
    };

    @Override
    BluetoothGattCallback callback() {
        return callback;
    }

    @Override
    void submitText(byte type, String text) {
        List<byte[]> cells;
        int animation = BkLightProtocol.ANIMATION_STATIC;
        int speed = 0;
        String longWord = type == ExternalDisplay.TYPE_WORD ? BkLightProtocol.newestWordIfTooWide(text) : null;
        if (type == ExternalDisplay.TYPE_LIVE) {
            cells = BkLightProtocol.liveCells(text);
        } else if (type == ExternalDisplay.TYPE_WORD && longWord == null) {
            cells = BkLightProtocol.newestPageCells(text);
        } else {
            // A message, or a word too wide for the screen: scroll it until the next frame
            cells = BkLightProtocol.cells(BkLightProtocol.strip(longWord != null ? longWord : text));
            animation = BkLightProtocol.ANIMATION_SCROLL_LEFT;
            speed = BkLightProtocol.SCROLL_SPEED;
        }
        Transfer transfer = cells.isEmpty() ? blankImage() : new Transfer(BkLightProtocol.TYPE_TEXT,
                BkLightProtocol.textPayload(cells, animation, speed, BkLightProtocol.WHITE), 0);
        lastText = cells.isEmpty() ? null : transfer;
        pendingText = transfer;
        // New text beats a running flash: typing latency matters more
        flashSteps.clear();
        cancelHold();
        handler.removeCallbacks(idleClear);
        handler.postDelayed(idleClear, IDLE_CLEAR_MS);
        pump();
    }

    @Override
    void submitEffect(byte effect, int count) {
        flashSteps.clear();
        if (effect == ExternalDisplay.EFFECT_ATTENTION) {
            for (int i = 0; i < Math.max(1, count); i++) {
                flashSteps.add(image(AMBER, ATTENTION_STEP_MS));
                flashSteps.add(image(BLACK, ATTENTION_STEP_MS));
            }
        } else {
            flashSteps.add(image(effect == ExternalDisplay.EFFECT_YES ? GREEN : RED, ANSWER_MS));
        }
        flashSteps.add(RESTORE);
        pump();
    }

    @Override
    void blank() {
        Log.d(TAG, "Leaving the app, blanking " + name);
        handler.removeCallbacks(idleClear);
        lastText = null;
        flashSteps.clear();
        cancelHold();
        pendingText = blankImage();
        pump();
    }

    @Override
    void destroy(boolean finishing) {
        handler.removeCallbacks(idleClear);
        handler.removeCallbacks(endHold);
        flashSteps.clear();
        if (finishing && ready && owner()) {
            // The panel keeps showing the text after the link drops: blank it first
            lastText = null;
            finalBlank = blankImage();
            pendingText = finalBlank;
            holding = false;
            handler.postDelayed(close, FINAL_BLANK_TIMEOUT_MS);
            pump();
        } else {
            close();
        }
    }

    private void close() {
        if (owner()) {
            OWNERS.remove(name);
        }
        handler.removeCallbacks(close);
        handler.removeCallbacks(ackTimeout);
        if (gatt != null) {
            gatt.close();
            gatt = null;
        }
        ready = false;
    }

    private void cancelHold() {
        if (holding) {
            holding = false;
            handler.removeCallbacks(endHold);
        }
    }

    private Transfer blankImage() {
        return image(BLACK, 0);
    }

    private Transfer image(int rgb, long holdMillis) {
        byte[] png = images.get(rgb);
        if (png == null) {
            Bitmap bitmap = Bitmap.createBitmap(BkLightProtocol.WIDTH, 16, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(0xFF000000 | rgb);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            bitmap.recycle();
            png = out.toByteArray();
            images.put(rgb, png);
        }
        return new Transfer(BkLightProtocol.TYPE_IMAGE, png, holdMillis);
    }

    private void pump() {
        if (!ready || current != null || holding || writing || !owner()) {
            return;
        }
        Transfer next;
        if (pendingText != null) {
            next = pendingText;
            pendingText = null;
        } else {
            next = flashSteps.poll();
            if (next == RESTORE) {
                next = lastText != null ? lastText : blankImage();
            }
        }
        if (next == null) {
            return;
        }
        current = next;
        windows.addAll(BkLightProtocol.windows(next.type, next.payload));
        sendNextWindow();
    }

    private void sendNextWindow() {
        byte[] window = windows.poll();
        if (window == null) {
            return;
        }
        chunks.addAll(BkLightProtocol.chunks(window, chunkSize));
        handler.postDelayed(ackTimeout, ACK_TIMEOUT_MS);
        writeNextChunk();
    }

    private void writeNextChunk() {
        byte[] chunk = chunks.poll();
        if (chunk != null && !writeValue(chunk)) {
            Log.w(TAG, "writeCharacteristic refused for " + name);
            chunks.clear();
        }
    }

    private void onNotification(byte[] value) {
        if (handshaking) {
            if (value.length > 4 && value[2] == 1 && (value[3] & 0xFF) == 0x80) {
                handler.removeCallbacks(ackTimeout);
                handshaking = false;
                int deviceType = BkLightProtocol.deviceType(value);
                if (deviceType != BkLightProtocol.DEVICE_TYPE_64X16) {
                    Log.w(TAG, name + " reports device type " + deviceType + ", expected 64x16");
                }
                ready = true;
                Log.d(TAG, "Handshake done with " + name);
                // Also blanks what an earlier instance left when nothing new is typed
                handler.removeCallbacks(idleClear);
                handler.postDelayed(idleClear, IDLE_CLEAR_MS);
                onConnectionChanged.run();
                if (pendingText == null && lastText != null) {
                    pendingText = lastText; // the panel may have been switched off meanwhile
                }
                pump();
            }
            return;
        }
        int status = BkLightProtocol.ackStatus(value);
        if (current == null || status < 0) {
            return;
        }
        handler.removeCallbacks(ackTimeout);
        if (!windows.isEmpty() && status != 3) {
            if (writing) {
                // ponytail: rare (multi-window uploads are > 12 KiB); retry shortly
                handler.postDelayed(this::sendNextWindow, 20);
            } else {
                sendNextWindow();
            }
            return;
        }
        if (status != 3) {
            handler.postDelayed(ackTimeout, ACK_TIMEOUT_MS); // window accepted, wait for completion
            return;
        }
        Transfer done = current;
        current = null;
        if (done == finalBlank) {
            close();
            return;
        }
        long hold = done.holdMillis;
        if (hold > 0 && pendingText == null) {
            holding = true;
            handler.postDelayed(endHold, hold);
        } else {
            pump();
        }
    }

    private void resetTransfer() {
        handler.removeCallbacks(ackTimeout);
        cancelHold();
        current = null;
        windows.clear();
        chunks.clear();
    }

    // API 33+ takes the value in the write call; below that only the
    // deprecated setValue/write pair exists
    @SuppressWarnings("deprecation")
    private boolean writeValue(byte[] value) {
        if (gatt == null || write == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            writing = gatt.writeCharacteristic(write, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    == BluetoothStatusCodes.SUCCESS;
        } else {
            write.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            write.setValue(value);
            writing = gatt.writeCharacteristic(write);
        }
        return writing;
    }

    @SuppressWarnings("deprecation")
    private boolean writeDescriptor(BluetoothGattDescriptor descriptor, byte[] value) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS;
        }
        descriptor.setValue(value);
        return gatt.writeDescriptor(descriptor);
    }
}
