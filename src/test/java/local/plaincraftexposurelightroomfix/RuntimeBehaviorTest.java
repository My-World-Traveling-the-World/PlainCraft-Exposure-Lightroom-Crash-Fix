package local.plaincraftexposurelightroomfix;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 运行时行为验证：真正加载<b>补丁后</b>的 {@code FilmItem} 接口，用动态代理 +
 * {@link InvocationHandler#invokeDefault} 执行补丁后的默认方法本体，断言三个区间：
 *
 * <ul>
 *   <li>{@code index=-1}（本次崩溃输入）→ 补丁版 <b>false</b>；原版 true（上层越界）；</li>
 *   <li>{@code index=0..15}（合法）→ 两版均 <b>true</b>，逐值一致；</li>
 *   <li>{@code index=16}（上界越界）→ 两版均 <b>false</b>。</li>
 * </ul>
 *
 * <p>为免依赖整个 Minecraft，用 ASM 现场生成一个只含存根 {@code net.minecraft.class_1799}
 * 的最小 jar 注入子类加载器。验证的是「JVM 真正解释执行补丁后的字节码」，
 * 而非文本比对。
 *
 * <p>用法：{@code RuntimeBehaviorTest <原版jar> <补丁jar>}
 */
public final class RuntimeBehaviorTest {

    private static final String FILM = "io.github.mortuusars.exposure.world.item.FilmItem";
    /** 类的二进制名（点号），用于 Class.forName。 */
    private static final String MC_STACK = "net.minecraft.class_1799";
    /** ASM 内部名 / zip 条目名（斜杠）—— 两者不能混用。 */
    private static final String MC_STACK_INTERNAL = "net/minecraft/class_1799";
    private static final int FRAMES = 16;

    /**
     * 真实 intermediary Minecraft jar 的位置（仅用于让子类加载器解析 MC 类型）。
     * 允许通过系统属性覆盖：{@code -DmcJar=<path>}。
     */
    private static final String MC_JAR = System.getProperty("mcJar",
            "C:\\Users\\18364\\.gradle\\caches\\fabric-loom\\minecraftMaven\\net\\minecraft"
            + "\\minecraft-merged-intermediary"
            + "\\1.21.1-net.fabricmc.yarn.1_21_1.1.21.1+build.3-v2"
            + "\\minecraft-merged-intermediary-1.21.1-net.fabricmc.yarn.1_21_1.1.21.1+build.3-v2.jar");

    private static int failures = 0;
    private static int checks = 0;

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("用法: RuntimeBehaviorTest <原版jar> <补丁jar>");
            System.exit(2);
        }
        Path original = Path.of(args[0]);
        Path patched = Path.of(args[1]);

        System.out.println("=== Exposure 暗房崩溃修复 —— 运行时行为验证 ===");
        System.out.println("（真正加载并执行 hasFrameAt 的默认方法本体）");
        System.out.println();

        Path stubJar = Files.createTempFile("mc-stub-", ".jar");
        try {
            writeStubJar(stubJar);
            System.out.println("--- 补丁版（期望 index=-1 被拒绝） ---");
            run(patched, stubJar, true);
            System.out.println();
            System.out.println("--- 原版（期望 index=-1 被放行 = 崩溃根因） ---");
            run(original, stubJar, false);
        } finally {
            Files.deleteIfExists(stubJar);
        }

        System.out.println();
        System.out.printf("通过 %d / %d 项%n", checks - failures, checks);
        if (failures == 0) {
            System.out.println("[PASS] 运行时行为完全符合预期");
            System.exit(0);
        }
        System.out.println("[FAIL] 有 " + failures + " 项不符预期");
        System.exit(1);
    }

    private static void run(Path exposureJar, Path stubJar, boolean expectFixed) throws Exception {
        // 必须把「真实 intermediary Minecraft jar」也放进子加载器：
        // FilmItem 的方法签名会引用 class_3542（Component）等 MC 类型，
        // 动态代理在解析接口方法时需要对它们做类型加载。
        List<URL> urls = new ArrayList<>();
        urls.add(stubJar.toUri().toURL());
        urls.add(exposureJar.toUri().toURL());
        Path mcJar = Path.of(MC_JAR);
        if (Files.isRegularFile(mcJar)) {
            urls.add(mcJar.toUri().toURL());
        }

        try (URLClassLoader cl = new URLClassLoader(
                urls.toArray(new URL[0]),
                ClassLoader.getPlatformClassLoader())) {

            Class<?> filmItem = Class.forName(FILM, true, cl);
            // initialize=false：只要类型可解析即可，不触发 MC 类静态初始化
            Class<?> stackCls = Class.forName(MC_STACK, false, cl);

            List<Object> frames = new ArrayList<>();
            for (int i = 0; i < FRAMES; i++) {
                frames.add(null);
            }

            InvocationHandler h = (proxy, method, margs) -> {
                switch (method.getName()) {
                    case "getStoredFrames":
                        return frames;
                    case "getStoredFramesCount":
                        return FRAMES;
                    case "hasFrameAt":
                        // ★ 执行被加载类（补丁版 / 原版）里的默认实现本体。
                        //   本体只用 stack 去调 getStoredFrames(stack)，而该调用被本 handler 拦截，
                        //   故 stack 参数可以是 null，无需真正构造 MC 对象。
                        return InvocationHandler.invokeDefault(proxy, method, margs);
                    default:
                        Class<?> rt = method.getReturnType();
                        if (rt == boolean.class) return false;
                        if (rt == int.class) return 0;
                        if (rt == float.class) return 0f;
                        if (rt == double.class) return 0d;
                        if (rt == long.class) return 0L;
                        return null;
                }
            };

            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{filmItem}, h);
            Method hasFrameAt = filmItem.getMethod("hasFrameAt", stackCls, int.class);

            for (int idx : new int[]{-1, 0, 1, FRAMES - 1, FRAMES}) {
                Object result;
                String note;
                try {
                    result = hasFrameAt.invoke(proxy, (Object) null, idx);
                    note = "返回 " + result;
                } catch (Throwable t) {
                    Throwable c = t.getCause() != null ? t.getCause() : t;
                    result = null;
                    note = "抛出 " + c.getClass().getSimpleName();
                }

                boolean pass;
                String role;
                if (idx < 0) {
                    role = "★崩溃输入";
                    pass = expectFixed ? Boolean.FALSE.equals(result) : Boolean.TRUE.equals(result);
                } else if (idx < FRAMES) {
                    role = "合法下标 ";
                    pass = Boolean.TRUE.equals(result);
                } else {
                    role = "上界越界 ";
                    pass = Boolean.FALSE.equals(result);
                }
                check(String.format("%s hasFrameAt(index=%2d) -> %s", role, idx, note), pass);
            }
        }
    }

    /** 生成只含存根 class_1799 的最小 jar。 */
    private static void writeStubJar(Path jarPath) throws Exception {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, MC_STACK_INTERNAL, null, "java/lang/Object", null);
        var init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        cw.visitEnd();

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jarPath))) {
            // zip 条目必须用「内部名 + .class」，否则加载器找不到该类
            zos.putNextEntry(new ZipEntry(MC_STACK_INTERNAL + ".class"));
            zos.write(cw.toByteArray());
            zos.closeEntry();
        }
    }

    private static void check(String label, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.printf("  [%s] %s%n", ok ? "OK  " : "FAIL", label);
    }

    private RuntimeBehaviorTest() {
    }
}
