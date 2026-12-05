package android.bluetooth;

import android.bluetooth.BluetoothDevice;
import android.content.AttributionSource;

interface IBluetooth {
    boolean setMetadata(in BluetoothDevice device, int key, in byte[] value, in AttributionSource source);
    byte[] getMetadata(in BluetoothDevice device, int key, in AttributionSource source);
}
