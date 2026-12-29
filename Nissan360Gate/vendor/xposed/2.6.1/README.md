# Xposed assets for Android 4.4.3 (SDK 19, Dalvik)

Downloaded on 2026-12-23 from the official source repository archive:

- repository: https://github.com/rovo89/XposedInstaller
- tag: `2.6.1`
- commit: `467ba04f651b1fde3e60d79f7f805ffb28d62c89`
- raw base: https://github.com/rovo89/XposedInstaller/tree/2.6.1/assets

Files copied unchanged from that tag's `assets/`:

| file | original path | sha256 |
|---|---|---|
| `app_process_xposed_sdk16` | `assets/arm/app_process_xposed_sdk16` | `4e76ab16b57c358e0345fb7e9f03cfdb78f02a6fb759fb30067176be66b3deeb` |
| `XposedBridge.jar` | `assets/XposedBridge.jar` (VERSION 54) | `44e7c618c6644026ccbbc284874b2d067eadd5a328c12b549f2276c759a5531c` |
| `busybox-xposed` | `assets/arm/busybox-xposed` | `faab965eee3cb8d7e618f031a6166ec409862c51ede7405ac64abbba65491d4b` |
| `Xposed-Installer-Recovery.zip` | `assets/Xposed-Installer-Recovery.zip` | `d98e66bcb33572a2206bdb5ab92ca58d6cf152b87acd575b6e0399c78adaf3f2` |
| `Xposed-Disabler-Recovery.zip` | `assets/Xposed-Disabler-Recovery.zip` | `71fabe84805e9d3396c1e30fbdc993bcc8a220667b22ebd628f008ec4e06d3a1` |

Also includes `NOTICE.txt` from the same tag (Apache-2.0 main product declaration).

## Why this version

The installer's `InstallerFragment.java` at this tag uses `app_process_xposed_sdk16` for
`Build.VERSION.SDK_INT >= 16 && <= 19`, which is exactly our Android 4.4.3 / API19 target.
`XposedBridge.jar` contains `assets/VERSION` = 54.

These are **pre-built files from the archived official repository**, downloaded via GitHub.
The old `dl-xda.xposed.info` service could not be reached on 2026-12-23, so the GitHub
tag's assets were used instead.

## How they were used in QEMU (manual install, no installer UI)

1. backup `/system/bin/app_process` to `/system/bin/app_process.orig`
2. copy `app_process_xposed_sdk16` to `/system/bin/app_process`, mode 755
3. copy `XposedBridge.jar` to
   `/data/data/de.robv.android.xposed.installer/bin/XposedBridge.jar`
4. write our APK path to
   `/data/data/de.robv.android.xposed.installer/conf/modules.list`
5. reboot

The Xposed 2.6.1 installer APK / UI is not included; manual placement was used in the
isolated QEMU image. Xposed changes `app_process`, so on a real head unit this is a
system-level change with a real boot-loop risk: back up the original and agree on the
recovery path first.

QEMU boot log confirmed: `Loading Xposed v54 (for Zygote)... Loading modules from ...`.
