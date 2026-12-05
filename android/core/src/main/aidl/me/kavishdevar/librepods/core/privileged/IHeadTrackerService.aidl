// LibrePods - AirPods liberated from Apple's ecosystem
// Copyright (C) 2025 LibrePods contributors
// GPL-3.0-or-later

package me.kavishdevar.librepods.core.privileged;

/**
 * Bound via Shizuku's UserService mechanism, so this implementation runs
 * with shell's privilege (needed for /dev/uhid group membership) while
 * being called over Binder from the app's own process - Binder crosses
 * the untrusted_app<->shell SELinux boundary where raw Unix domain
 * sockets do not (confirmed via audit log this session; see
 * HEADTRACKING_FORK_NOTES.md for the full story).
 */
interface IHeadTrackerService {
    /** Opens /dev/uhid and creates the virtual head-tracker device. */
    boolean start(String mac);

    /**
     * Feeds one orientation sample. rx/ry/rz are signed int16-range values.
     * discontinuity is the HID discontinuity counter (uint8); it changes when the pose jumps.
     * oneway: called per frame from the AACP reader thread, which must not block.
     */
    oneway void sendPose(int rx, int ry, int rz, int vx, int vy, int vz, int discontinuity);

    /** Sets protected Bluetooth metadata via Shell UID 2000 privileges. */
    boolean setBluetoothMetadata(String macAddress, int key, in byte[] value);

    /** Gets Bluetooth metadata via Shell UID 2000 privileges. */
    byte[] getBluetoothMetadata(String macAddress, int key);

    /** Sets Bluetooth profile connection policy via Shell UID 2000 privileges. */
    boolean setConnectionPolicy(String macAddress, int profile, int policy);

    /** Destroys the uhid device and releases /dev/uhid. */
    void stop();

    /** Lets the app ask the privileged process to exit entirely. */
    void destroy();
}
