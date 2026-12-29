package dev.jerry.allocationlens;

import com.mojang.logging.LogUtils;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = "allocationlens", dist = Dist.CLIENT)
public final class Allocationlens {
    private CountDownLatch stop; // client thread owns session transitions
    private Capture active;

    public Allocationlens() {
        NeoForge.EVENT_BUS.addListener(this::commands);
        NeoForge.EVENT_BUS.addListener(this::frame);
    }

    private void commands(RegisterClientCommandsEvent event) {
        var root = Commands.literal("gc");
        for (String name : new String[]{"monior", "monitor"}) {
            root.then(Commands.literal(name)
                .then(Commands.literal("start").executes(ctx -> start()))
                .then(Commands.literal("stop").executes(ctx -> stop())));
        }
        event.getDispatcher().register(root);
    }

    private void frame(RenderFrameEvent.Pre event) {
        if (active != null) active.frame(System.nanoTime());
    }

    private static void say(String text) {
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("[Allocation Lens] " + text));
    }

    private int start() {
        if (stop != null) {
            say(stop.getCount() == 0 ? "报告处理中，请稍候。" : "正在启动或记录中，请用 /gc monior stop 结束。");
            return 0;
        }
        Minecraft mc = Minecraft.getInstance();
        Path dir = mc.gameDirectory.toPath().resolve("allocationlens/reports");
        CountDownLatch signal = stop = new CountDownLatch(1);
        say("正在准备 JFR，请等待开始提示…");
        Thread.ofPlatform().daemon().name("Allocation Lens").start(() -> run(mc, dir, signal));
        return 1;
    }

    private int stop() {
        if (stop == null || stop.getCount() == 0) {
            say(stop == null ? "没有正在记录的会话。" : "正在生成报告。");
            return 0;
        }
        active = null;
        stop.countDown();
        say("正在停止并生成本地报告…");
        return 1;
    }

    private void run(Minecraft mc, Path dir, CountDownLatch signal) {
        try (Capture capture = new Capture()) {
            capture.start();
            mc.execute(() -> {
                if (signal.getCount() != 0) {
                    active = capture;
                    say("已开始记录。用 /gc monior stop 生成报告，最长 5 分钟。");
                }
            });
            if (!signal.await(5, TimeUnit.MINUTES)) {
                signal.countDown();
                // Hand off the frame buffer only after the last client write.
                CountDownLatch detached = new CountDownLatch(1);
                mc.execute(() -> { active = null; detached.countDown(); });
                detached.await();
            }
            capture.finish();
            Path report = capture.report(dir, packages());
            LogUtils.getLogger().info("Allocation Lens: {}", report.toAbsolutePath());
            mc.execute(() -> done("报告已生成：allocationlens/reports/" + report.getFileName()));
        } catch (Exception | LinkageError e) {
            LogUtils.getLogger().error("Allocation Lens recording failed", e);
            mc.execute(() -> done("记录失败：" + e.getClass().getSimpleName()
                + "，请检查 Java 21 的 JFR 支持、目录写入权限及游戏日志。"));
        }
    }

    private void done(String message) {
        active = null;
        stop = null;
        say(message);
    }

    private static Map<String,String> packages() {
        Map<String,String> owners = new HashMap<>();
        ModuleLayer layer = Allocationlens.class.getModule().getLayer();
        if (layer != null) for (Module module : layer.modules()) {
            for (String pkg : module.getPackages())
                owners.merge(pkg, module.getName(), (a,b) -> "未知(共享包)");
        }
        return owners;
    }
}
