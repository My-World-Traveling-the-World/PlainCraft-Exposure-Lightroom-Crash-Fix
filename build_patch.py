#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
拾光定影（Exposure）暗房快速切换照片崩溃修复 —— 一键构建 + 全量验证。

用法：
    python build_patch.py <原版 exposure jar> <输出 jar>

流程（全离线，只用本机缓存 JDK 21 + ASM 9.10.1）：
    1) 编译补丁器
    2) 打补丁，产出新 jar
    3) PatchSelfTest    —— 指令级断言 + 数据流校验（栈自洽）
    4) RuntimeBehaviorTest —— 真正加载并执行补丁后的默认方法本体
    5) 反汇编展示两处注入
    6) 逐条目 SHA-256 比对，证明只有目标 2 个类变化

任一步失败即非零退出，并明确打印「请勿部署」。
"""

import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

JDK = r"C:\Program Files\Java\jdk-21"
JAVAC = os.path.join(JDK, "bin", "javac.exe")
JAVAP = os.path.join(JDK, "bin", "javap.exe")
JAVA = os.path.join(JDK, "bin", "java.exe")

ASM_DIR = r"D:\minecraft\Plain Craft Launcher 2\.minecraft\libraries\org\ow2\asm"
MC_JAR = (
    r"C:\Users\18364\.gradle\caches\fabric-loom\minecraftMaven\net\minecraft"
    r"\minecraft-merged-intermediary"
    r"\1.21.1-net.fabricmc.yarn.1_21_1.1.21.1+build.3-v2"
    r"\minecraft-merged-intermediary-1.21.1-net.fabricmc.yarn.1_21_1.1.21.1+build.3-v2.jar"
)

FILM_ITEM = "io/github/mortuusars/exposure/world/item/FilmItem.class"
LIGHTROOM = "io/github/mortuusars/exposure/world/block/entity/LightroomBlockEntity.class"

MAIN_CLASS = "local.plaincraftexposurelightroomfix.ExposureLightroomPatch"
SELF_TEST = "local.plaincraftexposurelightroomfix.PatchSelfTest"
RUNTIME_TEST = "local.plaincraftexposurelightroomfix.RuntimeBehaviorTest"


def asm_cp():
    jars = []
    for base, _d, files in os.walk(ASM_DIR):
        for f in files:
            if f.endswith(".jar"):
                jars.append(os.path.join(base, f))
    if not jars:
        raise RuntimeError("未找到 ASM jar: " + ASM_DIR)
    return os.pathsep.join(sorted(jars))


def run(cmd, label=None, check=True):
    if label:
        print(f"\n### {label}")
    print("+ " + " ".join(str(c) for c in cmd))
    r = subprocess.run(cmd, text=True, encoding="utf-8", errors="replace")
    if check and r.returncode != 0:
        raise SystemExit(f"\n[FAIL] 上一步失败（exit={r.returncode}），请勿部署。")
    return r.returncode


def sha256_file(path):
    with open(path, "rb") as fh:
        return hashlib.sha256(fh.read()).hexdigest().upper()


def entry_hashes(path):
    out = {}
    with zipfile.ZipFile(path) as z:
        for info in z.infolist():
            out[info.filename] = hashlib.sha256(z.read(info.filename)).hexdigest().upper()
    return out


def disassemble(jar, cls, needle, count=14):
    r = subprocess.run([JAVAP, "-p", "-c", "-cp", jar, cls],
                       capture_output=True, text=True, encoding="utf-8", errors="replace")
    lines = r.stdout.splitlines()
    for i, ln in enumerate(lines):
        if needle in ln:
            return lines[i:i + count]
    return []


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    src = os.path.abspath(sys.argv[1])
    dst = os.path.abspath(sys.argv[2])
    if not os.path.isfile(src):
        print(f"原版 jar 不存在: {src}")
        return 2

    root = os.path.dirname(os.path.abspath(__file__))
    main_src = os.path.join(root, "src", "main", "java")
    test_src = os.path.join(root, "src", "test", "java")
    work = tempfile.mkdtemp(prefix="exposure-fix-")
    classes = os.path.join(work, "classes")
    test_classes = os.path.join(work, "test-classes")
    os.makedirs(classes, exist_ok=True)
    os.makedirs(test_classes, exist_ok=True)

    try:
        cp = asm_cp()

        # 1) 编译
        srcs = [os.path.join(b, f) for b, _d, fs in os.walk(main_src) for f in fs if f.endswith(".java")]
        run([JAVAC, "-encoding", "UTF-8", "--release", "21", "-cp", cp, "-d", classes] + srcs,
            f"1) 编译补丁器（{len(srcs)} 个源文件）")

        tsrces = [os.path.join(b, f) for b, _d, fs in os.walk(test_src) for f in fs if f.endswith(".java")]
        run([JAVAC, "-encoding", "UTF-8", "--release", "21", "-cp", cp, "-d", test_classes] + tsrces,
            f"1b) 编译自检（{len(tsrces)} 个源文件）")

        # 2) 打补丁
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        run([JAVA, "-cp", os.pathsep.join([classes, cp]), MAIN_CLASS, src, dst],
            "2) 对原版 jar 打补丁")

        # 3) 指令级 + 数据流自检
        run([JAVA, "-Dfile.encoding=UTF-8", "-Xverify:all",
             "-cp", os.pathsep.join([test_classes, cp]), SELF_TEST, src, dst],
            "3) 补丁自检（指令断言 + 数据流校验）")

        # 4) 运行时行为验证
        run([JAVA, "-Dfile.encoding=UTF-8", "-Xverify:all", f"-DmcJar={MC_JAR}",
             "-cp", os.pathsep.join([test_classes, cp]), RUNTIME_TEST, src, dst],
            "4) 运行时行为验证（真正执行补丁后的方法本体）")

        # 5) 反汇编展示
        print("\n### 5) 补丁后字节码（两处注入）")
        for label, cls, needle in (
            ("FilmItem.hasFrameAt（A：根因守卫）",
             "io.github.mortuusars.exposure.world.item.FilmItem", "hasFrameAt"),
            ("LightroomBlockEntity.setSelectedFrameIndex（C：防脏状态）",
             "io.github.mortuusars.exposure.world.block.entity.LightroomBlockEntity",
             "setSelectedFrameIndex"),
        ):
            print(f"\n  --- {label} ---")
            for ln in disassemble(dst, cls, needle):
                print("   " + ln)

        # 6) 逐条目比对
        print("\n### 6) 逐条目 SHA-256 比对")
        a, b = entry_hashes(src), entry_hashes(dst)
        only_a = sorted(set(a) - set(b))
        only_b = sorted(set(b) - set(a))
        diff = sorted(k for k in set(a) & set(b) if a[k] != b[k])
        print(f"   原版条目={len(a)}  新 jar 条目={len(b)}")
        print(f"   仅原版有 : {only_a}")
        print(f"   仅新版有 : {only_b}")
        print(f"   字节变化 ({len(diff)}):")
        for k in diff:
            print(f"     {k}")

        expect = {FILM_ITEM, LIGHTROOM}
        only_expected = set(diff) == expect and not only_a and not only_b
        print(f"\n   仅目标 2 类变化且条目数一致: {'OK' if only_expected else 'FAIL'}")

        print("\n### 结果")
        print(f"   原版 SHA-256: {sha256_file(src)}")
        print(f"   新版 SHA-256: {sha256_file(dst)}")
        print(f"   输出        : {dst}  ({os.path.getsize(dst)} 字节)")

        if not only_expected:
            print("\n[FAIL] 变化条目不是预期的 2 个类，请勿部署。")
            return 1
        print("\n[PASS] 构建 + 全部验证通过，可部署。")
        return 0
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
