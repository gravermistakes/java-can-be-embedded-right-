# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What This Is

Termux is an Android terminal emulator and Linux environment app. This repository contains the app itself (UI + terminal emulation), not the packages installable inside it (those are in termux/termux-packages). The `terminal-emulator` and `terminal-view` modules are also published as standalone libraries via JitPack for use in other Android apps.

## Build Commands

```bash
# Build debug APK (downloads bootstrap zips automatically)
./gradlew assembleDebug

# Run all unit tests
./gradlew test

# Run tests for a specific module
./gradlew :terminal-emulator:test
./gradlew :app:test

# Run a single test class
./gradlew :terminal-emulator:test --tests "com.termux.terminal.TerminalTest"

# Build with a specific package variant (default is apt-android-7)
TERMUX_PACKAGE_VARIANT=apt-android-5 ./gradlew assembleDebug
```

Requires Java 17 and NDK `29.0.14206865`. The build automatically downloads bootstrap zip files from `termux/termux-packages` releases. NDK/JNI compilation is required for both `terminal-emulator` and `app` modules.

## Module Structure

Four Gradle modules defined in `settings.gradle`:

- **`terminal-emulator`** — Self-contained VT/xterm terminal emulator library (no Android dependencies except `annotation`). Pure Java + JNI (`src/main/jni/termux.c`) for PTY subprocess creation. This is the lowest-level layer.
- **`terminal-view`** — Android `View` widget (`TerminalView`) that renders a `TerminalSession` on screen. Handles touch input, text selection, and gesture recognition. Depends on `terminal-emulator`.
- **`termux-shared`** — Shared library used by the main app and all Termux plugin apps. Contains all constants, utilities, settings, and the plugin communication infrastructure. Depends on `terminal-view`.
- **`app`** — The main Android application. Depends on `terminal-view` and `termux-shared`. Contains the bootstrap extraction logic, the foreground service, and the activity.

## Architecture

### Session Lifecycle

`TermuxService` is a foreground Android `Service` that owns all running shells via `TermuxShellManager`. It maintains two lists:
- `mTermuxSessions` — foreground terminal sessions shown in the UI (`TermuxSession` wrapping `TerminalSession`)
- `mTermuxTasks` — background `AppShell` processes (no PTY, stdout/stderr captured)

`TermuxActivity` binds to `TermuxService` to display sessions. The service outlives the activity, so sessions survive the UI being closed.

### Terminal Emulator Layer (`terminal-emulator`)

`TerminalSession` (in `terminal-emulator`) spawns a PTY subprocess via JNI and couples it to a `TerminalEmulator`. Two `ByteQueue` instances bridge threads:
- Process → emulator: bytes from the subprocess are fed into `TerminalEmulator`, which updates `TerminalBuffer`
- Emulator → process: user input flows from the main thread into the subprocess

`TerminalSessionClient` is the callback interface that `TerminalSession` calls back on (title changes, session finish, bell, clipboard, etc.).

### Client Interface Chain

The session client is split across activity/service concerns:
- `TerminalSessionClient` (interface in `terminal-emulator`)
- `TermuxTerminalSessionClientBase` (in `termux-shared`) — base implementation
- `TermuxTerminalSessionActivityClient` (in `app`) — activity-aware operations (UI updates, font loading, color scheme)
- `TermuxTerminalSessionServiceClient` (in `app`) — service-aware operations (session lifecycle, plugin callbacks)

`TerminalView` in `terminal-view` has a parallel `TerminalViewClient` interface (keyboard handling, session switching).

### ExecutionCommand

`ExecutionCommand` (in `termux-shared`) is the central data object for running any shell command. It captures the executable, arguments, working directory, environment, runner type (`TERMINAL_SESSION` vs `APP_SHELL`), and result handling config. Both plugin apps and internal code create `ExecutionCommand` instances and pass them to `TermuxService`.

### Bootstrap

On first launch, `TermuxInstaller` extracts the bootstrap packages. The bootstrap zip files are downloaded at Gradle build time and embedded into the APK as a native blob via the C file at `app/src/main/cpp/termux-bootstrap.c`, accessible via JNI.

## Key Conventions

### No Hardcoded Paths or Package Names

All Termux paths, package names, intent actions, and extras are defined in `TermuxConstants` (`termux-shared/src/main/java/com/termux/shared/termux/TermuxConstants.java`). **Never hardcode `com.termux`, `/data/data/com.termux`, or any Termux path** — always reference `TermuxConstants`. This is mandatory; PRs with hardcoded values will be rejected.

### Where New Code Goes

- Code shared between the app and plugin apps → `termux-shared`
- Termux-specific shared code → `com.termux.shared.termux` package inside `termux-shared`
- General Android utilities with no Termux dependency → `com.termux.shared` (outside the `termux` subpackage)
- App-only code → `app`

### Commit Messages

Follow the [Conventional Commits](https://www.conventionalcommits.org) spec, with these exact types (first letter capitalized, present tense description):

```
Added: Add new feature
Changed: Update existing behavior
Deprecated: Mark something for removal
Removed: Remove a feature
Fixed: Fix a bug
Security: Address a vulnerability
```

For breaking changes: `Changed!: Description`. Scopes are optional: `Fixed(terminal): Fix cursor rendering`.

### Versioning

`versionName` must follow semver 2.0.0 including the patch number (e.g., `v0.118.0`, never `v0.118`). The build validates this with a regex.

### Build Variants

`TERMUX_PACKAGE_VARIANT` controls which bootstrap is embedded:
- `apt-android-7` (default) — supports Android 7+
- `apt-android-5` — supports Android 5/6 but receives no package updates

App code may check `BuildConfig.TERMUX_PACKAGE_VARIANT` and `TermuxBootstrap.PackageVariant` at runtime; the variant baked into the APK must match the installed bootstrap.
