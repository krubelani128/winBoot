# winBoot

<p align="center">
  <img src="playstore_icon_512.png" alt="winBoot logo" width="112" height="112" />
</p>

An ad-free, no-subscription, no-root Android app (**Kotlin**, **Jetpack Compose**, **Material 3**, and **NDK C/JNI**) for creating bootable Windows (official & custom AIO), Linux, recovery, and compressed OS USB drives directly over **USB OTG**.

**Download:** https://krubelani128.github.io/winBoot/  
**Current release:** `v1.0.2` (`versionCode = 5`, `com.winboot.usb`)  
**Creator:** Krutarth Belani

## Features

- **Universal (NTFS + UEFI:NTFS)** — Dual-partition layout (NTFS 3.1 + 1 MiB Microsoft-signed `UEFI:NTFS` loader) powered by embedded `ntfs-3g` / `mkntfs` over JNI. Copies `>4 GB` `install.esd`, `install.wim`, and custom AIO images untouched without splitting, and supports both UEFI (GPT) and Legacy BIOS (MBR + Rufus MBR/NTFS PBR boot code).
- **FAT32 + Automatic WIM Splitting** — Formats FAT32 and automatically splits `>4 GB` `sources/install.wim` files into FAT32-compatible `.swm` chunks (`install.swm`, `install2.swm`, …) with batched writes and FAT caching.
- **Raw `dd` Image Mode + Decompression** — Streams hybrid Linux/recovery images and compressed `.gz`, `.xz` (`xz-1.9`), and `.zip` images directly to USB with full sector assembly, on-the-fly SHA-256 calculation, and read-back verification.
- **ISO Preflight & Checksum Verifier** — Metadata-only ISO 9660/UDF inspection (`IsoInspector`), auto-selected boot mode, fail-before-format guard for `>4 GB` non-WIM images in FAT32 mode, and single-pass SHA-256 / MD5 hash calculation with clipboard comparison (`IsoChecksum`).
- **Windows User Experience (`autounattend.xml`)** — Optional, all-off-by-default toggles for Windows 11 requirements bypass, local account setup, privacy defaults, disabling BitLocker device encryption, and skipping wireless setup.
- **USB Format & Diagnostics** — Standalone formatting for **FAT32**, **exFAT** (Rev 1.00), and **NTFS 3.1**; **Deep Clean** (zeros first & last 8 MiB); and **Check Blocks** (Quick / Full read-only scan with USB BOT reset recovery and stall fast-fail).
- **Safety & Reliability Guards** — No static `USB_DEVICE_ATTACHED` popup when the app is closed; >50% battery check; foreground service notification with live progress; Back-gesture lockdown during active writes; do-not-disconnect warnings; persistent last-process logs with **Copy** and **Share** buttons; and USB Bulk-Only Transport (BOT §5.3.4) reset recovery.

## Safety Notice

Creating a bootable USB drive or formatting **permanently erases all data** on the selected USB flash drive. Keep your phone battery above **50%**, use a reliable USB OTG adapter, and **do not disconnect the USB drive while writing**, as abrupt disconnection can corrupt or damage the drive.

## Build & Run

### Requirements
- Android Studio (or Gradle CLI) with **JDK 17**
- Android SDK `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`
- **Android NDK** `27.3.13750724`
- **CMake** `3.22.1`
- Supported ABIs: `arm64-v8a`, `armeabi-v7a`

### Commands

```bash
# Run JVM unit tests
gradle testDebugUnitTest

# Build debug APK
gradle assembleDebug

# Build signed release APK & AAB (requires local keystore.properties)
gradle assembleRelease bundleRelease
```

### Release Signing

Release signing keys are **intentionally excluded** from version control (`.gitignore` ignores `keystore/`, `*.jks`, `*.keystore`, and `keystore.properties`). Debug builds work out of the box. For release builds, create a local `keystore.properties` in the project root:

```properties
storeFile=keystore/your-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## Project Layout

```text
app/
├── libs/
│   └── xz-1.9.jar                        # XZ decompression library
└── src/main/
    ├── assets/
    │   ├── uefi-ntfs.img                 # 1 MiB Microsoft-signed UEFI:NTFS image
    │   ├── mbr_rufus.bin                 # Legacy BIOS MBR boot code (440 B)
    │   ├── ntfs_pbr_0x0.bin              # NTFS PBR jump/OEM bytes (11 B)
    │   └── ntfs_pbr_0x54.bin             # NTFS PBR boot code (4052 B)
    ├── cpp/
    │   ├── third_party/ntfs-3g/          # Embedded libntfs-3g + mkntfs (re-entrancy patched)
    │   ├── winboot_usb_io.{c,h}          # 64 KB write-combining & read-ahead USB block layer
    │   ├── winboot_ntfs_core.{c,h}       # NTFS format/write/verify + case-insensitive lookup
    │   ├── ntfs_jni.c                    # JNI bridge to Kotlin
    │   └── CMakeLists.txt
    └── java/com/winboot/usb/
        ├── engine/                       # BootMediaEngine, AutoUnattendGenerator
        ├── fs/                           # FAT32, exFAT, NTFS, GPT, Legacy BIOS, verifiers
        ├── iso/                          # ISO/UDF inspector, extractor, checksum, .gz/.xz/.zip
        ├── log/                          # Persistent ProcessLogStore
        ├── model/                        # State and option models
        ├── service/                      # FlashForegroundService
        ├── ui/                           # WinBootApp (Compose), MainViewModel, Theme
        ├── usb/                          # UsbDriveMonitor, UsbMassStorageTransport (BOT + SCSI)
        └── wim/                          # WimSplitter (.wim -> .swm)
```

## Open-Source Components & Licenses

This project bundles the following third-party components:

| Component | Source / Author | License | Notes |
| --- | --- | --- | --- |
| `ntfs-3g` & `mkntfs` (`2022.10.3`) | [tuxera/ntfs-3g](https://github.com/tuxera/ntfs-3g) | **GPLv2+** | Included in `app/src/main/cpp/third_party/ntfs-3g/` with a `mkntfs_cleanup()` re-entrancy patch in `mkntfs.c` |
| `uefi-ntfs.img` | [pbatard/uefi-ntfs](https://github.com/pbatard/uefi-ntfs) | **GPLv2+** | Bundled in `app/src/main/assets/uefi-ntfs.img` (Microsoft-signed Secure Boot compatible bootloader) |
| `mbr_rufus.bin`, `ntfs_pbr_0x0.bin`, `ntfs_pbr_0x54.bin` | [pbatard/rufus](https://github.com/pbatard/rufus) / `ms-sys` | **GPLv2+** | Legacy BIOS MBR and NTFS PBR boot code in `app/src/main/assets/` |
| `xz-1.9.jar` | [Tukaani Project (`org.tukaani:xz`)](https://tukaani.org/xz/java.html) | **Public Domain** | Bundled in `app/libs/xz-1.9.jar` |
