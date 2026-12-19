# Contributing to Class Writer Plugin

Thank you for your interest in contributing!

## Development Setup

1. Install **JDK 17+**.
2. Clone the repository and run the core unit test suite:
   ```bash
   ./gradlew :core:test --no-daemon
   ```
3. Build the installable plugin archive or launch a sandbox IntelliJ IDEA instance:
   ```bash
   ./gradlew :plugin:buildPlugin --no-daemon
   ./gradlew :plugin:runIde --no-daemon
   ```

## Architecture

- `core`: Pure JVM library (zero IntelliJ Platform dependencies) containing archive inspection, lossless nested JAR rebuilding, ASM bytecode verification, external `javac` compilation, Fernflower source sanitization, Javassist method patching, and atomic backup/replacement. All changes to `core` should include JUnit 5 tests.
- `plugin`: IntelliJ IDEA UI integration (editor notification bars, ToolWindow, dialogs, settings, VFS refresh).

## Pull Requests

- Keep `core` free of IntelliJ Platform dependencies so archive/bytecode logic stays fast and testable.
- Avoid using internal or deprecated IntelliJ APIs outside safe reflective fallbacks to keep compatibility across IDEA 2022.3 – 2026.x.
- Run `./gradlew :core:test :plugin:buildPlugin --no-daemon` before submitting a PR.
