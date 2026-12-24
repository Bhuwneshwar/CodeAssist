# Androm Studio — Project & App Context Summary

> **Fork Identity (GPLv3 + `TRADEMARKS.md` compliant):**
> **Androm Studio** (`com.androm.studio`) is a mobile Android Studio-style fork based on [tyron12233/CodeAssist](https://github.com/tyron12233/CodeAssist).
> All internal Kotlin package names (`dev.ide.*`) and upstream GPLv3 license/attribution notices are preserved.
> Hosted backend services, Play Store listings, and AdMob IDs from upstream are not endorsed for this fork.

---

# Part A — App Context Summary (Product & User View)

## A1. What Androm Studio Is
**Androm Studio** is a full-featured **Android IDE that runs directly on an Android phone or tablet** — designed to bring desktop Android Studio workflows to mobile with both **offline on-device builds** and optional **cloud/Termux builds**.

- **Who it is for:** Android developers, students, and indie builders who want to write, preview, debug, inspect, profile, and package real Kotlin/Java Android apps from mobile.
- **Core promise:** Build small apps completely offline on-device; scale to heavy Gradle/NDK projects via Termux/Proot or GitHub Actions cloud builds.

## A2. App Identity & Branding
| Field | Value |
| --- | --- |
| App Name | `Androm Studio` (`app/ide-android/src/main/res/values/strings.xml`) |
| Application ID | `com.androm.studio` (`app/ide-android/build.gradle.kts`) |
| Logo & Splash | Custom emerald→cyan `"A"` monogram with `<` `>` chevrons & blinking cursor bar across `mipmap-{mdpi..xxxhdpi}` (background, foreground, monochrome) and `drawable-nodpi/splash_logo*.png` (`splash_background = #0A0D14`) |
| Minimum Android | Android 8.0+ (`minSdk = 26`, `targetSdk = 36`, `compileSdk = 36.1`) |

## A3. Core User Workflows Inside the App
1. **Code & Edit:** Write Kotlin/Java/XML with completion, auto-import, diagnostics, quick fixes, go-to-definition, Compose `@Preview` bytecode rendering, XML Layout Designer, and Visual Navigation Graph Editor.
2. **Refactor & Analyze Code:** Rename, Change Signature, Extract Constant/Variable/Method, Inline Variable, Safe Delete, Java `equals`/`hashCode`/`toString`/`override`, Inspect Code Studio, Translations Editor, and Merged Manifest Analyzer.
3. **Build & Release (Dual Build Mode):**
   - **Local Build (Offline):** Fast in-process `aapt2` + `kotlinc` + `ecj` + D8/R8 + `apksigner` + `bundletool` (no laptop/internet needed).
   - **Termux / Proot Real `./gradlew` & NDK:** Run real `./gradlew`, `clang`, `cmake`, and `ninja` directly on-device via Termux `RUN_COMMAND` or `proot-distro`.
   - **Cloud Build (GitHub Actions):** Dispatch remote workflows for large projects, track steps/logs, and browse artifacts.
   - **Analyze & Ship:** APK Analyzer + **APK Diff**, **Build Analyzer Waterfall**, R8 Retrace/Keep-Rule Studio, and Release `.aab` Preflight Wizard.
4. **Install, Run & Test:**
   - System installer by default, or **1-tap silent install** via **Wireless ADB (Android 11+)** or **Shizuku** (no Wi-Fi pairing required).
   - Run **instrumented tests (`androidTest`)** on-device over Wireless ADB, plus package Quick Tools (Launch, Force Stop, Clear Data, Grant Permissions, Deep Link).
5. **Debug, Catch Crashes & Inspect:**
   - **Zero-ADB Crash Catcher:** Captures launch & runtime crashes, API 30+ `ApplicationExitInfo`, breadcrumbs, and grouped non-fatals into the `Crashes` tab, floating banner, and isolated `:ide_crash` crash screen with AI Fix & R8 links.
   - **Debugger:** Full Wireless ADB **JDWP Step Debugger** (breakpoints, Step Over/Into/Out, frames, variables, watches) + optional **No-ADB `IdeSoftDebug`** Binder checkpoint fallback.
   - **App Inspector & Profiler:** SQLite query runner, SharedPreferences live editor, Live **View + Jetpack Compose** Layout Inspector, Network traffic tap, and `Choreographer` FPS/jank/heap/CPU/thread Profiler.
6. **Terminal & AI Coding:**
   - **Real PTY Terminal:** Native 16 KB-aligned `forkpty()` local shell + Wireless ADB shell with ANSI 16/256/24-bit colors and mobile key strip (`Esc`, `Tab`, `Ctrl+C/D/L`, arrows).
   - **AI Agents:** Built-in AI agent + Git/GitHub VCS + official/ban-safe **OpenCode** (`opencode serve` HTTP + MCP) and **Google Antigravity** (MCP + Termux CLI launcher) integration.

## A4. Optional On-Device Permissions & Setup (User Side)
- **Unknown Apps (`REQUEST_INSTALL_PACKAGES`):** Needed to install apps built inside Androm Studio.
- **Wireless Debugging (Android 11+):** Optional — unlocks JDWP debugger, `androidTest`, system Logcat, and ADB silent install.
- **Shizuku (`moe.shizuku.privileged.api`):** Optional — unlocks Wi-Fi-pairing-free silent installs and Quick Tools.
- **Termux (`com.termux.permission.RUN_COMMAND`):** Optional — unlocks real on-device `./gradlew`, `clang`/`cmake`, and `opencode`/`agy` CLI launchers (user grants permission & runs setup scripts manually; nothing auto-installs).
- **Note on new `applicationId`:** Installing `com.androm.studio` creates a fresh separate app from `com.rebyb.codeassist` or `com.tyron.code`; grant optional permissions once after installing.

---

# Part B — Project Context Summary (Engineering & Repo View)

## B1. Repository Identity & Toolchain

| Field | Value |
| --- | --- |
| Repository | `https://github.com/Bhuwneshwar/CodeAssist` (branch `main`, remote `fork`) |
| Upstream | `https://github.com/tyron12233/CodeAssist` (remote `origin`) |
| Namespace | `dev.ide.android` |
| SDK / JDK | `minSdk = 26`, `compileSdk = 36` (`compileSdkMinor = 1`), `targetSdk = 36`, JDK `25` (CI) |
| Native Toolchain | NDK `27.2.12479018`, CMake `3.22.1` (`-Wl,-z,max-page-size=16384`) |
| Shizuku Dependency | `dev.rikka.shizuku:api` & `dev.rikka.shizuku:provider` `13.1.5` |

---

## B2. Implemented Features Timeline (Fork History)

### Core IDE Foundation (Upstream CodeAssist)
- Multi-module on-device Kotlin/Java IDE (completion, auto-import, diagnostics, quick fixes, go-to-definition, reformat, optimize imports)
- On-device build engine: `aapt2`, `kotlinc`, `ecj`, D8/R8, `apksigner`, `bundletool`, KSP2 (Room/Hilt/Moshi/Glide)
- XML Layout Designer + Jetpack Compose `@Preview` bytecode VM (`:jvm-interp` / `:interp-compose`)
- Git integration (clone, commit, branch, merge, stash, push, GitHub sign-in)
- Built-in AI Coding Agent + MCP server/client support

### Mobile Studio Extensions Added in This Fork

| Phase / Wave | Commit(s) | Capabilities |
| --- | --- | --- |
| **Phase 1 — APK Analyzer** | `76454f7c7` → `dfe465ebb` | Pure-JVM APK inspection: package/SDK/signing metadata, DEX 64K method budgets, native ABIs, category size breakdown, searchable entries, decoded binary `AndroidManifest.xml` (AXML) |
| **Phase 2 — Wireless ADB & Terminal** | `05416cb51` → `036a17c7a` | Android 11+ Wi-Fi pairing (SPAKE2/TLS + NSD discovery), silent APK install, mobile `androidTest` (`am instrument`), Quick Tools (launch, force stop, clear data, grant permissions, deep links), interactive Terminal & System Logcat |
| **Phase 3 — JDWP Debugger & App Inspector** | `40ef20d80` → `a9ea405cc` | Wireless ADB JDWP step debugger (breakpoints, Step Over/Into/Out, frames, variables, watches, gutter layer) + Binder App Inspection suite (SQLite query, SharedPrefs editor, Live View Layout Inspector, Network traffic tap) |
| **Phase 4 — Profiler, NavGraph & Hybrid Gradle** | `8777b27bd` → `289ecf7b2` | Performance Profiler (`Choreographer` FPS/jank, heap/native/PSS, CPU, threads, force GC), Visual Navigation Graph Editor (`res/navigation/*.xml`), Hybrid Cloud (GitHub Actions) / Local / ADB Gradle Runner |
| **Phase 5 — Manifest, Translations & Refactors** | `e3d6b5da5` → `a0ea8ad74` | Merged Manifest Analyzer, Translations Editor, Compose Multi-Preview matrix, Kotlin & Java Extract Constant and Safe Delete |
| **Phase 6 — Inspect, R8 & Release Wizard** | `d1d434589` → `1af0b1db4` | Inspect Code Studio, R8 Retrace / Keep-Rule Studio, Release `.aab` Preflight Wizard |
| **Dual Build Mode** | `ce6f4a9bf` → `d0dca04b1` | Local Offline Build vs Cloud Build (GitHub Actions) mode selector |
| **Zero-ADB Crash Catcher (Phases A–C)** | `2a5fe23d9` → `801e118b7` | Persistent crash history (`ide_crash_history.json`), sync Binder delivery, API 30+ `ApplicationExitInfo`, breadcrumbs, `System.err` non-fatal grouping, `Crashes` console tab + floating banner + AI Fix/R8 links, isolated `:ide_crash` `IdeCrashActivity` with crash-loop guard & deep-link |
| **Termux / Proot JDK+Gradle Bridge** | `879407fe4` | Official Termux `RUN_COMMAND` + `proot-distro` bridge for real on-device `./gradlew` builds, setup script generator, `--no-daemon`, `ANDROID_HOME`, `AAPT2` override, background `run.log`/`run.exit` tailing |
| **OpenCode & Google Antigravity (Phase 1+2)** | `012e53570` → `e32afc9f1` | Ban-safe official protocols only (MCP Streamable HTTP / Relay / stdio, `opencode serve` V2/V1 HTTP client, `agy` & `opencode` Termux launchers, read-only `CrashTools` MCP tools, `ExternalAgentsScreen`). *(Phase 3 intentionally skipped.)* |
| **Wave 1 — Analyzer, Diff & Java Refactors** | `0eaa8ee26` → `9fe1fe6df` | Inline **Build Analyzer Waterfall** in `Steps` tab (Wall vs Task Sum, cache hit %, parallelism, bottlenecks, phase breakdown), **APK Diff** 4th tab in `ApkAnalyzerScreen`, Java PSI **Extract Variable**, **Extract Method**, and **Inline Variable**, updated `androidTest` Wireless ADB message |
| **Wave 2 — Shizuku, Compose Inspector & NDK** | `23122cdb3` | **Shizuku `13.1.5`** integration (`IShizukuShellService.aidl`, `ParcelFileDescriptor` streaming `pm install -r -d -S`, Quick Tools fallback), reflection-based **Jetpack Compose Live Layout Inspector** (`SemanticsOwner` walk, `All`/`Views`/`Compose` filters, wireframe overlay), **Termux/Proot NDK (`clang` + `cmake` + `ninja`)** setup script & presets |
| **Wave 3 — Real PTY, ANSI & Soft-Debug** | `630e4ea6d` → `10e55df18` | Native `forkpty()` JNI library (`libcodeassist_pty.so`, 16 KB page aligned, NDK r27 + CMake 3.22.1), `AnsiTerminalBuffer` (16/256/24-bit colors, CSI editing, scrollback) + mobile extra key strip (`Esc`, `Tab`, `Ctrl+C/D/L`, arrows), optional No-ADB **`IdeSoftDebug`** Binder checkpoint/pause/step/resume fallback, `docs/compose-interpreter.md` VM status note |
| **Androm Studio Rebrand** | `ebb251373` → `b9cd2d582` | App name `"Androm Studio"`, custom adaptive icon & splash PNGs, `applicationId = "com.androm.studio"` |

---

## B3. Architecture & Key File Map

- **Host App (`:ide-android`):**
  - `app/ide-android/build.gradle.kts` — `applicationId = "com.androm.studio"`, NDK/CMake config, Shizuku `13.1.5` deps
  - `app/ide-android/src/main/AndroidManifest.xml` — `RUN_COMMAND` permission, `<queries>` (`com.termux`, `moe.shizuku.privileged.api`), dynamic `${applicationId}.*` providers incl. `ShizukuProvider`
  - `app/ide-android/src/main/cpp/{CMakeLists.txt,pty_bridge.c}` — 16 KB-aligned native `forkpty()` bridge
  - `app/ide-android/src/main/kotlin/dev/ide/android/terminal/NativePty.kt` — JNI PTY wrapper (`ParcelFileDescriptor.adoptFd`)
  - `app/ide-android/src/main/aidl/dev/ide/android/shizuku/IShizukuShellService.aidl` + `.../shizuku/{ShizukuBridge,ShizukuShellService}.kt`
  - `app/ide-android/src/main/kotlin/dev/ide/android/adb/AndroidAdbBridge.kt` — Wireless ADB, PTY local shell, Shizuku fallback
  - `app/ide-android/src/main/kotlin/dev/ide/android/debug/AndroidDebugBridge.kt` — JDWP + Binder `IdeSoftDebug` fallback
  - `app/ide-android/src/main/kotlin/dev/ide/android/inspector/AndroidAppInspectorBridge.kt` — View + Compose semantics inspector bridge
  - `app/ide-android/src/main/kotlin/dev/ide/android/build/AndroidHybridGradleBridge.kt` — Cloud + Termux/Proot Gradle/NDK runner
  - `app/ide-android/src/main/kotlin/dev/ide/android/agent/AndroidExternalAgentBridge.kt` — OpenCode & Antigravity bridge
- **Injected Debug Runtime (`:applog-runtime`, pure Java 8 against Android 4.1 stub jar):**
  - `android/applog-runtime/src/main/java/dev/ide/applog/IdeInspectorAgent.java` — Binder commands `1–13` + reflection Compose `SemanticsOwner` walk
  - `android/applog-runtime/src/main/java/dev/ide/applog/IdeSoftDebug.java` — Opt-in No-ADB `checkpoint(file, line, localsJson)` debugger runtime
  - `android/applog-runtime/src/main/java/dev/ide/applog/{IdeCrashActivity,IdeCrashStore,IdeErrorGrouper,IdeNetworkTap,IdeLogBridge}.java`
- **Pure-JVM Core (`:ide-core`):**
  - `app/ide-core/src/main/kotlin/dev/ide/core/adb/*` — Wireless ADB client, SPAKE2 pairing, key manager, device ops
  - `app/ide-core/src/main/kotlin/dev/ide/core/debug/*` — JDWP protocol & session
  - `app/ide-core/src/main/kotlin/dev/ide/core/inspector/InspectorWire.kt` — Wire parser (Views, Compose, SQLite, Prefs, Network, Soft-Debug)
  - `app/ide-core/src/main/kotlin/dev/ide/core/build/{HybridGradleRunner,TermuxGradleBridge}.kt`
  - `app/ide-core/src/main/kotlin/dev/ide/core/agent/external/{ExternalAgentPresets,OpenCodeClient}.kt` + `CrashTools.kt`
  - `app/ide-core/src/main/kotlin/dev/ide/core/android/{ApkAnalyzer,ManifestAnalyzer}.kt`
- **Multiplatform UI (`:ide-ui-api`, `:ide-ui-components`, `:ide-ui-screens`):**
  - `app/ide-ui-components/src/commonMain/kotlin/dev/ide/ui/components/{BuildConsole,BuildAnalyzerModel}.kt`
  - `app/ide-ui-screens/src/commonMain/kotlin/dev/ide/ui/screens/{ApkAnalyzerScreen,ApkDiffModel,AppInspectorScreen,AnsiTerminalBuffer,TerminalPane,WirelessAdbScreen,HybridGradleScreen,ExternalAgentsScreen,ProfilerScreen,DebugPane}.kt`
- **Language Analysis (`:lang-java`, `:lang-kotlin`):**
  - `lang/lang-java/src/main/kotlin/dev/ide/lang/java/analysis/{JavaGenerateActions,JavaPhase5Actions,JavaWave1Actions}.kt`
  - `lang/lang-kotlin/src/jvmMain/kotlin/dev/ide/lang/kotlin/analysis/{KotlinEditorActions,KotlinInlineVariable,KotlinPhase5Actions}.kt`

---

## B4. Build & CI Verification

Two GitHub Actions workflows verify the repository on JDK 25 (`ubuntu-latest`):

1. **`.github/workflows/apk.yml`** (runs on push to `main`/`master`, PR, `workflow_dispatch`):
   - Provisions `platform-tools`, `platforms;android-36`, `platforms;android-36.1`, `build-tools;36.0.0`, `ndk;27.2.12479018`, `cmake;3.22.1`.
   - Runs `./gradlew :ide-android:assembleDebug` and uploads `codeassist-debug-apk` artifact (30-day retention).
2. **`.github/workflows/phase1-tests.yml`** (`workflow_dispatch`):
   - Runs `:applog-runtime:compileJava`, `:lang-java:test`, `:lang-kotlin:jvmTest`, UI multiplatform `desktopTest` suites, and core unit test suites, printing XML summaries.

**Latest Verified Baseline (Commit `b9cd2d582`):**
- `apk.yml` run `51553112204`: `success` (`5m21s`) — artifact `codeassist-debug-apk`, ID `17755086885`, `197,052,710` bytes
- `phase1-tests.yml` run `51553113099`: `success` (`3m36s`) — **36 XML suites, 158 tests, 0 failures, 0 errors, 0 skipped**

---

## B5. Development Conventions & Known Constraints

- **Generated IPC layer:** `RemoteIdeBackend.kt` / `RemoteBackendServer.kt` are generated. Add new host-only UI bridges via `staticCompositionLocalOf` in `:ide-ui-api` (matching `DeviceAdbBridge`, `AppInspectorBridge`, `AppCrashBridge`, `ExternalAgentBridge`).
- **Action Registry Tests:** Adding a `BuiltInUiActions` entry requires updating the exact ordered ID lists in both `ExtRegistryTest.kt` and `MoreMenuActionTest.kt`.
- **`:applog-runtime` Constraints:** Pure Java 8 (no lambdas) compiled against the Android 4.1 stub jar (`compileOnly(libs.android.stub)`). Use reflection for API 21+/30+ or Compose classes.
- **External AI Safety:** Only official, documented, ban-safe protocols (MCP HTTP/Relay/stdio, `opencode serve` HTTP API, official API keys, Termux `RUN_COMMAND`). No unofficial OAuth spoofing.
- **Permissions on New Install:** Because `applicationId` is `com.androm.studio` (separate from `com.rebyb.codeassist` / `com.tyron.code`), grant Termux `RUN_COMMAND` and Shizuku permissions once after installing on-device.

---

## B6. Remaining / Optional Backlog

- **Real-Device QA:** Install `codeassist-debug-apk` and manually validate Shizuku silent install, PTY shell TUI apps, Compose Live Layout Inspector, Soft-Debug checkpoints, Crash Catcher `:ide_crash`, Build Analyzer Waterfall, APK Diff, Termux Gradle/NDK, and External AI Agents.
- **Cross-file Move Class / Package:** Requires file move/rename support beyond text-only `WorkspaceEdit`.
- **Automated Soft-Debug Instrumentation:** Optional bytecode pass to inject `IdeSoftDebug.checkpoint(...)` automatically on debug builds (runtime & Binder protocol are already implemented).
- **Seasonal Launcher Aliases:** Alternate `ic_launcher_pumpkin` / `ic_launcher_snowflake` aliases remain from upstream and can be kept or removed later.
- **OpenCode / Antigravity Phase 3:** Intentionally skipped (official Managed Interactions API & desktop-only `opencode acp`).
