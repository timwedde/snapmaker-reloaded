# Licensing and provenance

Snapmaker Reloaded contributors license original project software, including the touchscreen and build tooling, under the [GNU General Public License](LICENSE), version 3 or any later version. The software is provided without warranty. Existing files and dependencies retain their respective copyright notices and licenses.

## Controller

The baseline comes from the Snapmaker-supplied `Controller2022-Marlin-a400-dev.zip` archive. The original archive identifies the source as `V2.3.3-1210`. The archive SHA-256 is `62bae0e85d65acf28fc194a7fd089e7c9745d9b0b318cc7e84d36b2516f76bc1`.

The import excludes a generated linker map (`--gc-sections`), an empty marker (`feature-A400`) and the precompiled `libsam_sam3x8e_gcc_rel.a` for the unrelated MARLIN_ARCHIM variant. Both A400 targets use MARLIN_SNAPMAKER_F407V1. Reloaded build changes follow the original source import in Git.

Preserve the [upstream GPL](controller/LICENSE) and individual file headers, including the notices for [FreeRTOS](controller/snapmaker/lib/FreeRTOS1030/utility/include/FreeRTOS.h), [heatshrink](controller/Marlin/src/libs/heatshrink/LICENSE), [FTDI EVE](controller/Marlin/src/lcd/extui/ftdi_eve_touch_ui/ftdi_eve_lib/LICENSE.txt) and [Marlin fonts](controller/buildroot/share/fonts/README.md).

## Touchscreen

- The [Gradle wrapper](touchscreen/gradle/wrapper/LICENSE) uses Apache-2.0. Android and JVM dependencies are declared in the [version catalog](touchscreen/gradle/libs.versions.toml) and module build files.
- [Tink Android 1.24.0](https://github.com/tink-crypto/tink-java), [Gson 2.13.2](https://github.com/google/gson) and [Error Prone annotations](https://github.com/google/error-prone) use [Apache-2.0](touchscreen/gradle/wrapper/LICENSE). The machine app uses Tink for Ed25519 verification on Android 10.
- [SLF4J API 2.0.20](touchscreen/app/src/main/assets/licenses/slf4j.txt) uses the MIT license.
- Android vector adaptations of Lucide 1.96.0 retain the [Lucide ISC and Feather MIT notices](touchscreen/app/src/main/assets/licenses/lucide.txt).
- Original Reloaded illustrations and icons are available under [Creative Commons Attribution 4.0 International](https://creativecommons.org/licenses/by/4.0/). Credit “Snapmaker Reloaded contributors”, link to the source and license, and indicate any changes. This grant excludes third-party icons and trademarks.
- The [five sound effects](touchscreen/app/src/main/res/raw/) were generated with ElevenLabs under a paid subscription. They are included separately from the software and artwork licenses. No standalone audio license is granted here.

## Artisan Panel

The web dashboard bundles [Svelte](https://github.com/sveltejs/svelte) under the MIT license. Vite collects the copyright and license notices for bundled dependencies in `/licenses.txt`, served from the printer alongside the dashboard.

[Remote access words](artisan-panel/assets/eff-short-words.txt) are adapted from the Electronic Frontier Foundation's [Short Wordlist #1](https://www.eff.org/files/2016/09/08/eff_short_wordlist_1.txt), licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The dice indices and the single hyphenated word were removed.

## Binary distribution

For each release, provide corresponding source, build scripts and applicable installation information alongside the binaries. Include applicable license texts and notices from the exact Android and PlatformIO dependencies used in that build. The source tree does not vendor the downloaded toolchains or frameworks.
