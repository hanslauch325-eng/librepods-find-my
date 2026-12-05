/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

#include <android/log.h>
#include <cstring>
#include <string>
#include <vector>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <elf.h>
#include <atomic>
#include <jni.h>
#include "helpers.h"

#include "fluoride_hooks.h"

static std::atomic<bool> enableSdpHook(false);

static HookFunType hook_func = nullptr;

static uint8_t (*original_l2c_fcr_chk_chan_modes)(void *) = nullptr;

uint8_t fake_l2c_fcr_chk_chan_modes(void *p_ccb) {
    LOGI("fake_l2c_fcr_chk_chan_modes called");
    uint8_t orig = 0;
    if (original_l2c_fcr_chk_chan_modes)
        orig = original_l2c_fcr_chk_chan_modes(p_ccb);

    LOGI("fake_l2c_fcr_chk_chan_modes: orig = %d, returning 1", orig);
    return 1;
}

static tBTA_STATUS (*original_BTA_DmSetLocalDiRecord)(tSDP_DI_RECORD *, uint32_t *) = nullptr;

/*
 * SDP_AddAttribute – im dynsym von libbluetooth_jni.so vorhanden (anders als
 * BTA_DmSetLocalDiRecord, das nur über .gnu_debugdata auflösbar ist).
 * Signatur unverändert seit Android 4.x (system/stack/sdp/sdp_api.cc).
 */
typedef bool (*SdpAddAttributeType)(uint32_t handle, uint16_t attr_id, uint8_t type,
                                    uint32_t len, uint8_t *p_val);

static SdpAddAttributeType original_SDP_AddAttribute = nullptr;

/* SDP-Datenelement-Typ "unsigned integer" (sdpdefs.h: UINT_DESC_TYPE). */
static constexpr uint8_t SDP_UINT_DESC_TYPE = 0;

/*
 * Apple-spezifische Attribute im PnP-Device-ID-Record (Service-UUID 0x1200).
 *
 * Die AirPods fragen bei jeder Classic-Verbindung genau diese Liste an
 * (Capture: PDU 0x06, t = 127,441 s):
 *   0x0201 VendorID · 0x0202 ProductID · 0x0203 Version · 0x0205 VendorIDSource
 *   0xA000 · 0xA001 · 0xAFFF
 *
 * Die ersten vier deckt der Vendor-ID-Hook ab. Für die drei Apple-spezifischen
 * Attribute existiert im tSDP_DI_RECORD kein Feld — sie müssen nachträglich in
 * denselben Record geschrieben werden.
 *
 * Werte aus dem iPhone-Capture (t = 127,441 s, Antwort-PDU 0x07):
 *   0xA000 = 0x00A026C4      (uint32)
 *   0xA001 = 0x00000000084D8C0D (uint64)
 *   0xAFFF = 0x0001          (uint16)
 *
 * ACHTUNG: Das sind gerätespezifische Werte des iPhone, keine Konstanten.
 * Sie werden hier verbatim übernommen, um die Attributliste zu vervollständigen.
 */
static void addAppleDidAttributes(uint32_t handle) {
    if (!original_SDP_AddAttribute) {
        LOGI("SDP_AddAttribute nicht aufgeloest – Apple-DID-Attribute uebersprungen");
        return;
    }

    uint8_t a000[4] = {0x00, 0xA0, 0x26, 0xC4};
    uint8_t a001[8] = {0x00, 0x00, 0x00, 0x00, 0x08, 0x4D, 0x8C, 0x0D};
    uint8_t afff[2] = {0x00, 0x01};

    bool ok0 = original_SDP_AddAttribute(handle, 0xA000, SDP_UINT_DESC_TYPE, sizeof(a000), a000);
    bool ok1 = original_SDP_AddAttribute(handle, 0xA001, SDP_UINT_DESC_TYPE, sizeof(a001), a001);
    bool ok2 = original_SDP_AddAttribute(handle, 0xAFFF, SDP_UINT_DESC_TYPE, sizeof(afff), afff);

    LOGI("Apple-DID-Attribute: 0xA000=%d 0xA001=%d 0xAFFF=%d (handle 0x%08x)",
         ok0, ok1, ok2, handle);
}

tBTA_STATUS fake_BTA_DmSetLocalDiRecord(tSDP_DI_RECORD *p_device_info, uint32_t *p_handle) {

    LOGI("fake_BTA_DmSetLocalDiRecord called");

    if (!original_BTA_DmSetLocalDiRecord)
        return BTA_FAILURE;

    const bool hookEnabled = enableSdpHook.load(std::memory_order_relaxed);

    if (hookEnabled && p_device_info) {
        /*
         * WICHTIG: vor dem Aufruf setzen, nicht danach. Die frühere Fassung rief das
         * Original zuerst mit dem unveränderten Record auf und danach noch zweimal –
         * der Stack registrierte also zuerst einen Record mit echtem Vendor. Das
         * könnte erklären, warum der Spoof nicht immer greift.
         */
        p_device_info->vendor = 0x004C;
        p_device_info->vendor_id_source = 0x0001;
        LOGI("vendor -> 0x004C (Apple), vendor_id_source -> 0x0001");
    }

    /* Genau ein Aufruf des Originals. */
    const tBTA_STATUS status = original_BTA_DmSetLocalDiRecord(p_device_info, p_handle);

    LOGI("fake_BTA_DmSetLocalDiRecord: status %d, handle %s", status,
         (p_handle ? "vorhanden" : "null"));

    if (hookEnabled && status == BTA_SUCCESS && p_handle && *p_handle != 0) {
        addAppleDidAttributes(*p_handle);
    }

    return status;
}


static bool hookLibrary(const char *libname) {
    LOGI("hookLibrary called with libname: %s", libname);

    if (!hook_func) {
        LOGE("hook_func not initialized");
        return false;
    }

    std::string path;
    if (!getLibraryPath(libname, path)) {
        LOGE("Failed to locate %s", libname);
        return false;
    }
    LOGI("hookLibrary: located path: %s", path.c_str());

    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        LOGE("hookLibrary: open failed");
        return false;
    }

    struct stat st{};
    if (fstat(fd, &st) != 0) {
        LOGE("hookLibrary: fstat failed");
        close(fd);
        return false;
    }
    LOGI("hookLibrary: opened file, size: %lld", (long long) st.st_size);

    std::vector<uint8_t> file(st.st_size);
    read(fd, file.data(), st.st_size);
    close(fd);

    auto *eh = reinterpret_cast<Elf64_Ehdr *>(file.data());
    auto *shdr = reinterpret_cast<Elf64_Shdr *>(
            file.data() + eh->e_shoff);

    const char *shstr = reinterpret_cast<const char *>(
            file.data() + shdr[eh->e_shstrndx].sh_offset);

    uint64_t chk_offset = 0;
    uint64_t sdp_offset = 0;
    uint64_t sdp_add_attr_offset = 0;

    for (int i = 0; i < eh->e_shnum; ++i) {
        if (!strcmp(shstr + shdr[i].sh_name, ".gnu_debugdata")) {
            LOGI("hookLibrary: found .gnu_debugdata section");

            std::vector<uint8_t> compressed(file.begin() + shdr[i].sh_offset,
                                            file.begin() + shdr[i].sh_offset + shdr[i].sh_size);

            std::vector<uint8_t> decompressed;

            if (decompressXZ(compressed.data(), compressed.size(), decompressed)) {
                chk_offset = findSymbolOffset(decompressed, "l2c_fcr_chk_chan_modes");
                sdp_offset = findSymbolOffset(decompressed, "BTA_DmSetLocalDiRecord");
            } else {
                LOGE("debugdata decompress failed");
            }

            break;
        }
    }

    if (!chk_offset) {
        LOGI("fallback dynsym chk");
        chk_offset = findSymbolOffsetDynsym(file, "l2c_fcr_chk_chan_modes");
    }

    if (!sdp_offset) {
        LOGI("fallback dynsym sdp");
        sdp_offset = findSymbolOffsetDynsym(file, "BTA_DmSetLocalDiRecord");
    }

    // SDP_AddAttribute ist im dynsym exportiert – kein debugdata-Umweg nötig.
    sdp_add_attr_offset = findSymbolOffsetDynsym(file, "SDP_AddAttribute");
    LOGI("SDP_AddAttribute offset: 0x%llx", (unsigned long long) sdp_add_attr_offset);

    uintptr_t base = getModuleBase(libname);

    if (!base) {
        LOGE("hookLibrary: getModuleBase failed");
        return false;
    }

    if (chk_offset) {
        void *target = reinterpret_cast<void *>(base + chk_offset);
        hook_func(target, (void *) fake_l2c_fcr_chk_chan_modes,
                  (void **) &original_l2c_fcr_chk_chan_modes);
        LOGI("hooked chk");
    }

    if (sdp_offset) {
        void *target = reinterpret_cast<void *>(base + sdp_offset);
        hook_func(target, (void *) fake_BTA_DmSetLocalDiRecord,
                  (void **) &original_BTA_DmSetLocalDiRecord);
        LOGI("hooked sdp");
    }

    if (sdp_add_attr_offset) {
        original_SDP_AddAttribute = reinterpret_cast<SdpAddAttributeType>(
                base + sdp_add_attr_offset);
        LOGI("resolved SDP_AddAttribute at %p",
             reinterpret_cast<void *>(original_SDP_AddAttribute));
    }

    return chk_offset || sdp_offset;
}

static void on_library_loaded(const char *name, void *) {
    LOGI("on_library_loaded called with name: %s", name);

    if (strstr(name, "libbluetooth_jni.so")) {
        LOGI("Bluetooth JNI loaded");
        hookLibrary("libbluetooth_jni.so");
    }

    if (strstr(name, "libbluetooth_qti.so")) {
        LOGI("Bluetooth QTI loaded");
        hookLibrary("libbluetooth_qti.so");
    }
}

extern "C" [[gnu::visibility("default")]]
[[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    LOGI("native_init called with entries: %p", entries);
    hook_func = (HookFunType) entries->hook_func;
    LOGI("LibrePodsNativeHook initialized, sdp hook enabled: %d",
         enableSdpHook.load(std::memory_order_relaxed));
    return on_library_loaded;
}

extern "C" JNIEXPORT void JNICALL
Java_me_kavishdevar_librepods_utils_NativeBridge_setSdpHook(JNIEnv *, jobject thiz,
                                                            jboolean enable) {
    LOGI("setSdpHook called with enable: %d", enable);
    enableSdpHook.store(enable, std::memory_order_relaxed);

    LOGI("sdp hook enabled: %d", enable);
}
