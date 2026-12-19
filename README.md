# Class Writer Plugin

[![CI](https://github.com/JavayVeneno/class-writer-plugin/actions/workflows/ci.yml/badge.svg)](https://github.com/JavayVeneno/class-writer-plugin/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![JetBrains Marketplace](https://img.shields.io/badge/JetBrains%20Marketplace-Class%20Writer-orange.svg)](https://plugins.jetbrains.com/plugin/37510-class-writer)

[English](README.md) | [简体中文](README_zh.md)

![Class Writer Banner](docs/images/banner-overview.png)

**Class Writer** is a standalone IntelliJ IDEA plugin for safely modifying `.class` files and text configuration resources inside standalone JARs, WARs, and deeply nested archives (such as Spring Boot executable fat JARs), then rebuilding a verified archive with atomic one-click replacement and rollback.

---

## Visual Overview

### 1-Minute Q-Style Intro Video

https://github.com/user-attachments/assets/a4d0c06d-c1c4-4981-8d29-4820debae08a

| Three Patching Modes | Automated Verification Gate & Rollback |
| :---: | :---: |
| ![Three Patching Modes](docs/images/feature-three-modes.png) | ![Verification Gate & Rollback](docs/images/feature-safety-gate.png) |

---

## Why Class Writer?

Re-packing a JAR with generic ZIP tools frequently breaks real-world Java deployments:

- Spring Boot fat JARs fail at startup if nested `BOOT-INF/lib/*.jar` entries are recompressed instead of kept `STORED`.
- Fully executable Spring Boot JARs lose their prepended `#!/bin/bash` launch script preamble.
- Modifying a class with anonymous/inner classes leaves stale `Foo$1.class` entries behind.
- Compiling with IDEA's bundled JDK 17+ produces bytecode that fails on Java 8 runtimes (`UnsupportedClassVersionError`).
- Signed JARs throw `SecurityException` unless broken signatures are detected and handled properly.
- Overwriting a locked JAR on Windows can fail or corrupt the original file.

**Class Writer** solves all of these inside IntelliJ IDEA.

---

## Features

### 1. Three Class Patching Modes
- **Direct `.class` Import (Hotfix Drop-In)**
  - Select one or more externally compiled `.class` files (including inner classes like `Foo$1.class`).
  - Uses ASM to inspect each class's FQN and bytecode version, automatically locates its exact path across `BOOT-INF/lib/*.jar`, `WEB-INF/lib/*.jar`, and `META-INF/versions/*`, and infers the target layer for newly added inner classes.
  - Built-in decompiled side-by-side Diff preview and bytecode version compatibility warnings.
- **Editable Decompiled Java Source + External `javac`**
  - Opens clean decompiled Java source in an isolated `.java` workspace (compatible alongside visual-folding reader plugins).
  - Automatically repairs deterministic Fernflower array-descriptor cast defects (such as `([[B)` → `(byte[][])`, `([Ljava/lang/String;)` → `(java.lang.String[])`) without touching string literals or comments.
  - Compiles using **Project SDK** or a **Custom JDK** (with optional `-J` JVM arguments and `@argfile` to avoid Windows command-line length limits).
  - Automatically extracts and caches classpath from nested `BOOT-INF/classes`, `BOOT-INF/lib/*.jar`, `WEB-INF/classes`, and `WEB-INF/lib/*.jar`.
  - Automatically aligns target bytecode version (e.g. Java 8) and synchronizes inner/anonymous classes using ASM `InnerClasses` / `NestMembers`.
  - Scrollable compile diagnostics dialog with click-to-jump line navigation and one-click fallback to Javassist patching.
- **Single-Method Bytecode Hot-Patching (Javassist)**
  - Targets a single method by exact JVM descriptor (`setBody`, `insertBefore`, or `insertAfter`) for obfuscated classes where full decompilation cannot be recompiled cleanly.
  - Leaves all other methods, fields, annotations, bridge methods, and classfile version untouched.

### 2. Nested JAR Browser & Text Resource Editing
- Dedicated **Class Writer** bottom ToolWindow to lazily browse arbitrarily nested JARs/WARs/EARs.
- Cross-nested class search (find any FQN across all nested JARs in one search).
- Edit text resources (`application.yml`, `*.properties`, `*.xml`, `META-INF/spring.factories`, etc.) directly in IDEA with native syntax highlighting and Diff.
- Multi-entry **Patch Queue** (`PatchSession`) to stage multiple class/resource changes across an archive and rebuild once.

### 3. Lossless Rebuilding, Verification Gate & Atomic Replacement
- **Raw Stream Copy**: Untouched entries are copied raw via Apache Commons Compress `addRawArchiveEntry` (zero recompression, zero perturbation of non-standard/custom entries, exact entry order preserved).
- **Bottom-Up Nested Reconstruction**: Strictly preserves `STORED` compression + exact size/CRC32 on Spring Boot & WAR nested JARs, preserves executable launch-script preambles, respects `META-INF/versions/<N>` Multi-Release paths, and detects signed layers with safe signature stripping (preserving `Main-Class`, `Start-Class`, and `Spring-Boot-*` headers).
- **Verification Gate**: Before unlocking one-click replacement, automatically runs ASM `CheckClassAdapter` on modified `.class` entries, recursive ZIP/CRC32 verification, `STORED` compliance checks, Manifest attribute checks, and JDK `ZipFile` readability checks.
- **Safe One-Click Replacement & Rollback**: Creates a SHA-256 verified backup before replacing, stages in the same directory for atomic move, gracefully handles Windows file locks without damaging the original file, refreshes IDEA VFS caches, and supports one-click rollback from history.

---

## Installation

1. **From JetBrains Marketplace**: [Class Writer on JetBrains Marketplace](https://plugins.jetbrains.com/plugin/37510-class-writer) (or search for **Class Writer** in `Settings → Plugins → Marketplace` once moderation completes).
2. **From GitHub Releases**: Download `class-writer-plugin-<version>.zip` from [Releases](https://github.com/JavayVeneno/class-writer-plugin/releases), then install via `Settings → Plugins → ⚙️ → Install Plugin from Disk...`.

---

## Building from Source

Requires **JDK 17+**:

```bash
# Run core unit tests and build plugin ZIP
./gradlew :core:test :plugin:buildPlugin --no-daemon

# Optional: enable Aliyun Maven mirror in China
./gradlew :core:test :plugin:buildPlugin -PuseAliyunMirror=true --no-daemon
```

The installable ZIP is generated at:
`plugin/build/distributions/class-writer-plugin-<version>.zip`

---

## Configuration

Open `Settings → Tools → Class Writer`:
- **Compiler JDK**: Follow Project SDK or point to a custom JDK home directory.
- **Extra `javac` / JVM Arguments**: Pass extra compiler flags or `-J...` JVM options (e.g. `-J-javaagent:... -Xlint:none`).
- **Signed Archive Policy**: Prompt (default), automatically strip signatures on modified layers, or keep as-is.
- **Output & Backup Settings**: Output location and maximum retained backups per target archive.

---

## Compliance Notice

This plugin is intended for authorized hotfixing, customization, debugging, and diagnostics of Java applications and libraries. Users are solely responsible for complying with the license terms and authorization policies of any target software or archive.

## License

Licensed under the [Apache License 2.0](LICENSE).
