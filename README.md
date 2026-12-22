# SoDecompiler

一个能在 Android 手机上离线打开 `.so` 原生库、做 ELF 解析、原生指令反汇编、并生成伪 C 风格源代码视图的小工具。

> 注意：这是一个**轻量级手机端反汇编 / 伪代码查看器**，不是 IDA / Ghidra 级别的完整反编译器。
> 真正的"从机器码还原完整 C 源码"需要重型数据流/类型分析，手机端无法实时完成；
> 本工具做的是：**ELF 解析 + ARM64/ARM32 反汇编 + 模式匹配生成可读伪 C 视图**。

## 功能

- 打开任意 `.so` 文件（通过系统文件选择器，支持 SAF）
- ELF 解析：架构、入口点、节区、本地符号表、动态符号表、`DT_NEEDED` 依赖库、SONAME
- 函数列表：自动列出所有导出/本地函数符号
- 三个视图：
  - **概览**：ELF 元信息、节区、依赖
  - **汇编**：选中函数的逐指令反汇编（ARM64 / ARM32-Thumb）
  - **伪 C**：把反汇编结果按模式匹配渲染成类 C 代码
    - `BL target` → `func_name(...)`
    - `RET` → `return;`
    - `B.cond` / `CBZ` / `CBNZ` → `if (...) goto loc_xxx;`
    - `ADRP + ADD` 对自动折叠成绝对地址，并解析为符号名
- 一键导出当前视图为 `.txt`

## 技术栈

- Kotlin + Jetpack Compose (Material3)
- minSdk 24 / targetSdk 34
- 纯 Kotlin 实现，**无 NDK、无 native 依赖、无网络权限**，装到手机即可离线用

## 目录结构

```
SoDecompiler/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/sodecompiler/app/
        │   ├── MainActivity.kt              # Compose UI
        │   ├── elf/
        │   │   ├── Elf.kt                   # 数据模型
        │   │   └── ElfParser.kt             # ELF 32/64 位解析
        │   ├── disasm/
        │   │   ├── Instr.kt
        │   │   ├── Arm64Disassembler.kt     # AArch64 简化解码
        │   │   ├── Arm32Disassembler.kt     # Thumb 简化解码
        │   │   └── Disassembler.kt          # 门面
        │   └── pseudo/
        │       └── PseudoGenerator.kt       # 伪 C 生成
        └── res/
```

## 如何编译成 APK

### 方式 A：Android Studio（推荐）

1. 安装 Android Studio Hedgehog (2023.1) 或更新版本。
2. 菜单 `File → Open`，选择本目录 `SoDecompiler/`。
3. 首次打开会自动下载 Gradle 8.7 和 AndroidX 依赖（需要网络）。
4. 菜单 `Build → Build Bundle(s) / APK(s) → Build APK(s)`。
5. 生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，拷到手机安装即可。

### 方式 B：命令行

```bash
cd SoDecompiler
# 如果没有 gradlew 脚本，先在 Android Studio 里打开一次让它生成 wrapper，
# 或直接用本机 gradle：
gradle :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

安装到已连接的手机：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 使用

1. 启动 App。
2. 点右上角文件夹图标，选一个 `.so` 文件。
3. 上方函数列表点选一个函数（例如 `JNI_OnLoad`、`Java_com_xxx` 或你关心的导出符号）。
4. 底部切换 **汇编 / 伪C** 标签查看。
5. 右上角保存图标可导出当前视图为文本。

## 已知限制（诚实说明）

- **不是完整反编译器**。伪 C 是基于指令模式匹配的，不会做变量类型恢复、SSA、控制流结构还原；复杂函数（内联展开、优化过的代码）仍会看到大量 `// 汇编注释`。
- ARM64 反汇编只覆盖常用整数/分支/load-store 指令，未识别的指令会回退为 `.word 0xXXXXXXXX`。ARM32 是 Thumb 简版。
- 没有符号表的 stripped `.so` 只能看到 `sub_xxxxxxxx` 形式的函数名。
- 不处理控制流 flattening、加壳、VMProtect 类混淆。

## 想升级成"真·反编译"路线

手机端要达到接近 IDA 的伪 C 质量，可行的演进方向：

1. **把 Capstone 反汇编引擎通过 NDK 编进 APK**（替换本项目的手写解码器），拿到 100% 准确的指令流。
2. **集成 retdec / Ghidra headless 不现实**（太重），但可以：
   - 在 PC 上预跑 Ghidra headless 导出 .c 文件，手机端只做查看器；或
   - 用基于 JVM 的轻量分析库（如 enjarify 不适用原生；可调研 `procyon`/`cfr` 只对 Java 字节码）。
3. **JNI/Java 源码方向**：如果目标其实是 APK 里的 Java 层，应该用 jadx，而不是反编译 .so；.so 是原生机器码，不可能还原成原始 Java。

## 除反汇编之外的能力（当前版本）

本仓库不只是 `.so` 查看器，还包含一套手机上运行的 **AI 助手 + 终端桥**：

- **AI 助手面板**：接 OpenAI 兼容接口（也支持自建中转，见 `server/`），可对话、可调 34 个工具
- **工具调用**：文件读写 / 搜索 / 正则替换 / 十六进制编辑 / 字符串扫描 / 反汇编 / APK 结构解析 / NBT 编辑
- **终端桥**：通过 Termux（或内置 pty）执行 shell，长命令自动落盘成 `.sh` 再执行
- **写入通道**：`file_write_reply`（把模型回复里的代码块原样搬进文件）、`lines` 数字层级缩进、`asset_run`（跑 APK 内置脚本）—— 专门解决大模型在工具参数里把缩进压平的问题
- **远程控制**（需用户显式开启 + 无障碍授权）：HTTP 接口 `/tap` `/input` `/key` `/del` `/deleteLine` `/help` 等，可在局域网内由另一台设备操控本机
- **内置脚本**：`app/src/main/assets/scripts/`，随包分发，不经模型转写，缩进不会出错

## 编译

```bash
# 需要 JDK 17 与 Android SDK（ANDROID_HOME 或 local.properties 里的 sdk.dir）
./gradlew :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

`gradle/wrapper/gradle-wrapper.properties` 用的是国内镜像地址，可自行改回 `services.gradle.org`。

## 安全与合规声明

- App 内的 `shell`、`file_write`、远程控制接口都属于**高风险能力**，默认需要用户在设置里手动开启；
  远程控制还依赖无障碍服务授权，未授权时不工作。
- 请在**自己拥有或已获授权**的设备上使用。用于未授权设备可能违法。
- `server/` 里的中转服务只从环境变量读 `LLM_API_KEY` / `APP_SECRET`，仓库里没有任何真实密钥；
  自建时请务必设置自己的环境变量，不要把 Key 写进代码或客户端。
- 本项目不提供任何绕过授权、破解他人应用的能力。

## License

仅用于学习与个人研究。
