# Class Writer Plugin

[![CI](https://github.com/JavayVeneno/class-writer-plugin/actions/workflows/ci.yml/badge.svg)](https://github.com/JavayVeneno/class-writer-plugin/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![JetBrains Marketplace](https://img.shields.io/badge/JetBrains%20Marketplace-Class%20Writer-orange.svg)](https://plugins.jetbrains.com/plugin/37510-class-writer)

[English](README.md) | [简体中文](README_zh.md)

![Class Writer 封面](docs/images/banner-overview.png)

**Class Writer** 是一款独立的 IntelliJ IDEA 插件：面向合法授权场景下的定制开发、紧急热修与依赖诊断，安全修改独立 `.class`、普通 JAR 以及多层嵌套 JAR（如 Spring Boot 可执行 Fat JAR / WAR）中的类与文本配置，经自动完整性门禁校验后生成新包，并提供带自动备份与一键回滚的原子替换能力。可与 `class-reader-plugin` 同时安装、零冲突共存。

---

## 视觉概览

### 一分钟 Q 版视频介绍

https://github.com/user-attachments/assets/a4d0c06d-c1c4-4981-8d29-4820debae08a

| 三种 Class 变更入口 | 自动验证门禁与安全一键回滚 |
| :---: | :---: |
| ![三种修改入口](docs/images/feature-three-modes.png) | ![安全验证门禁](docs/images/feature-safety-gate.png) |

---

## 核心特性

### 1. 三种 Class 变更入口
- **直接导入外部 `.class` 替换（适合热修 `.class` 快速合入）**
  - 支持同时多选主类及关联内部类（如 `Foo.class` + `Foo$1.class`）；
  - 通过 ASM 读取类全限定名与字节码版本，自动跨 `BOOT-INF/lib/*.jar`、`WEB-INF/lib/*.jar`、`META-INF/versions/*` 精准定位目标路径，并自动为新增内部类推断落点层级；
  - 内置新旧类反编译 Diff 对比与字节码版本兼容性预警。
- **反编译源码编辑 + 外部 `javac` 重编译（适合定制开发与合入代码片段）**
  - 提取纯净未折叠的反编译 Java 源码到独立临时 `.java` 工作区；
  - 自动修复常见 Fernflower 反编译数组强转语法缺陷（如 `([[B)` → `(byte[][])`、`([Ljava/lang/String;)` → `(java.lang.String[])`），严格跳过字符串字面量与注释；
  - 支持调用 **Project SDK** 或 **自定义 JDK** 的外部 `javac`（支持 `-J-javaagent:...` 等额外 JVM 参数，并通过 `@argfile` 避免 Windows 命令行超长，兼容中文 Windows 报错编码无乱码）；
  - 自动从项目依赖及外层 Fat JAR 的 `BOOT-INF/classes`、`BOOT-INF/lib/*.jar`、`WEB-INF/lib/*.jar` 提取并缓存编译 Classpath；
  - 自动对齐目标字节码版本（如 Java 8），基于 ASM `InnerClasses` / `NestMembers` 精准清理旧的失效 `$*.class` 并同步写入全部新内部类；
  - 可滚动编译错误弹窗，支持双击错误项直跳对应行，并可一键切换单方法热补丁。
- **单方法热补丁（Javassist，混淆类兜底）**
  - 针对强混淆类整类反编译编不过的场景，按精确 JVM 描述符选中单个重载方法（支持替换方法体、开头插入、末尾插入），其余方法、字段、注解与字节码版本 100% 保持原样，支持试编译反编译 Diff 预览。

### 2. 嵌套 JAR 浏览器与文本资源编辑
- 底部 `Class Writer` 面板支持打开本地任意 JAR / WAR / EAR / CLASS，无限层级懒加载展开嵌套归档；
- 支持 **跨嵌套 JAR 搜索类名**；
- 支持直接双击或右键编辑归档及嵌套归档内的文本配置（`application.yml`、`*.properties`、`*.xml`、`META-INF/spring.factories` 等），保留原生语法高亮与内容 Diff；
- 支持 **变更队列（Patch Session）**：对同一个 Fat JAR 连续修改多个类和配置，一次性完成无损重建。

### 3. 嵌套 JAR 无损重建、验证门禁与安全替换
- **未修改条目 Raw Copy 原始流拷贝**：基于 Apache Commons Compress `addRawArchiveEntry`，未改动的普通条目、嵌套 JAR 以及自定义/非标准条目字节级原样拷贝，零重压、零扰动、顺序完全保真；
- **Spring Boot / WAR 规范保真**：自底向上递归重建，严格保持 `BOOT-INF/lib/*.jar`、`WEB-INF/lib/*.jar` 的 `STORED`（不压缩）模式与精确 CRC32，原样保留 executable JAR 头部 `#!/bin/bash` 启动脚本；
- **Multi-Release & 签名检测**：按精确路径修改 `META-INF/versions/<N>/...`；检测到签名 JAR 时明确提示，支持安全剥离受影响层签名文件及 Manifest Digest（完整保留 `Main-Class`/`Start-Class`/`Spring-Boot-*` 属性）；
- **强制验证门禁**：自动执行 ASM `CheckClassAdapter`（仅检查本次变更的 `.class`）、递归 ZIP/CRC32 校验、`STORED` 规范校验、Manifest 启动头校验与 JDK `ZipFile` 兼容读取校验，**全部通过才解锁一键替换**；
- **安全一键替换与回滚**：先生成带时间戳的新 JAR；替换前强制备份原文件并核对 SHA-256；采用同目录临时文件 + 原子移动，Windows 下如被外部 Java 进程占用则安全中止并提示重试（绝不写坏原文件），替换后自动刷新 IDEA VFS 视图，并支持在「备份与回滚」面板随时一键还原。

---

## 本地构建与测试

需要 **JDK 17+**：

```powershell
# 标准构建（运行核心单元测试并打包插件 ZIP）
./gradlew :core:test :plugin:buildPlugin --no-daemon

# 国内网络可选开启阿里云 Maven 镜像加速
./gradlew :core:test :plugin:buildPlugin -PuseAliyunMirror=true --no-daemon
```

产物目录：`plugin/build/distributions/class-writer-plugin-<version>.zip`，在 IDEA 中通过 `Settings → Plugins → ⚙️ → Install Plugin from Disk...` 安装。

---

## 合规声明

本插件定位于合法授权范围内的 Java 应用热修、定制开发、问题排查与依赖诊断工具，请严格遵守目标软件及归档文件的许可协议与使用授权。

## 开源协议

基于 [Apache License 2.0](LICENSE) 开源。
