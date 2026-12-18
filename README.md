<div align="center">

# PlainCraft Exposure Lightroom Crash Fix

**拾光定影（Exposure）暗房快速切换照片崩溃修复 —— 定点 ASM 字节码补丁**

![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-62B47A?style=flat-square)
![Loader Fabric](https://img.shields.io/badge/Loader-Fabric-DBD0B4?style=flat-square)
![Java 21+](https://img.shields.io/badge/Java-21%2B-ED8B00?style=flat-square)
![Type ASM Binary Patch](https://img.shields.io/badge/Type-ASM%20Binary%20Patch-7A5AF8?style=flat-square)
![Target Exposure 1.9.18](https://img.shields.io/badge/Target-exposure--1.9.18-2F81F7?style=flat-square)
![License 未声明](https://img.shields.io/badge/License-%E6%9C%AA%E5%A3%B0%E6%98%8E-lightgrey?style=flat-square)
[![GitHub Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-Exposure-Lightroom-Crash-Fix?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Exposure-Lightroom-Crash-Fix/stargazers)
[![GitHub Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-Exposure-Lightroom-Crash-Fix?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Exposure-Lightroom-Crash-Fix/issues)

</div>

---

## 简介

本仓库不是独立加载的 Fabric 模组，而是一个**离线 ASM 字节码补丁器**，用于直接修补上游 `exposure-fabric-1.21.1-1.9.18` JAR，解决玩家在暗房（Lightroom）界面**快速连续切换照片**时触发的客户端闪退。

### 崩溃症状与堆栈

```text
[Render thread/ERROR]: Reported exception thrown!
net.minecraft.class_148: mouseClicked event handler
Caused by: java.lang.IndexOutOfBoundsException: Index -1 out of bounds for length 16
    at io.github.mortuusars.exposure.world.block.entity.LightroomBlockEntity.setSelectedFrameIndex(LightroomBlockEntity.java:198)
    at io.github.mortuusars.exposure.client.gui.screen.LightroomScreen.changeFrame(LightroomScreen.java:430)
    at io.github.mortuusars.exposure.client.gui.screen.LightroomScreen.method_25402(LightroomScreen.java:402)
```

## 根因分析

1. **`FilmItem.hasFrameAt` 缺失负索引下界校验（根因）**：默认实现仅检查 `getStoredFrames(stack).size() > index`。当胶片共有 16 帧时，`16 > -1` 恒为 `true`，导致 `-1` 通过守卫并在后续 `getStoredFrames(stack).get(-1)` 处抛出越界异常。
2. **`LightroomScreen.changeFrame` 同步竞态**：`PREVIOUS` 分支依赖服务端同步的容器槽位值判断是否为 `0`，而实际索引写入本地 `LightroomBlockEntity`。快速连点时状态短暂不同步，减 `1` 后可能将 `-1` 传入 `setSelectedFrameIndex`。
3. **只修 `hasFrameAt` 会残留脏字段**：`setSelectedFrameIndex(int)` 在守卫之前就会执行 `putfield selectedFrameIndex`，因此需要同步对负输入做下界钳制。

## ASM 字节码补丁机制

补丁入口为 [ExposureLightroomPatch.java](src/main/java/local/plaincraftexposurelightroomfix/ExposureLightroomPatch.java)，基于 **ASM Tree API**（`ClassReader` -> `ClassNode` -> `ClassWriter(ClassWriter.COMPUTE_MAXS)`）对目标 JAR 进行逐条目复制与定点改写：

- **最小改动策略**：仅使用 `COMPUTE_MAXS` 重算操作数栈与局部变量上限，其余方法的 `StackMapTable` 原样保留，在新增守卫分支后显式插入 `FrameNode(Opcodes.F_SAME)`。
- **逐条目时间戳与内容隔离**：仅修改 2 个目标类文件，其余所有条目原封不动保留时间与字节。

| 补丁项 | 目标类与方法（Intermediary） | 插入字节码前缀 | 语义效果 |
| --- | --- | --- | --- |
| **A（根因守卫）** | `FilmItem.hasFrameAt(Lnet/minecraft/class_1799;I)Z` | `ILOAD 2; IFGE original; ICONST_0; IRETURN` | 等价于 `if (index < 0) return false;`，拒绝负索引，`index >= 0` 路径逐指令不变 |
| **C（防脏状态）** | `LightroomBlockEntity.setSelectedFrameIndex(I)V` | `ILOAD 1; IFGE original; ICONST_0; ISTORE 1` | 等价于 `if (index < 0) index = 0;`，防止 `-1` 写入 `selectedFrameIndex` 字段 |

```mermaid
flowchart LR
    IN["基线 JAR (exposure-fabric-1.21.1-1.9.18)"] --> PATCH["ExposureLightroomPatch"]
    PATCH --> OUT["补丁版 JAR"]
    IN --> T1["PatchSelfTest: 指令前缀 + BasicVerifier 数据流校验"]
    OUT --> T1
    IN --> T2["RuntimeBehaviorTest: 动态代理执行 hasFrameAt 默认方法"]
    OUT --> T2
    OUT --> T3["javap -p -c 反汇编 + 全条目 SHA-256 隔离比对"]
```

## 基线 JAR 与环境要求

- **目标基线 JAR**：`exposure-fabric-1.21.1-1.9.18.jar`（已验证原版 SHA-256：`4F6E74DDAF1FD7FE86FF4748553C959F4C5C3A32708B7C9AB93BF0873337D51C`；若缺失 `FilmItem.class` 或 `LightroomBlockEntity.class` 或目标方法签名不匹配，补丁器将主动抛错退出）。
- **工具链依赖**：JDK 21（`javac`、`java`、`javap`）、ASM JARs（`build_patch.py` 通过 `ASM_DIR` 加载）、以及运行 `RuntimeBehaviorTest` 时用于类型解析的 Fabric Intermediary Minecraft 1.21.1 JAR（可通过 `-DmcJar=<路径>` 覆盖）。
- **注意**：[build_patch.py](build_patch.py) 与 [RuntimeBehaviorTest.java](src/test/java/local/plaincraftexposurelightroomfix/RuntimeBehaviorTest.java) 中包含环境相关的默认工具路径；若在其他机器运行，请按实际环境调整工具路径或传入 `-DmcJar`。

## 构建与全量验证

使用 [build_patch.py](build_patch.py) 执行一键编译、打补丁与 6 步自动校验（任一步失败即非零退出）：

```powershell
chcp 65001 | Out-Null
$env:PYTHONIOENCODING='utf-8'
python build_patch.py "<原版 exposure jar 路径>" ".\build\exposure-fabric-1.21.1-1.9.18-plaincraft-lightroom-crashfix.jar"
```

### 验证内容与测试套件

| 验证步骤 | 实现位置 | 检查内容 |
| --- | --- | --- |
| **1. 离线编译** | [build_patch.py](build_patch.py) | 使用 JDK 21 + ASM 编译补丁器与两个测试类 |
| **2. 定点改写** | [ExposureLightroomPatch.java](src/main/java/local/plaincraftexposurelightroomfix/ExposureLightroomPatch.java) | 注入补丁 A 与补丁 C 并生成输出 JAR |
| **3. 指令与数据流自检** | [PatchSelfTest.java](src/test/java/local/plaincraftexposurelightroomfix/PatchSelfTest.java) | 使用 ASM `BasicVerifier` 对原版与补丁版方法做栈/局部变量自洽校验，并逐条断言前缀指令与原逻辑保留（原版与补丁版合计 22 项断言） |
| **4. 运行时行为验证** | [RuntimeBehaviorTest.java](src/test/java/local/plaincraftexposurelightroomfix/RuntimeBehaviorTest.java) | 现场生成 `net.minecraft.class_1799` 存根 JAR，用 `URLClassLoader` + 动态代理 `InvocationHandler.invokeDefault` 真正执行 `FilmItem.hasFrameAt`，对比原版与补丁版在 `index = -1, 0, 1, 15, 16` 的返回值（10 项断言） |
| **5. 字节码反汇编** | [build_patch.py](build_patch.py) | 调用 `javap -p -c` 输出两处注入后的真实字节码 |
| **6. 逐条目 SHA-256 比对** | [build_patch.py](build_patch.py) | 断言总条目数一致且**仅有** `FilmItem.class` 与 `LightroomBlockEntity.class` 发生字节变化 |

### 历史验证记录（基于 1.9.18 基线）

- `PatchSelfTest`：22 / 22 通过
- `RuntimeBehaviorTest`：10 / 10 通过（`index = -1` 由原版 `true` 修正为 `false`，`0 / 1 / 15` 保持 `true`，`16` 保持 `false`）
- 产物条目数：`1187 -> 1187`，补丁版 JAR SHA-256：`6D6544029E009F6A0EFB93C35F0860F5440D74BC265B5411D758576CF96DF642`

### 部署与回退

- **部署**：Exposure 为双端模组，需要将输出的 `exposure-fabric-1.21.1-1.9.18-plaincraft-lightroom-crashfix.jar` 替换原版 JAR（建议将原版重命名为 `.bak` 保留），并同步至客户端与服务端（或内置服务端）`mods` 目录。
- **回退**：移除补丁 JAR 并恢复原版 `exposure-fabric-1.21.1-1.9.18.jar` 即可。

## 目录结构

```text
plaincraft-exposure-lightroom-crash-fix/
├── .github/
│   ├── ISSUE_TEMPLATE/
│   │   ├── bug_report.md
│   │   └── feature_request.md
│   └── PULL_REQUEST_TEMPLATE.md
├── src/
│   ├── main/java/local/plaincraftexposurelightroomfix/
│   │   └── ExposureLightroomPatch.java   # ASM 字节码补丁器
│   └── test/java/local/plaincraftexposurelightroomfix/
│       ├── PatchSelfTest.java            # 指令级断言 + BasicVerifier 数据流校验
│       └── RuntimeBehaviorTest.java      # 动态代理执行默认方法验证
├── .gitattributes
├── .gitignore
└── build_patch.py                        # 一键构建与 6 步自动校验脚本
```

## 许可证

本仓库源码与脚本中未包含 `LICENSE` 文件与许可证声明（**未声明**），仅限 PlainCraft /「云游四海」整合包内部维护与构建使用；补丁目标本身归属于上游 Exposure 模组。
---

## 🧩 云游四海生态

本项目属于 **[云游四海（PlainCraft）](https://github.com/My-World-Traveling-the-World)** Minecraft 1.21.1 Fabric 开源模组生态：

- 🌏 **[云游四海组织主页](https://github.com/My-World-Traveling-the-World)** — 全生态 44 个公开模组/组件索引与世界生成架构总览
- 🔌 **[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)** — 公共世界生成与负载协同前置契约（`roadweaver_api`）
- 🌊 **[Streams-Reflowing](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)** → 🏯 **[PlainCraft-Great-Wall](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)** → 🛤️ **[Roadweaver-Remastered](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered)** — 主世界严格串行生成核心三部曲
