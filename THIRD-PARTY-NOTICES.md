# Third-Party Notices

This file lists third-party software bundled with or planned for AmWF, along with
their licenses and copyright holders. This project's own code is licensed under
the [GNU General Public License v3.0 or later](LICENSE).

For redistribution obligations of each component, refer to the license full text
listed under each entry.

## Runtime dependencies (already bundled)

All of these are distributed under the Apache License 2.0 and are shipped inside
the APK:

| Component | Version | License | Copyright |
|-----------|---------|---------|-----------|
| AndroidX Core KTX (`androidx.core:core-ktx`) | 1.19.1 | Apache-2.0 | The Android Open Source Project |
| AndroidX AppCompat (`androidx.appcompat:appcompat`) | 1.8.0 | Apache-2.0 | The Android Open Source Project |
| AndroidX ConstraintLayout (`androidx.constraintlayout:constraintlayout`) | 2.2.2 | Apache-2.0 | The Android Open Source Project |
| AndroidX CardView (`androidx.cardview:cardview`) | 1.0.0 | Apache-2.0 | The Android Open Source Project |
| AndroidX RecyclerView (`androidx.recyclerview:recyclerview`) | 1.4.0 | Apache-2.0 | The Android Open Source Project |
| AndroidX Lifecycle ViewModel KTX and Runtime KTX (`androidx.lifecycle:lifecycle-viewmodel-ktx`, `androidx.lifecycle:lifecycle-runtime-ktx`) | 2.11.0 | Apache-2.0 | The Android Open Source Project |
| Material Components for Android (`com.google.android.material:material`) | 1.14.0 | Apache-2.0 | The Android Open Source Project |
| Kotlin standard library & coroutines (`org.jetbrains.kotlinx:kotlinx-coroutines-android`) | 1.11.0 (coroutines) | Apache-2.0 | JetBrains s.r.o. |

View Binding is a build-time code generator provided by the Android Gradle Plugin;
no separate library is bundled for it. Unit- and instrumented-test dependencies
(JUnit, AndroidX Test, Espresso) are only used during development and are not
distributed in the APK.

These libraries are distributed as required by the Apache License 2.0. The full
license text for Apache-2.0 is available at <https://www.apache.org/licenses/LICENSE-2.0>.

## WiFi security toolchain (bundled)

The Pixie Dust module bundles the following prebuilt components. Licensing was
verified before adoption so the project license (GPL-3.0) remains compatible
with every component:

| Component | License | Copyright | Upstream |
|-----------|---------|-----------|----------|
| pixiewps | GPL-3.0-or-later | (c) 2015-2017 wiire <wi7ire@gmail.com> | <https://github.com/wiire-a/pixiewps> |
| wpa_supplicant (arm64-v8a) | BSD-3-Clause OR GPL-2.0-only | (c) 2002-2024 Jouni Malinen <j@w1.fi> and contributors | <https://w1.fi/wpa_supplicant/> |
| wpa_cli (arm64-v8a + armeabi-v7a) | BSD-3-Clause OR GPL-2.0-only | (c) 2002-2024 Jouni Malinen <j@w1.fi> and contributors | <https://w1.fi/wpa_supplicant/> |
| libnl-3.so.200, libnl-genl-3.so.200 (libnl 3.2.25) | LGPL-2.1-only | (c) 2003-2014 Thomas Graf <tgraf@suug.ch> et al. | <https://github.com/thom311/libnl> |
| iw (v6.9) | ISC | Johannes Berg, Andy Lutomirski, Mike Kershaw, Luis R. Rodriguez | <https://git.kernel.org/pub/scm/linux/kernel/git/jberg/iw.git> |

Provenance and build details:

- **pixiewps** was compiled by this project from upstream source using the
  Android NDK r27 (clang 18) for arm64-v8a and armeabi-v7a. Build recipe:
  `scripts/build-wifi-binaries.sh`. Source revision: upstream master commit
  `30c22cf` (2026-10-26). The arm64-v8a asset was rebuilt on 2026-11-23 with
  16 KB-aligned ELF segments (`-Wl,-z,max-page-size=16384`, NDK r27
  `27.0.12077973`), keeping the same recipe and source.
- **wpa_supplicant** (arm64-v8a) and **wpa_cli** were compiled by this project
  from the wpa_supplicant 2.11 release with the Android NDK r27 (clang 18),
  API 24. The supplicant is built with `CONFIG_DEBUG_FILE=y`, without
  `CONFIG_ANDROID_LOG`, so its WPS debug hexdumps are written in full to
  stdout instead of being truncated to 32 bytes in logcat. A one-line
  `fflush(stdout)` after each debug line keeps the pipe unbuffered so the app
  can parse the M3 fields while the supplicant is still running; the patch is
  in `scripts/patches/wpa_supplicant-2.11-stdout-flush.patch`. Build recipe:
  `scripts/build-wifi-binaries.sh`; the exact configuration is documented in
  `BINARIES_SETUP.md`.
- **libnl 3.2.25** was compiled by this project for Android arm64-v8a and is
  bundled because the supplicant uses the libnl-3 genl API for nl80211. A
  small compatibility patch adds the `NLA_S8` type and `nla_get_s8()` helper
  required by wpa_supplicant 2.11; the patch is in
  `scripts/patches/libnl-3.2.25-wpa2.11.patch`. libnl is dynamically linked
  via `LD_LIBRARY_PATH`; its complete corresponding source, including the
  patch, is available from the upstream release and this repository.
- **iw v6.9** is built from upstream commit
  `1608dfa17bd4840a40860fefef2862d1a4e162bf` for Android arm64-v8a. The
  compatibility patch in `scripts/patches/iw-v6.9-libnl-3.2.25.patch` adds
  `NLA_PUT_S32`; its ISC license text is reproduced below.

### iw ISC License

```text
Copyright (c) 2007, 2008 Johannes Berg
Copyright (c) 2007 Andy Lutomirski
Copyright (c) 2007 Mike Kershaw
Copyright (c) 2008-2009 Luis R. Rodriguez
```

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES WITH
REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY
AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY SPECIAL, DIRECT,
INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM
LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR
OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
PERFORMANCE OF THIS SOFTWARE.

Notes:

- **pixiewps** performs the offline WPS PIN brute-force at the core of the
  Pixie Dust attack. Adopting GPL-3.0 as AmWF's project license was decided
  precisely so this component could be bundled without license conflicts.
- **wpa_supplicant** is used as a station-side WPS client to trigger the M3
  exchange, and **wpa_cli** drives its control interface. The BSD-3-Clause
  branch of their dual license permits redistribution in binary form with
  attribution; the copyright notice is preserved here. Recipients may obtain
  the corresponding source for the wpa_supplicant 2.11 release at
  <https://w1.fi/releases/wpa_supplicant-2.11.tar.gz>, and for libnl at
  <https://github.com/thom311/libnl/releases/tag/libnl3_2_25>.
- The Android platform libraries used by the app itself (bionic, liblog, etc.)
  are provided by the device and are not bundled in `assets/wifi/`.
