package local.plaincraftexposurelightroomfix;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 拾光定影（Exposure）暗房快速切换照片崩溃修复 —— 对第三方 jar 做定点字节码补丁。
 *
 * <p>崩溃：{@code IndexOutOfBoundsException: Index -1 out of bounds for length 16}
 * at {@code LightroomBlockEntity.setSelectedFrameIndex(LightroomBlockEntity.java:198)}
 * ← {@code LightroomScreen.changeFrame(LightroomScreen.java:430)}。
 *
 * <p>两处补丁：
 * <ul>
 *   <li><b>A（根因）</b> {@code FilmItem.hasFrameAt(ItemStack,int)} 默认实现只比较
 *       {@code getStoredFrames(stack).size() > index}，<b>不检查 index >= 0</b>，
 *       于是 {@code size()=16 > -1} 恒为 true，守卫对负索引完全失效。
 *       补丁：方法头插入 {@code if (index < 0) return false;}。</li>
 *   <li><b>C（防脏状态）</b> {@code setSelectedFrameIndex(int)} 在守卫<b>之前</b>就
 *       {@code putfield selectedFrameIndex}，所以只修 A 会留下永久 -1 的字段（后续
 *       NEXT 从 -1 起算，状态错乱）。补丁：方法头插入 {@code if (index < 0) index = 0;}。</li>
 * </ul>
 *
 * <p>两处都是「只收紧非法输入」，合法调用路径逐指令不变。
 *
 * <p>用法：{@code ExposureLightroomPatch <输入.jar> <输出.jar>}
 */
public final class ExposureLightroomPatch {

    private static final String FILM_ITEM = "io/github/mortuusars/exposure/world/item/FilmItem";
    private static final String FILM_ITEM_ENTRY = FILM_ITEM + ".class";
    private static final String HAS_FRAME_AT = "hasFrameAt";
    private static final String HAS_FRAME_AT_DESC = "(Lnet/minecraft/class_1799;I)Z";

    private static final String LIGHTROOM =
            "io/github/mortuusars/exposure/world/block/entity/LightroomBlockEntity";
    private static final String LIGHTROOM_ENTRY = LIGHTROOM + ".class";
    private static final String SET_INDEX = "setSelectedFrameIndex";
    private static final String SET_INDEX_DESC = "(I)V";

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("用法: ExposureLightroomPatch <输入.jar> <输出.jar>");
            System.exit(2);
        }
        Path in = Paths.get(args[0]);
        Path out = Paths.get(args[1]);
        if (!Files.isRegularFile(in)) {
            throw new IllegalArgumentException("输入 jar 不存在: " + in);
        }
        Files.createDirectories(out.toAbsolutePath().getParent());

        boolean patchedFilmItem = false;
        boolean patchedLightroom = false;
        List<String> changed = new ArrayList<>();
        int entries = 0;

        try (ZipFile zip = new ZipFile(in.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {

            Enumeration<? extends ZipEntry> it = zip.entries();
            while (it.hasMoreElements()) {
                ZipEntry entry = it.nextElement();
                entries++;

                byte[] data;
                try (InputStream is = zip.getInputStream(entry)) {
                    data = readAll(is);
                }

                if (FILM_ITEM_ENTRY.equals(entry.getName())) {
                    byte[] patched = patchFilmItem(data);
                    if (!java.util.Arrays.equals(data, patched)) {
                        changed.add(entry.getName());
                    }
                    data = patched;
                    patchedFilmItem = true;
                } else if (LIGHTROOM_ENTRY.equals(entry.getName())) {
                    byte[] patched = patchLightroomBlockEntity(data);
                    if (!java.util.Arrays.equals(data, patched)) {
                        changed.add(entry.getName());
                    }
                    data = patched;
                    patchedLightroom = true;
                }

                ZipEntry copy = new ZipEntry(entry.getName());
                copy.setTime(entry.getTime());
                zos.putNextEntry(copy);
                zos.write(data);
                zos.closeEntry();
            }
        }

        if (!patchedFilmItem) {
            throw new IllegalStateException("未找到 " + FILM_ITEM_ENTRY + "，输入 jar 不是预期的 Exposure 版本");
        }
        if (!patchedLightroom) {
            throw new IllegalStateException("未找到 " + LIGHTROOM_ENTRY + "，输入 jar 不是预期的 Exposure 版本");
        }

        System.out.println("[patch] 条目总数            : " + entries);
        System.out.println("[patch] FilmItem.hasFrameAt : " + (patchedFilmItem ? "已注入 index<0 -> false" : "未命中"));
        System.out.println("[patch] setSelectedFrameIndex: " + (patchedLightroom ? "已注入 index<0 -> 0" : "未命中"));
        System.out.println("[patch] 字节变化的条目      : " + changed.size() + " -> " + changed);
    }

    /** A：{@code if (index < 0) return false;} —— 局部变量表：0=this, 1=stack, 2=index。 */
    private static byte[] patchFilmItem(byte[] classBytes) {
        ClassNode cn = readClass(classBytes);
        boolean hit = false;
        for (MethodNode mn : cn.methods) {
            if (HAS_FRAME_AT.equals(mn.name) && HAS_FRAME_AT_DESC.equals(mn.desc)) {
                if (mn.instructions == null || mn.instructions.size() == 0) {
                    throw new IllegalStateException("FilmItem.hasFrameAt 没有方法体，无法补丁");
                }
                LabelNode original = new LabelNode();
                InsnList prefix = new InsnList();
                prefix.add(new VarInsnNode(Opcodes.ILOAD, 2));
                prefix.add(new JumpInsnNode(Opcodes.IFGE, original));
                prefix.add(new InsnNode(Opcodes.ICONST_0));
                prefix.add(new InsnNode(Opcodes.IRETURN));
                prefix.add(original);
                // 进入原代码处：局部变量与栈均与隐式初始帧一致 -> F_SAME
                prefix.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
                mn.instructions.insert(prefix);
                hit = true;
                break;
            }
        }
        if (!hit) {
            throw new IllegalStateException("未找到 FilmItem.hasFrameAt" + HAS_FRAME_AT_DESC);
        }
        return writeClass(cn);
    }

    /** C：{@code if (index < 0) index = 0;} —— 局部变量表：0=this, 1=index。 */
    private static byte[] patchLightroomBlockEntity(byte[] classBytes) {
        ClassNode cn = readClass(classBytes);
        int hits = 0;
        for (MethodNode mn : cn.methods) {
            if (SET_INDEX.equals(mn.name) && SET_INDEX_DESC.equals(mn.desc)) {
                if (mn.instructions == null || mn.instructions.size() == 0) {
                    throw new IllegalStateException("setSelectedFrameIndex 没有方法体，无法补丁");
                }
                LabelNode original = new LabelNode();
                InsnList prefix = new InsnList();
                prefix.add(new VarInsnNode(Opcodes.ILOAD, 1));
                prefix.add(new JumpInsnNode(Opcodes.IFGE, original));
                prefix.add(new InsnNode(Opcodes.ICONST_0));
                prefix.add(new VarInsnNode(Opcodes.ISTORE, 1));
                prefix.add(original);
                prefix.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
                mn.instructions.insert(prefix);
                hits++;
            }
        }
        if (hits != 1) {
            throw new IllegalStateException("setSelectedFrameIndex 匹配数量异常: " + hits);
        }
        return writeClass(cn);
    }

    private static ClassNode readClass(byte[] bytes) {
        ClassNode cn = new ClassNode();
        new ClassReader(bytes).accept(cn, 0);
        return cn;
    }

    /**
     * 用 COMPUTE_MAXS 而非 COMPUTE_FRAMES：只重算 maxStack/maxLocals，
     * 其余方法的 StackMapTable 逐帧原样保留，把改动面压到最小；
     * 新增分支所需的帧由上面显式插入的 F_SAME 提供。
     */
    private static byte[] writeClass(ClassNode cn) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cn.accept(cw);
        return cw.toByteArray();
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private ExposureLightroomPatch() {
    }
}
