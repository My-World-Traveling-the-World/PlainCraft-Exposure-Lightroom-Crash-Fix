# plaincraft-exposure-lightroom-crash-fix

拾光定影（Exposure）**暗房快速切换照片崩溃**修复 —— 对第三方 jar 的定点字节码补丁。

## 症状

群友在暗房（Lightroom）里**快速连续切换照片**时闪退，可复现，已触发两次。

```
[Render thread/ERROR]: Reported exception thrown!
net.minecraft.class_148: mouseClicked event handler
Caused by: java.lang.IndexOutOfBoundsException: Index -1 out of bounds for length 16
    at io.github.mortuusars.exposure.world.block.entity.LightroomBlockEntity.setSelectedFrameIndex(LightroomBlockEntity.java:198)
    at io.github.mortuusars.exposure.client.gui.screen.LightroomScreen.changeFrame(LightroomScreen.java:430)
    at io.github.mortuusars.exposure.client.gui.screen.LightroomScreen.method_25402(LightroomScreen.java:402)
```

- 版本：`exposure-fabric-1.21.1-1.9.18`
- 玩家：`Yumi_33`；机器 `i5-12600KF / RTX 4060 Laptop`
- 日志：`C:\Users\18364\Desktop\latest.log`（2026-09-26，闪退于 `15:33:22`）

## 根因（三层，均已用字节码/运行时取证）

**① `FilmItem.hasFrameAt` 的守卫对负索引完全失效（真正的缺陷点）**

`FilmItem.java:48` 的默认实现是：

```java
default boolean hasFrameAt(ItemStack stack, int index) {
    return getStoredFrames(stack).size() > index;   // 只比 size，不检查 index >= 0
}
```

`size() = 16 > -1` **恒为 true** ⇒ 传 `-1` 也放行。于是上层接着执行
`getStoredFrames(stack).get(-1)` → `IndexOutOfBoundsException: Index -1`。

**② `changeFrame` 的 `PREVIOUS` 分支没有下界夹取**

`LightroomScreen.java:416-430`：

```
PREVIOUS 分支：getSelectedFrame() != 0 就继续 → 但减 1 后可能是 -1
NEXT   分支：用 getSelectedFrame() == totalFramesCount-1 判上界
```

`getSelectedFrame()` 走的是**服务端同步**来的 `data` 槽位
（`LightroomBlockEntity$1.method_17390` → `class_3913` 容器数据），
而真正做 `List.get()` 用的是**本地** `LightroomBlockEntity.getSelectedFrameIndex()`。
两者在快速连点时会短暂不同步 ⇒ `-1` 得以下传。

**③ 为什么"切快一点"才崩**：慢速点击时每次都有足够时间完成服务端同步，
只有连续快速切换才会落进上述同步窗口。

> ⚠️ 上游 1.9.19（2026-09-23）的 changelog **没有**任何 Lightroom / 越界相关修复，
> 升级不能解决本问题。本补丁针对 1.9.18 制作。

## 补丁内容（A + C）

| # | 目标 | 注入 | 作用 |
|---|---|---|---|
| **A** | `FilmItem.hasFrameAt(ItemStack,int)` | `if (index < 0) return false;` | **根因修复**：拒绝非法负索引 |
| **C** | `LightroomBlockEntity.setSelectedFrameIndex(int)` | `if (index < 0) index = 0;` | **防脏状态**：该方法在守卫**之前**就 `putfield selectedFrameIndex`，只修 A 会残留永久 `-1` 字段（后续 NEXT 从 -1 起算，状态错乱） |

两者都是**只收紧非法输入**：`index >= 0` 的合法路径逐指令不变。

### 补丁后字节码

```
public default boolean hasFrameAt(net.minecraft.class_1799, int);
   0: iload_2
   1: ifge          6          <-- 新增
   4: iconst_0                 <-- 新增
   5: ireturn                  <-- 新增
   6: aload_0                  <-- 以下为原逻辑，未改
   7: aload_1
   8: invokeinterface getStoredFrames
  13: invokeinterface List.size
  18: iload_2
  19: if_icmple     26
  ...

public void setSelectedFrameIndex(int);
   0: iload_1
   1: ifge          6          <-- 新增
   4: iconst_0                 <-- 新增
   5: istore_1                 <-- 新增
   6: aload_0                  <-- 以下为原逻辑，未改
   7: getfield      selectedFrameIndex
  10: iload_1
  11: if_icmpeq     23
  14: aload_0
  15: iload_1
  16: putfield      selectedFrameIndex
  19: aload_0
  20: invokevirtual stopPrintingProcess
```

## 构建 / 验证

```powershell
chcp 65001 | Out-Null
$env:PYTHONIOENCODING='utf-8'
python build_patch.py `
  "D:\minecraft\Plain Craft Launcher 2\.minecraft\versions\【云游四海】WAYFARING\mods\[拾光定影] exposure-fabric-1.21.1-1.9.18.jar" `
  ".\build\exposure-fabric-1.21.1-1.9.18-plaincraft-lightroom-crashfix.jar"
```

脚本做 6 件事，任一步失败即非零退出并打印「请勿部署」：

1. `javac` 编译补丁器与自检（JDK 21 + 本机缓存 ASM 9.10.1，**全程离线**）
2. 对原版 jar 打补丁（ASM tree API，`COMPUTE_MAXS`，逐条目复制、保留时间戳）
3. **PatchSelfTest**：指令级断言（前缀逐条比对）+ `BasicVerifier` 数据流校验
4. **RuntimeBehaviorTest**：**真正加载并执行**补丁后的默认方法本体
5. 反汇编展示两处注入
6. 逐条目 SHA-256 比对，断言**只有目标 2 个类**变化

### 验证结果（2026-09-26）

- PatchSelfTest：**22 / 22 通过**（含原版反证：原版无该守卫）
- RuntimeBehaviorTest：**10 / 10 通过** —— 真正执行字节码的结果：

  | `index` | 补丁版 | 原版 | 说明 |
  |---|---|---|---|
  | **-1** | **false** | **true** | 崩溃输入：原版放行（根因），补丁版拒绝 |
  | 0 / 1 / 15 | true | true | 合法下标，**两版行为完全一致** |
  | 16 | false | false | 上界越界，**两版行为完全一致** |

- 条目数 1187 → 1187，字节变化仅 `FilmItem.class`、`LightroomBlockEntity.class`

> RuntimeBehaviorTest 需要真实 intermediary MC jar 仅用于**解析类型**（`-DmcJar=` 可覆盖），
> 不需要启动游戏。

## 产物

- **原版 SHA-256**：`4F6E74DDAF1FD7FE86FF4748553C959F4C5C3A32708B7C9AB93BF0873337D51C`
- **补丁版 SHA-256**：`6D6544029E009F6A0EFB93C35F0860F5440D74BC265B5411D758576CF96DF642`
- 文件名：`exposure-fabric-1.21.1-1.9.18-plaincraft-lightroom-crashfix.jar`（**故意与上游原名不同**：
  本补丁直接替换第三方主 jar，改名可在 mods 目录里一眼区分，避免与将来上游升级混淆）
- 部署位置：客户端 mods（原 jar 转 `.bak`）+ 内置服务端需同步（Exposure 是双端 mod）

## 目录结构

```
plaincraft-exposure-lightroom-crash-fix/
├── src/main/java/local/plaincraftexposurelightroomfix/
│   └── ExposureLightroomPatch.java    # ASM 补丁器（源码保留）
├── src/test/java/local/plaincraftexposurelightroomfix/
│   ├── PatchSelfTest.java             # 指令断言 + 数据流校验
│   └── RuntimeBehaviorTest.java       # 运行时行为验证
├── build_patch.py                     # 一键构建 + 全量验证
└── README.md
```

## 回退

客户端 mods 内 `[拾光定影] exposure-fabric-1.21.1-1.9.18.jar.bak` 改回活动名，
并移除补丁版 jar 即可。

## 待真机验证

进暗房 → **快速连续切换照片**（原本的复现操作，连点十余次），确认：
1. 不再闪退；
2. 正常切换（index 0..15）照片显示与之前完全一致；
3. 切到第一张后再按"上一张"（原本触发 -1 的路径）不崩、画面保持在第 0 张。
