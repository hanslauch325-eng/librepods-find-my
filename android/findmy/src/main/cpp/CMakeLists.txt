# Native code for :findmy — the emulated Mac (Anisette).
#
# Adapted from OpenTagViewer (app/src/main/cpp/CMakeLists.txt), intentionally without its
# `adi.cpp`: that runs Apple's *Android* ADI libraries in-process. Since 2026-10-12 Apple
# only issues the Find My token (searchPartyToken) to a Mac/iPhone identity; an Android
# machine no longer receives it. Therefore, only the emulated Mac is built here.
#
# **License:** Unicorn is GPL-2.0 and is only linked into libmacadi.so (never into any other
# library in this project). See macadi/NOTICE.md; the library runs in its own `:macadi` process.

cmake_minimum_required(VERSION 3.22.1)

project("librepods_findmy")

# --------------------------------------------------------------------------------------------
# **No Apple stubs.**
#
# `llvm-readelf -d libmacadi.so` only shows liblog, libm, libc++_shared, libdl, and libc — the
# stubs libCoreFoundation.so and libmediaplatform.so are only needed by Apple's
# *libstoreservicescore.so* (the Android ADI path `adi.cpp`), which this module intentionally
# does not port. Leaving them out saves 60 KB per ABI and completely avoids the
# libmediaplatform_handwritten.cpp trap (SIGBUS from an incorrectly returned C++ value,
# OpenTagViewer #232).
#
# The source files under stubs/ are kept for reference but unused — re-enable them here if the
# Android ADI path is ever needed later.
# --------------------------------------------------------------------------------------------

# --------------------------------------------------------------------------------------------
# The emulated Mac: Apple's macOS CoreADI under Unicorn (statically linked into macadi_core).
# --------------------------------------------------------------------------------------------

include("${CMAKE_CURRENT_SOURCE_DIR}/macadi/MacAdi.cmake")

# Separate library, not part of libopentagviewer.so: the emulator is GPL-2.0, several MB in
# size, and should only be loaded when the emulated Mac is actually needed.
add_library(macadi SHARED macadi/jni.cpp)

target_compile_options(macadi PRIVATE -fexceptions)

# 16 KB page size: for devices with 16 KB pages, LOAD segment alignment must match,
# otherwise loading the library fails.
target_link_options(macadi PRIVATE -Wl,-z,max-page-size=16384)

target_link_libraries(macadi PRIVATE macadi_core log)
