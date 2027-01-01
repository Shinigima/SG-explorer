# SG Explorer

ARM64 Android file manager fork based on [Material Files](https://github.com/zhanghai/MaterialFiles).

This repository pins the upstream source to commit `93c333960aa897836ba3f215a19d0cb0de494db1` and applies the fork patch in `patches/`. The Android Actions workflow builds an installable release APK from that exact source plus the patch.

## Build profile

- Android 10+ (API 29 minimum), target API 35
- ARM64 only (`arm64-v8a`)
- English resources, R8 full mode and release resource shrinking
- Rust JNI shared library for streaming CRC32, MD5, SHA-1, SHA-256, SHA-512 and BLAKE3 checksums
- Existing Material Files file operations, archive browsing/creation, remote storage, and optional root/Shizuku features are retained

## Get the APK

Open the repository's **Actions** tab, select **Android APK**, and download the artifact named `SG-Explorer-arm64-release` after the workflow succeeds. It is signed with the CI debug key for personal testing, not Play Store distribution.

## Build limitations

The sub-6 MB APK and sub-35 MB idle-RAM values in the original blueprint are unverified targets, not measured results. This fork does not yet implement every requested feature: full archive-edit matrix, 7z/RAR creation and advanced encryption, dual-pane/tabs, duplicate finder, regex rename studio, large-file hex editor, local Wi-Fi transfer server, and automated XAPK/OBB installation still need separate engineering and device verification.

## Source and license

The base project is [Material Files](https://github.com/zhanghai/MaterialFiles) by Hai Zhang. The fork patch and retained source are licensed under GPL-3.0-or-later; see `LICENSE` in the upstream project. This workflow fetches that exact upstream commit at build time so the repository does not duplicate the entire upstream history.
