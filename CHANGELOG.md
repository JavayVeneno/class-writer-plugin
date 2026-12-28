# Changelog

All notable changes to this project will be documented in this file.

## [0.1.1] - 2026-12-28

### Added
- **Compiler-Guided Generic Type-Erasure Auto-Fixer (`CompilerGuidedSourceFixer`)** (#1):
  - Iteratively probes `javac` with the full classpath and parses structured line/column/`required`/`found` diagnostics to automatically repair decompiled generic-erasure compile errors:
    - Parameterized/erased assignment, return, and method argument mismatches (inserting safe `(TargetType)(Object)(expr)` bridge casts).
    - Raw `for-each` iterables including nested inner types such as `Map.Entry<K, V>`.
    - Java 8 Stream `.collect(...)` & Lambda return inference mismatches (extracting declared LHS or enclosing method return types).
    - Wildcard capture (`CAP#1`), primitive unboxing from `Object`, out-of-bounds type arguments, unmarked synthetic bridge method erasure clashes, and invalid `@Override` annotations.
  - Built-in regression guard reverts any pass that fails to reduce error count or introduces syntax errors, and applies editor updates as a single undoable IDE command (`Ctrl+Z`).
- One-click **"智能修复泛型/语法并重试"** button directly inside `CompileErrorDialog`.

### Fixed
- Expanded `DecompiledSourceSanitizer` to also repair `(<nulltype>)` casts and `$FF: bridge method` duplicates.
- Removed scheduled-for-removal `TextFieldWithBrowseButton.addBrowseFolderListener` usage in `ClassWriterConfigurable` for zero Plugin Verifier warnings across IDEA 2022.3 – 2026.2+.

## [0.1.0] - 2026-12-19

### Added
- Lossless bottom-up nested JAR rebuilder (`NestedJarRebuilder`) powered by Apache Commons Compress raw stream copying:
  - Preserves `STORED` compression and exact CRC32 on `BOOT-INF/lib/*.jar` and `WEB-INF/lib/*.jar`.
  - Preserves executable Spring Boot JAR shell launch-script preambles.
  - Supports arbitrarily deeply nested JARs, Multi-Release JARs, and safe digital signature detection/stripping.
- Automated `ArchiveVerifier` gate checking modified `.class` bytecode via ASM, recursive ZIP/CRC32 integrity, `STORED` compliance, Manifest attributes, and JDK `ZipFile` readability.
- Windows-safe atomic replacement (`SafeJarReplacer`) with SHA-256 verified backups and one-click rollback (`BackupManager`).
- Three class modification workflows:
  - Direct `.class` file import with automatic nested archive matching, version checks, and decompiled side-by-side Diff.
  - Editable decompiled `.java` workspace compiled via external Project SDK or Custom JDK `javac` (with `@argfile`, UTF-8/GB18030 diagnostics decoding, automatic Fernflower array-descriptor cast sanitizer, nested classpath extraction, target version alignment, and inner class synchronization).
  - Javassist single-method hot-patching (`setBody` / `insertBefore` / `insertAfter`) with Diff preview for obfuscated classes.
- Nested JAR browser ToolWindow with cross-nested class search, text resource editing (`application.yml`, `*.properties`, `*.xml`, etc.), multi-entry patch queue, and backup/rollback history.
