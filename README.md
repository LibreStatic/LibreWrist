# LibreWrist

> LibreWrist was formerly called OpenSHM (some identifiers, such as the `io.openshm` package, keep that name).

Personal interoperability between a Galaxy Watch and a **non-Samsung** Android phone. With it, the
Samsung Health Monitor (SHM) app can measure ECG, blood pressure, irregular heart rhythm
notifications (IHRN) and sleep apnea on the watch and sync them with the phone. It also includes our own bridge for
alarms, notifications and calls.

This repository **contains no vendor code and no APKs**. It holds:

- the patches, written as patterns anchored to the official APKs;
- our own code;
- the tools that rebuild everything from the official APKs, which each user obtains on their own.

The resulting APKs are signed with the user's own key. They are for personal use and are not
redistributed.

> [!CAUTION]
> **LibreWrist is a proof of concept, and its health readings are not validated.** The watch does
> not let the modified Samsung apps use Samsung's own sensor channels, so LibreWrist feeds them with
> its own code, and results can differ from an unmodified Samsung setup. There is no clinical
> validation. So far only the ECG has been compared against the unmodified apps: on a Galaxy
> Watch5 Pro paired to a Galaxy S24 Ultra, both gave the same classification and heart rate
> ([details](docs/ecg-calibration.md), section 5b); blood pressure and SpO2 have not been compared
> yet. Do not use it for medical decisions. The software is provided "as is", without warranty
> (see the [licence](LICENSE)).

> [!WARNING]
> **Built through reverse engineering, so some details may have been inferred incorrectly.** The
> patches, the [Health Tracking protocol](docs/health-tracking-protocol.md) and the sensor
> adapters' formats and calibration ([ECG](docs/ecg-calibration.md), [BP](docs/bp-calibration.md),
> [SpO2](docs/spo2-calibration.md), [IHRN](docs/ihrn-adapter.md)) were worked out from the official
> apps and firmware, not from vendor documentation. The adapters do their own filtering, contact
> detection, quality checks and SpO2 estimation, so a wrong assumption can change the results.
> If something looks off, please [open an issue](https://github.com/LibreStatic/LibreWrist/issues).

> [!NOTE]
> **LibreWrist is not Dante's SHM MOD.** SHM MOD keeps Samsung's own sensors and adapters as they
> are; LibreWrist replaces them with its own, so their algorithms and results differ. LibreWrist is
> developed on **One UI 8 Watch (Wear OS 6)**, and users also run it on **One UI 9 Watch (Wear OS
> 7)**. See [Compatibility](#compatibility) for every setup reported so far.

The patcher UI is available in English and 18 other languages, and the bridge texts into the same
88 locales as the call notice.

## Contents

- [Compatibility](#compatibility)
  - [Requirements](#requirements)
  - [By software version](#by-software-version)
  - [Reported setups](#reported-setups)
- [Quick start video](#quick-start-video)
- [Getting started: the patcher app](#getting-started-the-patcher-app)
- [Walkthrough](#walkthrough)
  - [1. Welcome](#1-welcome)
  - [2. Pick your watch](#2-pick-your-watch)
  - [3. Pair the watch with Galaxy Wearable](#3-pair-the-watch-with-galaxy-wearable)
  - [4. Connect to the watch over Wi-Fi](#4-connect-to-the-watch-over-wi-fi)
  - [5. Bring the official apps](#5-bring-the-official-apps)
  - [6. Review the patches and build](#6-review-the-patches-and-build)
  - [7. Install on the phone](#7-install-on-the-phone)
  - [8. Install on the watch](#8-install-on-the-watch)
  - [9. Self-test](#9-self-test)
  - [10. Home](#10-home)
  - [Optional apps](#optional-apps)
  - [What to expect when you are done](#what-to-expect-when-you-are-done)
  - [How to check that it works](#how-to-check-that-it-works)
- [Known issues](#known-issues)
- [How it works](#how-it-works)
- [Repository layout](#repository-layout)
- [Building on a PC](#building-on-a-pc)
  - [Building the patcher app](#building-the-patcher-app)
  - [Verifying a release](#verifying-a-release)
- [Tests](#tests)
- [Scope](#scope)
- [Licence](#licence)

## Compatibility

### Requirements

- **Phone:** Android 12 (API 31) or newer. LibreWrist is made for non-Samsung phones. It also helps
  on a Samsung phone when Samsung Health Monitor is not offered for it, for example when the phone
  and the watch come from different regions.
- **Watch:** a Galaxy Watch with Wear OS 3 or newer. The patcher has two watch profiles, **Wear OS 3
  or 4** and **Wear OS 5 or newer**, and recognizes the watch plugin of every Galaxy Watch family.

The maintainer's reference setup, where every feature is tested before a release:

| Reference setup | Version |
|---|---|
| Watch | Galaxy Watch5 Pro (SM-R920), One UI 8 Watch, firmware `R920XXS2DZG3` (security patch 2026-08-05) |
| Health Platform on the watch | 1.7.00.05 |
| Samsung Health Monitor | 1.5.2.009 (watch), 1.5.3.011 (phone) |
| Samsung Health (built as Samsung Health+, optional) | 7.2.0.045 (phone; China build 7.1.4.004) |
| Phone | Motorola razr fold (non-Samsung) |

### By software version

✅ works · ⚠️ works, with an open issue on some devices · ❔ no reports yet · ❌ not supported

| Watch software | Status | Notes |
|---|---|---|
| One UI 9 Watch (Wear OS 7, Health Platform 1.8) | ⚠️ | Users report ECG and blood pressure working on the Galaxy Watch8 Classic, IHRN and sleep apnea on the Watch Ultra 2, and a smooth fresh install on the Galaxy Watch8. Health Platform 1.8 no longer turns developer mode on with 10 taps on the title; since 0.15.5 the patcher turns it on in another way ([#83](https://github.com/LibreStatic/LibreWrist/issues/83)). After the update from One UI 8 Watch, the patched apps kept working for one user; for another, ECG and blood pressure stopped until a reinstall ([discussion #39](https://github.com/LibreStatic/LibreWrist/discussions/39)). Open: the Galaxy Watch9 has no working report yet ([#35](https://github.com/LibreStatic/LibreWrist/issues/35); a question in [discussion #56](https://github.com/LibreStatic/LibreWrist/discussions/56)). |
| One UI 8 Watch (Wear OS 6, Android 16 / API 36, Health Platform 1.7) | ✅ | The maintainer's reference, and most user reports. Open: blood pressure calibration on the Galaxy Watch8 Classic ([#42](https://github.com/LibreStatic/LibreWrist/issues/42)). |
| One UI 6 Watch (Wear OS 5) | ❔ | Uses the **Wear OS 5 or newer** profile. No reports. |
| One UI Watch 3 to 5 (Wear OS 3 or 4) | ❔ | Uses the **Wear OS 3 or 4** profile. No reports. |

| Phone software | Status | Notes |
|---|---|---|
| Android 17 | ⚠️ | Reported on One UI 9 (Galaxy S24), HyperOS 4 (Xiaomi 17 Ultra) and a Pixel 8 Pro. On the Pixel the patcher said Developer options were hidden and could not pair with the phone's own Wireless debugging; fixed in 0.15.43, awaiting confirmation ([#77](https://github.com/LibreStatic/LibreWrist/issues/77)). |
| Android 16 | ⚠️ | Reported on OxygenOS 16 (OnePlus 13), One UI 8 (Galaxy A56) and a Unihertz Titan 2. On HyperOS (Xiaomi 13T Pro), Wireless debugging pairs but the connection fails ([#85](https://github.com/LibreStatic/LibreWrist/issues/85)). |
| Android 15 | ✅ | Reported on HyperOS 3 (Xiaomi 12). |
| Android 13 | ⚠️ | On MIUI (Redmi Note 11 Pro 5G), Google Play Protect blocks the patcher install ([#31](https://github.com/LibreStatic/LibreWrist/issues/31)). |
| Android 12 | ✅ | Since 0.11.7. Before that, building Samsung Health+ failed on Android 12 ([#41](https://github.com/LibreStatic/LibreWrist/issues/41)). |
| Android 11 or older | ❌ | Not supported: the patcher needs Android 12 (API 31). |

Phone-side problems that do not depend on the Android version: Google Play Protect can block the
patcher install on some phones ([#31](https://github.com/LibreStatic/LibreWrist/issues/31)), and the alarm bridge follows each brand's clock app, so
clock apps that work differently need their own fix (Xiaomi Clock [#54](https://github.com/LibreStatic/LibreWrist/issues/54) [#57](https://github.com/LibreStatic/LibreWrist/issues/57), OnePlus Clock
[#78](https://github.com/LibreStatic/LibreWrist/issues/78)).

### Reported setups

These come from users, in [issues](https://github.com/LibreStatic/LibreWrist/issues) and
[discussions](https://github.com/LibreStatic/LibreWrist/discussions). The maintainer has not checked
them, except for the reference setup. Rows are grouped by One UI Watch version, newest first, then
by watch model. A blank cell means the feature was not reported. To add your setup, post it in
[discussion #16](https://github.com/LibreStatic/LibreWrist/discussions/16).

✅ works · ⚠️ works in part, or fixed and waiting for the reporter to confirm · ❌ does not work

| Watch | One UI Watch | Phone | ECG | BP | IHRN | Apnea | Bridge | Notes | Source |
|---|---|---|:-:|:-:|:-:|:-:|:-:|---|---|
| Galaxy Watch9 (China) | 9 | not given | ❌ | | | | | The phone's Health Monitor does not find the watch. The developer mode step also stopped; the patcher handles it since 0.15.5. Open. | [#35](https://github.com/LibreStatic/LibreWrist/issues/35) |
| Galaxy Watch8 Classic (SM-L500, Canada) | 9 | Galaxy Z Fold8 Ultra (Hong Kong) | ✅ | ✅ | | | | Kept working after the update from One UI 8 Watch, without patching again. | [#37](https://github.com/LibreStatic/LibreWrist/issues/37), [discussion #39](https://github.com/LibreStatic/LibreWrist/discussions/39) |
| Galaxy Watch8 (SM-L330) | 9 | not given | | | | | | Fresh install, "smooth as butter". Features not listed. | [discussion #39](https://github.com/LibreStatic/LibreWrist/discussions/39) |
| Galaxy Watch8 (SM-L330) | 9 | Pixel 8 Pro (Android 17) | | | | | | The patcher said Developer options were hidden and could not pair with the phone's Wireless debugging. Fixed in 0.15.43; awaiting confirmation. | [#77](https://github.com/LibreStatic/LibreWrist/issues/77) |
| Galaxy Watch8 (SM-L330, China) | 9 | Xiaomi 15 Ultra (HyperOS 4) | ✅ | | | | | At first the phone's Health Monitor did not find the watch. After the watch system update to L330ZCU2BZL4 it does, and the self-test passes. | [#111](https://github.com/LibreStatic/LibreWrist/issues/111) |
| Galaxy Watch Ultra 2 | 9 | Oppo Find X9 Ultra (ColorOS) | | | ✅ | ✅ | | "Everything is working", without listing ECG and BP. IHRN needed the app updates offered by the patcher. Apnea uses about 50 % of the battery a night. | [#26](https://github.com/LibreStatic/LibreWrist/issues/26), [discussion #28](https://github.com/LibreStatic/LibreWrist/discussions/28) |
| Galaxy Watch Ultra 2 | 9 | Unihertz Titan 2 (Android 16) | | | | | | Samsung keeps showing "session expired" after signing in again. Open. | [#50](https://github.com/LibreStatic/LibreWrist/issues/50) |
| Galaxy Watch7 (SM-L3100, China) | 9 | Xiaomi 15 (HyperOS 4) | ❌ | | | | | The phone's Health Monitor stopped finding the watch after a rebuild and a fresh install. A watch system update fixed the same symptom on a Watch8; not tried here yet. | [#111](https://github.com/LibreStatic/LibreWrist/issues/111) |
| Galaxy Watch (model not given) | 9 | not given | ✅ | ✅ | | | | ECG stopped after the update; a reinstall fixed it. A later build stopped ECG and BP again (BP calibration timed out at 25 %) until developer mode was turned on, which the patcher does since 0.15.5. Sleep data syncs. | [discussion #39](https://github.com/LibreStatic/LibreWrist/discussions/39), [#83](https://github.com/LibreStatic/LibreWrist/issues/83) |
| Galaxy Watch8 Classic (SM-L505U, US) | 8 (later Android 17) | Honor 600e | ✅ | ❌ | | | | Blood pressure calibration stops at 99 % with an SQI error. Open. | [#42](https://github.com/LibreStatic/LibreWrist/issues/42) |
| Galaxy Watch8 (SM-L320, 40 mm) | 8 | Galaxy A56 (One UI 8) | | | | ✅ | | The recording drew too much battery; fixed in 0.11.3. | [#27](https://github.com/LibreStatic/LibreWrist/issues/27) |
| Galaxy Watch Ultra (2025) | 8 | Galaxy S24 (One UI 9, Android 17) | ✅ | | | | | ECG syncs to the phone and exports as PDF, also with ADB and Wireless debugging off. BP, IHRN and apnea show up but were not tested yet (0.11.7). | [discussion #16](https://github.com/LibreStatic/LibreWrist/discussions/16) |
| Galaxy Watch Ultra (SM-L705F, UK) | 8 | Pixel 9 Pro (Android 17 beta) | ✅ | ❌ | | | | Blood pressure calibration stops at 99 % with an SQI error (0.15.38). Open. | [#103](https://github.com/LibreStatic/LibreWrist/issues/103) |
| Galaxy Watch7 (SM-L300) | 8 | Xiaomi 12 (HyperOS 3, Android 15) | | ✅ | | ✅ | | Overnight drain down to about 3.7 % an hour, and BP during an apnea recording, both since 0.11.3. Samsung Health+ syncs once its health data consent is on. | [#27](https://github.com/LibreStatic/LibreWrist/issues/27), [#44](https://github.com/LibreStatic/LibreWrist/issues/44), [#9](https://github.com/LibreStatic/LibreWrist/issues/9) |
| Galaxy Watch7 (44 mm) | 8 | Xiaomi 15 (HyperOS 4) | | | | | ⚠️ | The alarm rang 15 minutes early; fixed in 0.13.26. | [#54](https://github.com/LibreStatic/LibreWrist/issues/54) |
| Galaxy Watch7 (SM-L315U) | 8 | OnePlus 12 (ColorOS, China) | | | | | ⚠️ | Alarms from Google Clock ring on the watch; alarms from OnePlus Clock do not (it uses Live Updates). | [#78](https://github.com/LibreStatic/LibreWrist/issues/78) |
| Galaxy Watch7 | 8 | Realme 14 Pro+ 5G | ✅ | ✅ | | | | BP calibrated (0.9.3). | [discussion #16](https://github.com/LibreStatic/LibreWrist/discussions/16) |
| Galaxy Watch7 | 8 | Redmi Note 11 Pro 5G (MIUI, Android 13) | ❌ | ❌ | ❌ | ❌ | ❌ | Google Play Protect blocks the patcher install. Open. | [#34](https://github.com/LibreStatic/LibreWrist/issues/34), [#31](https://github.com/LibreStatic/LibreWrist/issues/31) |
| Galaxy Watch5 Pro (SM-R920) | 8 | Motorola razr fold | ✅ | ✅ | ✅ | ✅ | ✅ | Maintainer's reference setup. | [Reference setup](#requirements) |
| Galaxy Watch5 Pro | 8 | Realme RMX3851 | ❌ | ❌ | ❌ | ❌ | ❌ | Google Play Protect blocks the patcher install. Open. | [#31](https://github.com/LibreStatic/LibreWrist/issues/31) |
| Galaxy Watch4 Classic (SM-R890, China) | 8 | Xiaomi / Redmi | ✅ | ✅ | | | | BP calibration stuck at 0 %; fixed in 0.3.8. | [#2](https://github.com/LibreStatic/LibreWrist/issues/2) |
| Galaxy Watch8 (SM-L330, China) | not given | Xiaomi 17 Ultra (HyperOS 4, Android 17) | | | | | ⚠️ | Health Monitor installs and passes the self-test. The alarm rang 1 hour early; the reporter confirmed the fix on 0.14.2. Bedtime fix released in 0.15.36 (phone bridge 1.15, watch bridge 1.19); not reported on since. Alarms did not ring on the watch as of 0.15.37; fixed in 0.15.38 (phone bridge 1.16), and the reporter confirmed that the alarm works. | [#57](https://github.com/LibreStatic/LibreWrist/issues/57) |
| Galaxy Watch8 | not given | not given | | | | | | Setup completes, with Samsung Health+. Vascular load and antioxidant index do not work in Samsung Health+. | [#11](https://github.com/LibreStatic/LibreWrist/issues/11) |
| Galaxy Watch8 Classic | not given | Galaxy A73 | | | | | | Samsung Health+ did not show the watch as connected (see [#9](https://github.com/LibreStatic/LibreWrist/issues/9)). | [#24](https://github.com/LibreStatic/LibreWrist/issues/24) |
| Galaxy Watch Ultra 2025 LTE (SM-L705F, Saudi Arabia) | not given | Galaxy S26 Ultra (France) | ✅ | ✅ | | | | The Samsung Health+ sign-in works since a later patch. | [#19](https://github.com/LibreStatic/LibreWrist/issues/19), [#9](https://github.com/LibreStatic/LibreWrist/issues/9) |
| Galaxy Watch Ultra 2 | not given | OnePlus 13 (OxygenOS 16, Android 16) | | ✅ | | | | BP readings reach the phone's Health Monitor; copying them to Samsung Health+ is a feature request. | [#40](https://github.com/LibreStatic/LibreWrist/issues/40) |
| Galaxy Watch Ultra 2 | not given | Pixel 11 Pro XL | | | | | | "Working extremely well". Features not listed. | [#43](https://github.com/LibreStatic/LibreWrist/issues/43) |
| Galaxy Watch Ultra 2 | not given | Pixel 6 Pro | | | | | | Samsung Health+ asked for an account with the Local-only option; fixed in 0.13.11. | [#32](https://github.com/LibreStatic/LibreWrist/issues/32) |
| Galaxy Watch Ultra (1st generation) | not given | not given | | | ⚠️ | ⚠️ | | IHRN notified too often before LibreWrist's own IHRN adapter. Apnea said there was not enough data. | [#5](https://github.com/LibreStatic/LibreWrist/issues/5), [#13](https://github.com/LibreStatic/LibreWrist/issues/13) |
| Galaxy Watch7 | not given | Xiaomi 13 | | | | | | Setup went smoothly (0.9.0), with China mode. Features not listed. | [discussion #18](https://github.com/LibreStatic/LibreWrist/discussions/18) |
| Galaxy Watch7 (China) | not given | Xiaomi 14 Ultra (HyperOS, China) | | | | | ✅ | Health Monitor with a China-region Samsung account since 0.7.1. The Clock's "upcoming alarm" reminder rang the watch; fixed. | [#8](https://github.com/LibreStatic/LibreWrist/issues/8), [#10](https://github.com/LibreStatic/LibreWrist/issues/10) |
| Galaxy Watch7 (China) | not given | not given | | | | ❌ | | The watch records SpO2 but gives no apnea result, and does not last the night. Open. | [#55](https://github.com/LibreStatic/LibreWrist/issues/55) |
| Galaxy Watch7 | not given | Realme (with Health Connect) | | ✅ | | | | BP works. | [#40](https://github.com/LibreStatic/LibreWrist/issues/40) |
| Galaxy Watch7 | not given | phone with a Chinese system and SIM | | | | | | The Samsung Health+ fitness page went blank with a Chinese SIM. Closed. | [#53](https://github.com/LibreStatic/LibreWrist/issues/53) |
| not given | not given | Xiaomi 13T Pro (HyperOS, Android 16) | | | | | | Wireless debugging pairs, but the connection then fails. Open. | [#85](https://github.com/LibreStatic/LibreWrist/issues/85) |
| not given | not given | MIUI 13 (China, Android 12) | | | | | | The patcher could not build Samsung Health+; fixed in 0.11.7. | [#41](https://github.com/LibreStatic/LibreWrist/issues/41) |

[↑ Back to contents](#contents)

## Quick start video

Prefer watching to reading? This 90-second video shows the whole setup, step by step. The screens
use sample data. Click it to open the full-quality MP4.

[![LibreWrist quick start](docs/media/quick-start.gif)](docs/media/quick-start.mp4)

[↑ Back to contents](#contents)

## Getting started: the patcher app

The easiest way is **LibreWrist** (`patcher-app/`). This Android app does the whole job on the
phone itself; no PC is needed. Download the latest APK from the
[LibreWrist page](https://librewrist.librestatic.com/) or from
[Releases](https://github.com/LibreStatic/LibreWrist/releases), and install it on the phone. You can add
that page to your home screen and get the APK there again whenever you need it, without keeping the
patcher installed. **Export your signing key before you uninstall the patcher.**

Each release carries three APKs with the same version. Pick one:

- **`openshm-patcher-<version>-r<build>.apk`**: recommended for everyone. It declares no accessibility
  service; Tic, the guide, shows its tips and the next setup step inside the app and in its notification.
- **`openshm-patcher-noguide-<version>-r<build>.apk`**: only for phones that already have it. It is the
  same app as the recommended one under a separate package (`io.openshm.patcher.noguide`), kept so those
  installs keep updating from their own file. It does not upgrade the recommended build and declares no
  accessibility service either.
- **`openshm-patcher-guide-<version>-r<build>.apk`**: opt-in. A separate app (`io.openshm.patcher.guide`)
  with Tic's interactive guide on top of the same in-app steps: once you turn its accessibility service
  on in Android's settings, Tic points at what to tap in Settings and does the safe taps itself (never
  security confirmations or anything that deletes data). It only works on the screens LibreWrist opens
  for a setup step and can be turned off at any time. Because it declares an accessibility service,
  Play Protect may block it on some phones, and Android 13+ may grey its switch out until you choose
  **Allow restricted settings** in its App info (⋮ menu).

Each of the three updates itself only from its own file.

The app guides you through these steps:

1. **Pairing**: the stock Galaxy Wearable pairing, then a Wireless debugging (ADB) pairing with the
   watch.
2. **Inputs**: getting the official APKs (from APKMirror, a file, or pulled from your own watch or
   phone). Each one is checked against the hashes in the catalogue.
3. **Build**: patching, signing and verifying up to six APKs (Health Monitor and Samsung Health+ are optional) with a key that is created on, and stays on,
   your phone:
   - SHM for the phone and for the watch;
   - the phone and watch bridges;
   - the Alarm app fork;
   - **Samsung Health+**, optional and on by default (see below).
4. **Install on the phone**: installing the apps and granting their permissions.
5. **Install on the watch**: installing the apps over Wi-Fi, granting their permissions, turning on
   Health Platform developer mode, and turning off the stock watch SHM. Nothing is uninstalled.
6. **Self-test**: automatic checks, followed by a few questions about what you see on the devices.

The patches come from a **signed catalogue** (`catalogue/`), and the app can update it from this
repository. The catalogue is data only: the app checks its ECDSA signature and never runs code from
it.

Export the signing key from the app after the first build (the export and import forms open as
dialogs; the app also offers an automatic backup right after the first build). A copy in your Google
account (Google Play services Block Store, end-to-end encrypted when the phone has a screen lock) is
**optional**: the done screen asks once, and the **Signing key** screen has a switch that also
deletes it. When the phone has no key, for example after a reinstall, the app restores your Google
account copy by itself; if the account cannot be checked, it asks before creating a new key.
Upgrading the installed apps without losing data requires the **same key and the same package
prefix** (the prefix moves to a new phone with Android's backup; the key never does).

**Privacy:** the patcher has no account, analytics or crash reporting. It contacts GitHub (catalogue
and app updates, each with a switch in **Settings**), the APK sites only in the guided browser you
open, and Google Play services only for the key copy you allow. Device logs record only after you tap
Start, leave health data out by default, and are reviewed (with personal details hidden) before you
save them. See [docs/privacy.md](docs/privacy.md) for every stored item, every key copy and every
connection.

[↑ Back to contents](#contents)

## Walkthrough

This section shows the patcher step by step, from the first screen to the end. The screenshots come
from an emulator with **made-up data**: the addresses, versions, sizes and package prefix are
examples, so your screens will show your own values.

### 1. Welcome

Open LibreWrist. **What will change on my devices?** lists every app that will be installed on
the phone and on the watch, and what each one is allowed to do. Tap **Get started**.

<p>
  <img src="docs/images/walkthrough/01-welcome.png" width="260" alt="Welcome screen">
  <img src="docs/images/walkthrough/02-what-will-change.png" width="260" alt="What will change sheet">
</p>

### 2. Pick your watch

Choose the Wear OS version of your watch. If the watch is already reachable, the patcher checks the
version for you. This decides which official apps you need: Health Monitor, plus the Alarm app on
Wear OS 5 or newer.

<img src="docs/images/walkthrough/03-watch-profile.png" width="260" alt="Watch profile">

### 3. Pair the watch with Galaxy Wearable

Pair the watch the usual way, with Galaxy Wearable and the watch plugin from the Play Store. All
three checks must be ticked before you continue. If pairing fails, **Trouble pairing?** has the
known fixes.

<img src="docs/images/walkthrough/04-wearable-pairing.png" width="260" alt="Galaxy Wearable pairing">

### 4. Connect to the watch over Wi-Fi

The patcher installs apps on the watch over Wireless debugging. Put the phone and the watch on the
same Wi-Fi network, then follow the guide on screen:

1. On the watch, open **Settings → About watch → Software information**.
2. Tap **Software version** until developer mode turns on.
3. In **Developer options**, turn on **Wireless debugging**, allow it, then choose **Pair new
   device**.

The patcher finds the watch on the network by itself. Type the 6-digit code shown on the watch and
tap **Pair**.

The patcher connects to the watch only while a step needs it, and disconnects when the step is done
or after 15 minutes without activity (it never changes your Wireless debugging settings). The watch
and this phone each get their own LibreWrist key. **Settings → Devices** shows both devices, whether
they are connected, what the connection is used for, and the key fingerprint as Android shows it
under *Paired devices*. From there you can disconnect, forget a device on this phone, or see how to
remove LibreWrist's access on the device itself (only the device can do that).

<p>
  <img src="docs/images/walkthrough/05-watch-adb-pairing.png" width="260" alt="Connect to the watch">
  <img src="docs/images/walkthrough/06-wireless-debugging-guide.png" width="260" alt="Wireless debugging guide">
  <img src="docs/images/walkthrough/08-pairing-code.png" width="260" alt="Pairing code entered">
</p>

### 5. Bring the official apps

You get the official Samsung APKs yourself; the patcher never ships them. For each app, either:

- tap **Open on APKMirror**, and a guided browser shows which variant to pick (APK, not bundle,
  `nodpi`) and catches the download;
- or, from the menu next to that button, pick a file you already have, or pull the app from your
  own watch or phone.

Every file is checked against the catalogue's checksum. Continue unlocks once all of them match.

<p>
  <img src="docs/images/walkthrough/09-official-apps.png" width="260" alt="Official apps">
  <img src="docs/images/walkthrough/10-guided-download.png" width="260" alt="Guided download">
</p>

### 6. Review the patches and build

The required patches are locked; the others can be switched off. The defaults are recommended. Tap
**Build**. The build runs in the background with a notification, so you can leave the app. When it
finishes, every selected app is patched and signed with your own key. The app then offers to back
up that key: **do it**, because you will need it for future updates. A copy also goes to your Google
account when Google Play services is available.

Later builds only patch again the apps whose inputs or patches changed. The others are reused, and
**Built and signed** marks them as *Unchanged*.

<p>
  <img src="docs/images/walkthrough/11-patches.png" width="260" alt="Patches">
  <img src="docs/images/walkthrough/12-building.png" width="260" alt="Building">
  <img src="docs/images/walkthrough/13-built.png" width="260" alt="Built and signed">
</p>

### 7. Install on the phone

Tap **Start installing** and confirm each Android install prompt. The patcher then checks the
permissions each app needs. Any missing one has an **Open settings** button, where you switch it on
yourself.

Open the patched Samsung Health Monitor once and finish its setup.

<p>
  <img src="docs/images/walkthrough/14-install-phone.png" width="260" alt="Install on the phone">
  <img src="docs/images/walkthrough/15-phone-access.png" width="260" alt="Phone permissions">
</p>

#### The easy way: let the patcher grant everything (Wireless debugging on this phone)

Some permissions are hard to find in Settings, and on Android 13 or newer some of them are blocked
as *restricted settings*. The patcher can switch them all on for you. To do that, it connects to
**this same phone** through Wireless debugging, a built-in Android developer feature.

This sounds technical, but it is a one-time setup of a few taps. Read the whole list once before
you start, because you will move between the patcher, Settings and the notification panel.

> You need Wi-Fi for this: any network works, even without internet. Mobile data is not enough.
> Nothing here changes your data, and you can turn Wireless debugging and Developer options off
> again when you are done.

**Step A: tap the button in the patcher.** Scroll down to **Grant everything at once** and tap
**Grant everything with Wireless debugging**. The card shows the steps that follow. The patcher
keeps waiting in the background and opens Developer options for you. If they are not on yet, do
step B first.

<img src="docs/images/walkthrough/14a-phone-adb-offer.png" width="260" alt="Grant everything with Wireless debugging">

**Step B: turn on Developer options** (only the first time).

1. Open **Settings → About phone**. On some phones it is under *Settings → System → About phone*.
2. Scroll to the bottom and tap **Build number** seven times in a row. On some phones it is inside
   *Software information*.
3. After a few taps Android counts down (*"You are now 1 step away from being a developer"*).
   If you have a screen lock, it asks for your PIN at the end. Then it says *"You are now a
   developer!"*.

<p>
  <img src="docs/images/walkthrough/14b-phone-build-number.png" width="260" alt="Build number in About phone">
  <img src="docs/images/walkthrough/14c-phone-developer-toast.png" width="260" alt="Developer countdown">
</p>

**Step C: turn on Wireless debugging.**

1. Go to **Settings → System → Developer options**. The patcher normally opens it for you, scrolled
   to the right place.
2. Find **Wireless debugging** in the *Debugging* section and tap its **name**, not only the
   switch, to open its page.
3. Turn on **Use wireless debugging**. Android asks *"Allow wireless debugging on this network?"*:
   tap **Allow**.

<p>
  <img src="docs/images/walkthrough/14d-phone-developer-options.png" width="260" alt="Developer options">
  <img src="docs/images/walkthrough/14e-phone-allow-network.png" width="260" alt="Allow wireless debugging on this network">
</p>

**Step D: get a pairing code.** On the Wireless debugging page, tap **Pair device with pairing
code**. Android shows a six-digit **Wi-Fi pairing code**. Leave this window open: closing it cancels
the code.

<p>
  <img src="docs/images/walkthrough/14f-phone-wireless-debugging.png" width="260" alt="Wireless debugging page">
  <img src="docs/images/walkthrough/14g-phone-pairing-code.png" width="260" alt="Wi-Fi pairing code">
</p>

**Step E: give the code to the patcher.** Without closing the code window:

1. Swipe down from the top of the screen to open the notification panel.
2. Find the LibreWrist notification **Enter the pairing code** and tap **Enter code**.
3. Type the six digits shown on the code window and tap the send arrow.

You can also go back to the patcher and type the code there, but the notification is easier,
because it keeps the code window on screen.

<p>
  <img src="docs/images/walkthrough/14h-phone-notification.png" width="260" alt="Enter the pairing code notification">
  <img src="docs/images/walkthrough/14i-phone-notification-code.png" width="260" alt="Typing the code in the notification">
</p>

**Step F: done.** The code window closes by itself. The patcher connects and switches on every
missing permission. Go back to the patcher: it shows **All set** and the permission list turns
green. *LibreWrist* now appears under **Paired devices** in Wireless debugging. The pairing is
remembered, so next time the patcher reconnects without a new code, as long as Wireless debugging is
on.

<img src="docs/images/walkthrough/14j-phone-adb-done.png" width="260" alt="Pairing done">

**If something goes wrong:**

- *The notification never asks for a code*: check that Wireless debugging is on and that the phone
  is on Wi-Fi. Also check that notifications are allowed for LibreWrist.
- *"Wrong code"*: codes expire when the window closes. Tap **Pair device with pairing code**
  again and use the new code.
- *Wireless debugging turns itself off*: Android turns it off when you change Wi-Fi networks. Turn
  it on again; you will not need a new code.

### 8. Install on the watch

The watch apps are installed over Wi-Fi, in order: Health Monitor, the bridge, then phone alarms.
Their permissions are granted automatically. Then:

- **Health Platform developer mode**: tap **Turn it on for me** and keep the watch unlocked and
  nearby; or do it by hand, as shown on screen. Without it, the watch will not take ECG
  measurements with the patched app.
- **Earlier copies**: watch bridge and alarm copies left by an earlier package prefix are removed
  first, since they would compete with the current bridge for the link. The phone install step does
  the same with the phone bridge and with Samsung Health+ copies left by an earlier prefix, which
  are duplicates of the current one (Android asks you to confirm each uninstall). The stock Samsung
  Health is never touched.
- **Phone bridge link**: the bridge is registered as a companion app of the phone on the watch, so
  it stays connected without an ongoing notification.
- **Turn off the stock app**: the stock Health Monitor is disabled, not uninstalled, so it does not
  compete with the patched one for the sensor. Apps that are already off are marked as done.

<p>
  <img src="docs/images/walkthrough/16-install-watch.png" width="260" alt="Install on the watch">
  <img src="docs/images/walkthrough/17-developer-mode.png" width="260" alt="Health Platform developer mode">
  <img src="docs/images/walkthrough/18-disable-stock.png" width="260" alt="Turn off the stock app">
</p>

### 9. Self-test

The patcher runs these checks:

- it confirms what is installed on both devices, with which signature;
- it confirms that permissions are granted;
- it checks that no copy of our apps from an earlier package prefix is left on either device;
- it checks that the bridge link between the phone and the watch is up;
- it checks that watch settings from Galaxy Wearable can reach the watch, when Galaxy Wearable's watch plugin is
  installed, and can repair it.

It then asks you a few questions about what you see on the devices. When every check passes, you
are done. **Share report** produces a report with versions and results only, which is useful if
something fails.

<p>
  <img src="docs/images/walkthrough/19-self-test.png" width="260" alt="Self-test">
  <img src="docs/images/walkthrough/20-all-set.png" width="260" alt="All set">
</p>

### 10. Home

From then on, the app opens on **Home**. It shows:

- the state of the last test, with **Test again**;
- the apps you built;
- an update card when a newer catalogue supports newer official apps.

Each app row has two buttons:

- **Rebuild** (*Change patches and rebuild*) opens the patches focused on that app, then runs a
  normal build. Apps that did not change are reused, and the install steps only cover the apps that
  were built again.
- **Restore** removes only that app. For the watch Health Monitor, it also turns the stock app back
  on and resets the watch settings the patcher changed.

**Restore watch** in the Home menu undoes only the watch side. A restored app leaves Home until you
install it again.

<img src="docs/images/walkthrough/21-home.png" width="260" alt="Home">

#### Updates of the patcher itself

Release builds of the patcher look for a newer official release on GitHub when they start and about
every 12 hours in the background. When there is one, the app shows an update dialog (and a
notification if the background check found it first); tapping **Update** downloads the APK, checks
its SHA-256 against the release's `SHA256SUMS`, checks that it is this app signed with the same key,
and then asks Android to install it. The app closes while it updates; open it again afterwards. Only
official releases signed with the same key can update the app. The `noguide` and `guide` builds look for
their own `openshm-patcher-noguide-…` and `openshm-patcher-guide-…` files in the same release.

GitHub is asked at most once an hour; in between, the app offers the last build it found each time
it opens. **Later** shows it again on the next opening; ticking **Don't show this version again**
hides that build (dialog and notification) until a newer one comes out. **Check now** always shows it.

To turn this off, open **Settings** (the gear on the first screen, or the Home menu) and switch off
**Check for updates automatically**; that stops both the startup check and the background one.
**Check now** in the same screen still works. Local builds without an update repository never check.

#### Device logs

When a paired watch answers over ADB, Welcome and All set show a **View device logs** link. Opening
it records nothing: tap **Start recording** to stream logcat from the watch and from the phone
(through the phone's own Wireless debugging), filtered to the patched apps and the system lines that
name them. A recording lasts 30 minutes (**+30 min** adds time, up to 4 hours); the screen and an
ongoing notification show the time left, and **Stop** ends it at once. Health data is left out unless
you turn on **Include health data** first. **Export** shows a review with a preview, hides personal
details (package prefix, addresses, serials, e-mail addresses, codes, notification texts, Bluetooth
device names) by default, and writes both logs into one `.txt` file, handy for bug reports. Logs are
deleted by a background job about 24 hours after the recording stops, even if the app is not opened
again, or at once with **Delete logs**. Each tab shows whether its device is connected; tap the
broken link icon for help, and it reconnects by itself once the device shows up on the network again.

#### Undo all changes

Welcome, All set and the Home menu offer **Undo all changes**.
It looks for every LibreWrist app on both devices (under the current package prefix and any earlier one
it finds) and only acts on what is actually there:

- on the watch, it removes the bridge's companion association, uninstalls our apps, turns the stock
  Health Monitor back on if it was disabled, and restores `doze_always_on` to 1 if it reads 0;
- on the phone, it uninstalls our apps (Android asks you to confirm each one).

System apps are never touched, and one failing step does not stop the rest. An unreachable watch can
be retried or skipped; the result is then marked as partial. After a complete revert the package
prefix is unlocked and the stored builds are cleared. The last step offers to uninstall LibreWrist
Patcher itself.

### Optional apps

The catalogue declares the apps (`apps` in `catalogue/catalogue.json`, with their texts and icons), so the list
below follows it. On the **Official apps** step each optional app has its own switch, all on by default (opt-out):

- **Samsung Health Monitor** (phone and watch together, one switch);
- **Bridge** (our phone and watch apps that send notifications, calls and alarms to the watch, one switch);
- **Phone alarms on the watch** (on Wear OS 5 and newer, the phone-alarm fork). It needs the Bridge: switching
  the Bridge off switches it off too, and switching it on switches the Bridge on;
- **Samsung Health+** (below).

With Health Monitor off, the Health Platform developer-mode and stock-app steps are
passed over, since they only matter for it.

#### Samsung Health+

The Samsung Health switch adds **Samsung Health** as an extra input. The patcher
builds it as **Samsung Health+**: renamed to `<prefix>.shealth` and signed with your key, so it
installs **next to** the stock Samsung Health from the Play Store instead of replacing it.

- The watch only trusts the Samsung-signed phone app, so the **stock app stays** and keeps syncing
  the watch and uploading to the Samsung cloud.
- Samsung Health+ signs in to the same Samsung account, downloads the history, and unlocks the
  phone-side features hidden on non-Samsung phones (for example the Energy Score tile).
- **Turn on its health data consent.** Samsung keeps the health data consents per app, so
  Samsung Health+ does not inherit the ones given in the stock app. Until **Settings → Privacy →
  Consent to the processing of health and wellness data** is on in Samsung Health+, it never syncs
  with the Samsung cloud: **Settings → Sync with Samsung account** shows "No sync history", and the
  home banner only says the data has not synced for some days. Turn on the cycle tracking and
  medication consents too if you use those features.
- **Let the Samsung apps start in the background.** New data reaches Samsung Health+ through the
  cloud: the stock app uploads it within minutes, and the server then pushes a sync request to
  Samsung Health+, which downloads it. Both steps need the apps to be allowed to start in the
  background. On Xiaomi phones (HyperOS/MIUI) that is off by default and comes back off: allow it in
  **Security → Autostart** (on HyperOS 3, *Autoinicio en segundo plano* / background autostart) for
  Samsung Health, Samsung Health+, Galaxy Wearable, the Galaxy Watch plugin, Health Monitor and SHM
  Bridge, and set their battery saver to *No restrictions*. With that, a step count taken on a
  Galaxy Watch7 reached Samsung Health+ about one minute later.
- It reads the sleep apnea status and the BP measurement flag from the patched Health Monitor, so
  the Sleep apnea card shows up under Sleep. This only works because both apps are signed with your
  key.
- Its patches appear on the patches step. Optional ones add a launcher badge (also available for
  SHM) and a local-only mode, which is off by default.

Turn the switch off if you do not want it. On a PC, `scripts/build_shealth.sh` builds the same target.

### What to expect when you are done

- **On the watch**, the patched Samsung Health Monitor replaces the stock one in the app list. It
  offers ECG and blood pressure, including the BP calibration. Irregular heart rhythm notifications
  can be turned on from the phone app.
- **Sleep apnea** is available in every country (its patches are on by default and can be switched
  off together on the patches step). The phone app shows a **Sleep** tab, where the
  apnea setup starts; after that the watch records the blood oxygen level while you sleep. While
  recording, the red and infrared sensor LEDs stay on all night, so expect more battery use.
- **On the phone**, Samsung Health Monitor finds the watch as a compatible device. Readings taken
  on the watch appear there and can be exported as PDF.
- **The bridge** sends phone notifications, incoming calls (answer or decline from the watch) and
  phone alarms to the watch over Bluetooth, with no Samsung phone involved. After installing it, the
  patcher associates the phone with the watch bridge in the watch's Companion Device Manager, so the
  link stays alive (also in Doze and power saving) **without a permanent notification**. Without the
  association it falls back to a foreground service with a "Phone connection" notification, which
  has its own channel so you can hide it without muting alarms or calls.
- **Phone alarms** ringing on the watch can be snoozed or dismissed with a double pinch, if the
  quick action is on in the watch's alarm settings.
- Nothing stock was uninstalled. Galaxy Wearable keeps managing the watch as before.

### How to check that it works

1. **ECG**:
   - On the watch, open Samsung Health Monitor, choose **ECG**, rest your arm on a table and hold a
     fingertip on the top button for 30 seconds.
   - The watch shows a result (for example *Sinus rhythm*). Within a minute, the same reading shows
     up in Samsung Health Monitor on the phone.
2. **Blood pressure**:
   - In the phone app, start a calibration with a cuff monitor, taking three readings. The watch
     completes the calibration.
   - After that, measure from the watch. The result syncs to the phone the same way as ECG.
3. **Sleep apnea**:
   - In the phone app, open the **Sleep** tab and finish the sleep apnea setup.
   - Sleep with the watch on. Nights shorter than 1 hour are ignored, and a result needs about 3
     hours. After you wake up, the result shows up in the phone app.
4. **Bridge**:
   - Send yourself a message, or call the phone: the notification or the call shows on the watch.
   - Set an alarm on the phone a couple of minutes ahead: it rings on the watch. With the watch on
     your wrist, a double pinch snoozes or dismisses it.
5. **If something does not arrive**, run **Test again** from Home and share the report. Most
   problems are one of these:
   - Health Platform developer mode turned off on the watch;
   - a missing permission;
   - the watch disconnected from Galaxy Wearable;
   - "No compatible watch found" in the phone's Health Monitor while the watch is connected: install any
     pending system update on the watch, then test again. This solved it for one user ([#111](https://github.com/LibreStatic/LibreWrist/issues/111)).

[↑ Back to contents](#contents)

## Known issues

These come from user reports. Each one links to its GitHub issue, where progress is tracked.

:mag: under investigation · :construction: fix in progress · :hourglass_flowing_sand: fix released, waiting for user confirmation

If you are affected, a device log helps most: turn on wireless debugging on the phone and the
watch, open the patcher, tap **View device logs** at the bottom of the welcome screen, tap **Start
recording**, reproduce the problem, then tap **Export .txt**. Attach the file to the issue.

- :construction: **Samsung Health+ is very slow to get new data, and some of it can go missing** ([#9](https://github.com/LibreStatic/LibreWrist/issues/9))
  - **Cause:** Samsung Health+ has no direct link to the watch. The stock Samsung Health uploads the watch data to the Samsung cloud, and Samsung Health+ downloads it from there. That round trip can take more than a day, and a sync that stops halfway or clashes with data Samsung Health+ already has loses part of the data.
  - **Status:** confirmed. A more reliable sync is in progress.
  - **Workaround:** the stock Samsung Health app has the up-to-date data. Samsung Health Monitor (ECG, blood pressure, IHRN, sleep apnea) is not affected, because it syncs straight from the watch.
  - **Note:** if Samsung Health+ never syncs at all (**Settings → Sync with Samsung account** says "No sync history"), its own health data consent is off, and it skips every sync on purpose (`Withdrawn to shd` in the log). Turn on **Settings → Privacy → Consent to the processing of health and wellness data** in Samsung Health+, then tap **Sync**. On Xiaomi phones, also allow background autostart for the Samsung apps (see [Samsung Health+](#samsung-health)).
- :mag: **Several smaller Samsung Health Monitor problems on the watch** ([#13](https://github.com/LibreStatic/LibreWrist/issues/13))
  - :hourglass_flowing_sand: **Sleep apnea tracking drains the battery, and the sensor light stays on after waking up.** Since 0.10.4 the overnight recording held the watch awake, and 0.10.9 and 0.10.10 renewed that hold for every sensor sample (about three times the battery use). Health Monitor also did not always tell the recording to end. 0.10.11 no longer holds the watch awake while the sensor sends data, and 0.10.12 ends the recording when Health Monitor reads the night's data (or after 12 hours, or 10 minutes without a sleep session). Rebuild and install the watch Health Monitor with 0.10.12. An affected user still needs to report that the battery is back to normal and that nights still count.
  - :hourglass_flowing_sand: **A daily "Health Monitor" notification on the watch that cannot be dismissed.** The sleep apnea service posted it. Since 0.10.4 it shows no notification when the patcher granted the battery optimization exemption, and a low-importance "Sleep apnea" one otherwise. An affected user still needs to report that it is gone.
  - :mag: **ECG readings sometimes fail.** A single brief loss of finger contact cancelled the reading; 0.10.0 ignores such short blips, but the reporter still sees occasional failures. A device log of a failed reading helps.
  - :mag: **The heart rate shown during an ECG jumps a lot.** Since 0.10.0 the device log records the beat timing during an ECG, so the jumps can be traced. A dirty, wet or scratched sensor can also cause this.
- :hourglass_flowing_sand: **Google Play Protect blocks the installation** ([#31](https://github.com/LibreStatic/LibreWrist/issues/31))
  - :hourglass_flowing_sand: **Blocked with "This app may request access to sensitive data".** In some countries Play Protect blocks apps installed outside the store that declare an accessibility service, and LibreWrist declared one for its optional interactive guide. Confirmed. Since 0.13.9 the default APK and `openshm-patcher-noguide-….apk` declare no accessibility service: the guided setup works from LibreWrist's own screens and notifications. The interactive guide is in a separate, opt-in `openshm-patcher-guide-….apk`, which still declares the service and may still be blocked. An affected user still needs to report that the 0.13.9 default APK installs.
  - :mag: **Blocked with "Harmful app blocked".** Play Protect flagged the release files from 0.10.10 on. Confirmed on a clean device. The flag was tied to the published files, not to anything the app does on the phone. The 0.13.9 default APK, which declares no accessibility service, installs and passes a forced Play Protect scan on the maintainer's phone, but the reporter's Realme phone still blocked `openshm-patcher-noguide-0.13.11-r77.apk` with this message. A report with the latest release is pending.
  - **Workaround:** install the APK from a PC over ADB with **Verify apps over USB** turned off in Developer options; Play Protect stays on for everything else.
- :hourglass_flowing_sand: **Samsung Health+ 7.2.0.041 asks for a Samsung Account even with the Local-only option** ([#32](https://github.com/LibreStatic/LibreWrist/issues/32))
  - **Cause:** this version checks for an account in more places during first-run setup. The Local-only patch only covered the first one. Without an account, setup shows the sign-in screen again after **Start**, closes with "Server error occurred (0x2F#131072)", or keeps spinning. Reproduced on an emulator.
  - **Status:** confirmed. Fixed in 0.13.11, which covers each of those checks and was tested from first-run setup to the dashboard with no account. Rebuild Samsung Health+ with the Local-only option on. An affected user still needs to report that setup now finishes.
- :mag: **Blood pressure calibration stops at 99 % with an SQI error on the Galaxy Watch8 Classic** ([#42](https://github.com/LibreStatic/LibreWrist/issues/42))
  - **Cause:** confirmed in part. During blood pressure calibration the watch marks every green reading as unusable, while red and infrared work, so Samsung's calibration rejects the signal. The green light itself works: the 0.14.0 **Settings → Developer options → Test green light** read it normally on the 25 Hz sensor. 0.14.1 adds tests for the 100 Hz sensor that blood pressure uses, alone and together with the 25 Hz one, and keeps the watch awake during the test; their results are pending.
  - **Workaround:** restart the watch. It fixed the same green light failure for a user with a Galaxy Watch Ultra; it has not been reported on the Watch8 Classic yet.
- :mag: **The stock Samsung Health keeps showing "Session expired" after signing in again** ([#50](https://github.com/LibreStatic/LibreWrist/issues/50))
  - **Status:** not confirmed yet. The log shows that Samsung's server rejects the saved session of the stock app. The suspected cause is that the stock app and Samsung Health+ use the same account and replace each other's session. A test with Samsung Health+ signed out is pending.
- :mag: **Sleep apnea tracking gives no result and drains the battery on a China-version Galaxy Watch7** ([#55](https://github.com/LibreStatic/LibreWrist/issues/55))
  - **Status:** not confirmed yet. The watch records SpO2 but shows no apnea analysis, and does not last the night on a full charge. A device log of such a night is needed.
- :mag: **Samsung Health+ starts the Vitals baseline from zero after a reinstall** ([#73](https://github.com/LibreStatic/LibreWrist/issues/73))
  - **Status:** not confirmed yet. After Samsung Health+ is rebuilt or installed again, the 7-night Vitals baseline does not count the nights that were already synced, so it needs 7 new nights. The reporter got the past nights counted in a local build that also adds the synced history of the past 28 days to the baseline.
- :hourglass_flowing_sand: **On Android 17 the patcher says Developer options are hidden and cannot pair with this phone's Wireless debugging** ([#77](https://github.com/LibreStatic/LibreWrist/issues/77))
  - **Cause:** Android 17 can report that Developer options are off even when they are on. The patcher then opened About phone instead of Wireless debugging.
  - **Status:** confirmed. Fixed in 0.15.43, which no longer relies on that setting on Android 17. The reporter paired a Pixel 8 Pro with a local build of the fix; an affected user still needs to report that the released version works.
- :mag: **On Xiaomi HyperOS (Android 16) this phone's Wireless debugging pairs, but the connection then fails** ([#85](https://github.com/LibreStatic/LibreWrist/issues/85))
  - **Status:** not confirmed yet. Pairing succeeds and LibreWrist is listed under **Paired devices**, but after about 15 seconds the patcher reports "The Wireless debugging connect service was not found": the phone does not announce the connection service where the patcher looks for it. The reporter got it working in a local build that also accepts the connection port by hand.
  - **Workaround:** none known in the released app.
- :mag: **Blood pressure calibration stops at 99 % with an SQI error on the Galaxy Watch Ultra** ([#103](https://github.com/LibreStatic/LibreWrist/issues/103))
  - **Status:** not confirmed yet. Unlike in [#42](https://github.com/LibreStatic/LibreWrist/issues/42), the watch marks the green readings as valid, but the pulse in them is very weak. Whether that is why Samsung's calibration rejects the signal is not known yet.
- :mag: **Samsung Health+ setup stops with "0x2F#1048576" after signing in, with a mainland China SIM and a non-China account** ([#108](https://github.com/LibreStatic/LibreWrist/issues/108))
  - **Status:** not confirmed yet. The reporter's log suggests that Samsung Health+ sets the country from the SIM before the sign-in and does not update it afterwards.
  - **Workaround:** force-stop Samsung Health+ and open it again. Setup then finished for the reporter.

[↑ Back to contents](#contents)

## How it works

1. The watch is paired with the phone through the stock Galaxy Wearable flow, which creates the GMS
   Data Layer between them.
2. Both patched SHM apps share one package (`com.samsung.android.shealthmonitors`) and one signing
   certificate. GMS needs both to deliver messages between the two apps.
3. On the watch, our ECG, BP and SpO2 adapters stand in for the privileged sensors. They talk to
   the Health Tracking service through a clean-room client
   ([protocol](docs/health-tracking-protocol.md)), which the service only accepts while Health
   Platform developer mode is on.
4. The bridge talks to the watch directly over RFCOMM, phone ⇄ watch.

Everything runs on the two devices. Details are in [docs/architecture.md](docs/architecture.md).

[↑ Back to contents](#contents)

## Repository layout

| Path | What it is |
|---|---|
| `patcher-app/` | The LibreWrist Android app, a Gradle build with three modules: `:engine` (pure JVM patch engine), `:adb` (ADB client) and `:app` (Compose UI). Third-party licences are in [patcher-app/THIRD_PARTY.md](patcher-app/THIRD_PARTY.md). |
| `catalogue/` | The signed patch catalogue. `catalogue.json` describes the inputs, profiles and patterns as data; `catalogue.json.sig` and `catalogue.pub` are its signature and public key. Details in [docs/patches.md](docs/patches.md). |
| `superpatcher/`, `scripts/superpatcher.py` | The Python patch engine. It interprets the same catalogue as the app. |
| `watch-mod/` | Our own code injected into the watch SHM: the ECG, BP and SpO2 adapters, the Health Tracking client and the vendor overrides. |
| `phone-mod/` | Our own code injected into the phone SHM: the module that writes new blood pressure readings to Health Connect. |
| `shm-bridge/` | Our own bridge apps (phone ⇄ watch over direct RFCOMM) and the fork of the watch Alarm app. |
| `scripts/` | The PC build (`build_all.sh`, `build_shm_*.sh`, `build_shealth.sh`, `fetch_deps.sh`), catalogue tooling (`catalogue.py`), and shared helpers in `scripts/lib/`. |
| `site/`, `push/` | The [landing page](https://librewrist.librestatic.com/) and its [release notifications](push/README.md). |
| `apks/` | Where the official input APKs go for PC builds. They are not versioned; see [apks/README.md](apks/README.md) and `apks/inputs.json`. |
| `docs/` | [Architecture](docs/architecture.md), [installation runbook](docs/installation.md), [patches](docs/patches.md), [Health Tracking client](docs/health-sdk.md) and [protocol](docs/health-tracking-protocol.md), [SpO2 adapter](docs/spo2-adapter.md), the sensor datasheets ([ECG](docs/ecg-calibration.md), [BP calibration](docs/bp-calibration.md), [SpO2](docs/spo2-calibration.md)), plus research notes on Samsung Health ([phone survey](docs/samsung-health-survey.md), [watch survey](docs/shealth-watch-survey.md)). |

[↑ Back to contents](#contents)

## Building on a PC

The original shell pipeline is still available, and it produces the same five APKs:

```bash
scripts/fetch_deps.sh                 # apktool into third_party/
# copy the official APKs into apks/ with the names listed in apks/SHA256SUMS
PKG_PREFIX=com.example scripts/build_all.sh
```

All configuration lives in [`config.env`](config.env) and can be overridden through environment
variables: package prefix, SDK, keystore and directories. Our source code uses the package
placeholder `shminterop`, and builds rewrite it to the chosen `PKG_PREFIX`. Manual installation with
ADB, pairing, and known gotchas are covered in [docs/installation.md](docs/installation.md).

### Building the patcher app

The launcher `patcher-app/gradlew` is a jar-free script, since the repository carries no jars. Run
it with a JDK 17 and the Android SDK:

```bash
JAVA_HOME=/path/to/jdk17 patcher-app/gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug
```

Builds are signed with `patcher.p12` and `patcher.pass` from `OPENSHM_KEYS_DIR` (key alias
`PATCHER_KEY_ALIAS`, default `patcher`). Without them, builds fall back to the SDK debug key. The
published releases are built by `.github/workflows/patcher-release.yml` and signed with the
LibreStatic release key. `-PnoGuide` (or `PATCHER_NO_GUIDE=1`) builds the `io.openshm.patcher.noguide`
package, which existing installs of the former build without the guide update from. `-Pguide` (or
`PATCHER_GUIDE=1`) builds the opt-in `io.openshm.patcher.guide` package, the only one that compiles
`patcher-app/app/src/guide` and declares Tic's accessibility service; the two flags cannot be combined.
The workflow publishes all three. The default and `noguide` builds declare no accessibility service.

### Verifying a release

Every release lists the SHA-256 of the three APKs in `SHA256SUMS`. All three are signed with the
LibreStatic release key, whose certificate SHA-256 digest is:

```
db369d992e2c3bc29fa2e0b7441e0d9cb9ddef1c9031afac8376a0a605b136bd
```

Check a downloaded APK with `sha256sum -c SHA256SUMS --ignore-missing` and
`apksigner verify --print-certs <apk>`. The release workflow refuses to publish APKs signed with
any other certificate, and the app only accepts self-updates signed like the installed copy.

[↑ Back to contents](#contents)

## Tests

```bash
python3 -m unittest discover -s superpatcher -p 'test_*.py'
python3 -m unittest discover -s scripts -p 'test_*.py'
shm-bridge/watch/test/run-tests.sh
watch-mod/test/run-tests.sh
phone-mod/test/run-tests.sh
node --test push/test/*.test.mjs
python3 scripts/catalogue.py check && python3 scripts/catalogue.py verify
JAVA_HOME=/path/to/jdk17 patcher-app/gradlew :engine:test :adb:testDebugUnitTest :app:testDebugUnitTest
```

`.github/workflows/ci.yml` runs all of these on every pull request and on pushes to branches other
than `main`, plus a debug build of both variants and a check of the permissions and exported
components of the release manifests and the bridge APKs against `patcher-app/manifest-baseline/`
(`scripts/apk_manifest_inventory.py`). It uses no secrets. The release workflow runs the same Gradle
tests before it builds. Supply-chain rules and the remaining risks are listed in
[AGENTS.md](AGENTS.md#ci-and-supply-chain).

[↑ Back to contents](#contents)

## Scope

Dropped on purpose:

- the PC relay or gateway, replaced by native GMS and direct RFCOMM;
- the Galaxy Wearable proxy, which never worked.

Never needed:

- a factory reset;
- a Samsung phone.

[↑ Back to contents](#contents)

## Licence

Our own code is released under the [MIT Licence](LICENSE). The MIT licence does not cover:

- Samsung's apps and the APKs built from them, which remain under their owners' terms;
- the third-party libraries shipped in the patcher app, which keep their own licences (see
  [patcher-app/THIRD_PARTY.md](patcher-app/THIRD_PARTY.md)).

This is an independent project. It is not affiliated with Samsung or Google.

[↑ Back to contents](#contents)
