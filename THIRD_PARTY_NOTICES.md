# Third-Party Notices and Asset Provenance

Trayi's original application source code is licensed under the [Apache License 2.0](LICENSE) (see [LICENSE](LICENSE) regarding copyright attribution pending maintainer confirmation). This file documents third-party assets bundled in the repository alongside separate provenance records for owner-confirmed original artwork, derived/variant launcher resources, owner-confirmed AI-generated artwork, and external build dependencies.

---

## 1. Bundled Fonts (Verified — SIL Open Font License 1.1)

The font binaries below are bundled in `app/src/main/res/font/`. Because Android's AAPT compiler forbids `.txt` files inside `res/font/`, the full SIL Open Font License 1.1 text is placed at [`LICENSES/OFL-1.1.txt`](LICENSES/OFL-1.1.txt) and summarized alongside each verified embedded OpenType copyright header below.

### JetBrains Mono
- **Repository file:** `app/src/main/res/font/jetbrains_mono.ttf`
- **Inspected OpenType metadata:** Family `JetBrains Mono`, Version `2.211`
- **Copyright notice:** `Copyright 2020 The JetBrains Mono Project Authors (https://github.com/JetBrains/JetBrainsMono)`
- **Reserved Font Names:** None declared in upstream `OFL.txt`
- **License:** SIL Open Font License 1.1 ([`LICENSES/OFL-1.1.txt`](LICENSES/OFL-1.1.txt))
- **Upstream source:** https://github.com/JetBrains/JetBrainsMono

### Plus Jakarta Sans
- **Repository file:** `app/src/main/res/font/plus_jakarta_sans.ttf`
- **Inspected OpenType metadata:** Family `Plus Jakarta Sans`, Version `0`
- **Copyright notice:** `Copyright 2020 The Plus Jakarta Sans Project Authors (https://github.com/tokotype/PlusJakartaSans)`
- **Reserved Font Names:** None declared in upstream `OFL.txt`
- **License:** SIL Open Font License 1.1 ([`LICENSES/OFL-1.1.txt`](LICENSES/OFL-1.1.txt))
- **Upstream source:** https://github.com/tokotype/PlusJakartaSans

### Space Grotesk
- **Repository file:** `app/src/main/res/font/space_grotesk.ttf`
- **Inspected OpenType metadata:** Family `Space Grotesk Light`, Version `2`
- **Copyright notice:** `Copyright 2020 The Space Grotesk Project Authors (https://github.com/floriankarsten/space-grotesk)`
- **Reserved Font Names:** None declared in upstream `OFL.txt`
- **License:** SIL Open Font License 1.1 ([`LICENSES/OFL-1.1.txt`](LICENSES/OFL-1.1.txt))
- **Upstream source:** https://github.com/floriankarsten/space-grotesk

---

## 2. Bundled Vector Icons (Verified — Apache License 2.0)

### Google Material Symbols Rounded
- **Repository files:** `52` Android Vector Drawable XML files matching `app/src/main/res/drawable/ic_ms_*.xml` (mapped in [`TrayiIcons.kt`](app/src/main/java/com/onlinesimpletools/ui/icons/TrayiIcons.kt))
- **Upstream project:** Google Material Design Icons / Material Symbols (`https://github.com/google/material-design-icons`)
- **License:** Apache License 2.0 (`https://github.com/google/material-design-icons/blob/master/LICENSE`, matching [`LICENSE`](LICENSE))
- **Provenance note:** Confirmed as Material Symbols Rounded vector paths per [`TrayiIcons.kt`](app/src/main/java/com/onlinesimpletools/ui/icons/TrayiIcons.kt); exact upstream Git commit hash or download release date is not recorded locally.

---

## 3. Owner-Confirmed Original Artwork

### `app/src/main/res/drawable-nodpi/ic_launcher_lotus_art.png`
- **Status:** **Owner-Confirmed Original Artwork**
- **Declared Provenance:** Confirmed by the repository owner as the owner's own original artwork.
- **Inspected File Metadata:** `512x512` PNG (`313,002` bytes; `IHDR, IDAT, IEND` chunks; introduced in commit `fbd8ca3`).
- **Usage in App:** **Active** — referenced directly by [`app/src/main/res/drawable/ic_launcher_foreground.xml`](app/src/main/res/drawable/ic_launcher_foreground.xml) for Trayi's adaptive launcher icon.
- **Maintainer Governance Note:** No copyright year, legal entity, or separate brand/trademark exclusion has been added automatically; confirm whether application branding/artwork is licensed under [`LICENSE`](LICENSE) alongside the codebase or covered by separate brand guidelines.

---

## 4. Derived Launcher XMLs & Generated Density Variants (Distinguished Provenance)

These files were added or updated alongside `ic_launcher_lotus_art.png` in commit `fbd8ca3` (replacing earlier Android Studio template placeholders from `86fcc60`), but they are distinct artifacts and are **not** automatically assumed to share identical authoring provenance:

| Asset Path(s) | Asset Type & Usage | Derivation / Provenance Evidence | Status |
| --- | --- | --- | --- |
| [`app/src/main/res/drawable/ic_launcher_foreground.xml`](app/src/main/res/drawable/ic_launcher_foreground.xml) | Active adaptive-icon foreground `layer-list` XML | Directly wraps `@drawable/ic_launcher_lotus_art` (`70dp x 70dp` centered); project-authored resource XML referencing the owner-confirmed original artwork. | **Derived wrapper (links original artwork)** |
| [`app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`](app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml), [`app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml`](app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml) | Active API 26+ adaptive-icon definitions | Project-authored Android resource XMLs composing `@drawable/ic_launcher_background`, `@drawable/ic_launcher_foreground`, and `@drawable/ic_launcher_monochrome`. | **Project adaptive-icon XMLs** |
| [`app/src/main/res/drawable/ic_launcher_background.xml`](app/src/main/res/drawable/ic_launcher_background.xml) | Active radial-gradient XML (`#023842` → `#01252D` → `#00141B`) | Project-authored Android shape/gradient XML updated in `fbd8ca3` to pair with the lotus launcher foreground. | **Project XML resource** |
| [`app/src/main/res/drawable/ic_launcher_monochrome.xml`](app/src/main/res/drawable/ic_launcher_monochrome.xml) | Active Android 13+ monochrome vector (`108dp`) and UI emblem (`TrayiLotusEmblem` in [`TrayiComponents.kt`](app/src/main/java/com/onlinesimpletools/ui/components/TrayiComponents.kt)) | Standalone `<vector>` drawable added in `fbd8ca3` depicting a simplified monochrome lotus motif (not auto-generated from `ic_launcher_lotus_art.png` pixels). | **Project vector resource (confirm authorship/brand scope alongside code)** |
| `app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png`, `ic_launcher_round.png` (`10` PNG files: `48x48` to `192x192`) | Active legacy-density raster launcher icons (pre-API 26 & fallback) | Replaced in `fbd8ca3` (`IHDR, IDAT, IEND` chunks only; no embedded provenance metadata). Appears to be exported/generated density variants matching the lotus launcher design, though binary PNGs alone do not verify whether they were rendered strictly from `ic_launcher_lotus_art.png` + `ic_launcher_background.xml` or another source image. | **Generated legacy-density variants (exact export source unconfirmed in binary metadata)** |

---

## 5. Owner-Confirmed AI-Generated Artwork (Separate Provenance Notice)

This asset is recorded separately from the owner-confirmed original artwork (`ic_launcher_lotus_art.png`), SIL OFL 1.1 fonts, Apache-2.0 Material Symbols icons, and other third-party assets.

### `public/assets/aistudio/Neon_Lotus_Serenity_Icon_040dc17f.png`
- **Status:** **Owner-Confirmed AI-Generated Artwork** (no human artist, copyright holder, generation date, or attribution requirement is recorded or asserted)
- **Declared Provenance:** Confirmed by the repository owner as AI-generated artwork created using the owner's paid ChatGPT account for Trayi.
- **Inspected File Metadata:** `1254x1254` PNG (`1,318,421` bytes) containing a C2PA provenance chunk (`caBX`) and located under `public/assets/aistudio/` (added in commit `fbd8ca3`).
- **Repository Reference Review:** Currently **unused / unreferenced** by the Android application source code, `AndroidManifest.xml`, Android XML drawables/mipmaps, Gradle build scripts, [`metadata.json`](metadata.json), or website files (mentioned only in notice, audit, and project status documents).
- **Licensing & IP Limitations:** AI generation does **not** guarantee visual uniqueness, automatic copyright protection across jurisdictions, or elimination of all third-party intellectual-property or trademark risks.
- **Phase 2 Deferred Maintainer Decisions:**
  1. Decide whether to retain this unused asset in `public/assets/aistudio/` or remove it during Phase 2 repository cleanup.
  2. Decide whether to clarify its inclusion/exclusion under [`LICENSE`](LICENSE) and platform terms if retained or ever distributed.

---

## 6. External Build Dependencies & Gradle Wrapper (Not Bundled Source)

Unlike the bundled files listed in Sections 1–5, Trayi's Kotlin/Android libraries are declared in [`gradle/libs.versions.toml`](gradle/libs.versions.toml) and [`app/build.gradle.kts`](app/build.gradle.kts) and fetched at build time from Google Maven, Maven Central, and Gradle Plugin Portal (not vendored in Git). Major runtime libraries include:

- **AndroidX / Jetpack Compose / Room / Core / Lifecycle / Navigation / Activity** (`androidx.*`) — typically Apache License 2.0.
- **Kotlin standard library & `kotlinx-coroutines`** (`org.jetbrains.kotlin*`, `org.jetbrains.kotlinx*`) — Apache License 2.0.
- **OkHttp (`com.squareup.okhttp3:okhttp`) & Moshi (`com.squareup.moshi:moshi-kotlin`)** — Apache License 2.0.
- **Coil Compose (`io.coil-kt:coil-compose`)** — Apache License 2.0.
- **Gradle Wrapper (`gradle/wrapper/gradle-wrapper.jar`, Gradle `9.6.0`)** — Apache License 2.0 (`https://github.com/gradle/gradle`).
- **Test-only dependencies** (`junit:junit` EPL-1.0, `org.robolectric:robolectric` MIT, `com.squareup.okhttp3:mockwebserver` Apache-2.0) — used only in `testDebugUnitTest`, not shipped in release APKs.

> Note: Unused plugin/dependency declarations currently remaining in `gradle/libs.versions.toml` and `app/build.gradle.kts` (such as `google-services`, `secrets-gradle-plugin`, Retrofit, CameraX, Play Services Location, and Firebase declarations) are flagged for Phase 2 build cleanup.
