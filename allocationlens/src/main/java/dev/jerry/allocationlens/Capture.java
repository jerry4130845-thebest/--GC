package dev.jerry.allocationlens;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import jdk.jfr.*;
import jdk.jfr.consumer.*;

/** One short, explicitly requested recording. Only frame() runs on the render thread. */
final class Capture implements AutoCloseable {
    private final long[] frames = new long[524288];
    private long count, origin, end;
    private Instant wall;
    private final Recording recording = new Recording();
    private final Map<String,Long> sources = new HashMap<>(), types = new HashMap<>(), paths = new HashMap<>();
    private final List<long[]> pauses = new ArrayList<>();
    private long weight, samples, lost;
    private double seconds;
    private boolean aligned;

    void start() {
        recording.setMaxSize(64L << 20);
        recording.enable("jdk.ObjectAllocationSample").withStackTrace().with("throttle", "150/s");
        recording.enable("jdk.GCPhasePause").withoutThreshold();
        recording.enable("jdk.DataLoss");
        recording.start();
        wall = Instant.now();
        origin = System.nanoTime();
    }

    void frame(long now) {
        frames[(int)(count++ % frames.length)] = now - origin;
    }

    void finish() {
        end = System.nanoTime() - origin;
        aligned = Math.abs(Duration.between(wall, Instant.now()).toNanos() - end) < 2_000_000;
        recording.stop();
        seconds = Math.max(1e-9, end / 1e9);
    }

    @Override public void close() { recording.close(); }

    Path report(Path dir, Map<String,String> owners) throws IOException {
        Files.createDirectories(dir);
        Path dump = Files.createTempFile("allocationlens-", ".jfr");
        try {
            recording.dump(dump);
            try (RecordingFile file = new RecordingFile(dump)) {
                while (file.hasMoreEvents()) {
                    RecordedEvent e = file.readEvent();
                    long t = Duration.between(wall, e.getStartTime()).toNanos();
                    if (t > end) continue;
                    switch (e.getEventType().getName()) {
                        case "jdk.ObjectAllocationSample" -> { if (t >= 0) sample(e, owners); }
                        case "jdk.GCPhasePause" -> {
                            long to = Math.min(end, t + e.getDuration().toNanos());
                            if (to > Math.max(0,t)) pauses.add(new long[]{Math.max(0,t), to});
                        }
                        case "jdk.DataLoss" -> lost++;
                    }
                }
            }
        } finally { Files.deleteIfExists(dump); }
        StringWriter text = new StringWriter();
        try (Formatter out = new Formatter(text, Locale.ROOT)) {
            out.format("Allocation Lens 0.1.0 | Minecraft 1.21.1 | Java %s%n%s | %.3f 秒%n",
                Runtime.version(), wall.atZone(ZoneId.systemDefault()), seconds);
            out.format("整个 JVM（包括后台线程）| 分配样本 %d | 丢失事件通知 %d%n", samples, lost);
            out.format("采样估算，不是存活量、垃圾量或泄漏证明。来源取首个非 JDK 栈帧的包/模块，Mixin 归属可能偏差。%n");
            if (samples < 30 || seconds < 5) out.format("样本少或时间太短，建议复测 60 秒。%n");
            if (lost > 0 || recording.getSize() >= (60L << 20)) out.format("数据可能不完整，建议缩短采样。%n");
            if (weight > 0) {
                out.format("估算总分配 %.2f MiB | %.2f MiB/s%n", weight / 1048576d, weight / 1048576d / seconds);
                top(out, "来源模块（推测）", sources);
                top(out, "分配类型", types);
                top(out, "调用路径：来源 | 线程 | 类型 | 分配点 ← 调用者", paths);
            } else out.format("没有分配样本，无法估算分配速度。%n");
            timing(out);
        }
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").format(LocalDateTime.now());
        return Files.writeString(dir.resolve("allocationlens-" + stamp + ".txt"), text.toString(), StandardOpenOption.CREATE_NEW);
    }

    private void sample(RecordedEvent e, Map<String,String> owners) {
        long bytes = e.getLong("weight");
        String type = e.getClass("objectClass").getName();
        if (type.startsWith("[")) {
            int dims = type.lastIndexOf('[') + 1;
            String element = switch (type.charAt(dims)) {
                case 'B' -> "byte"; case 'C' -> "char"; case 'D' -> "double";
                case 'F' -> "float"; case 'I' -> "int"; case 'J' -> "long";
                case 'S' -> "short"; case 'Z' -> "boolean";
                default -> type.substring(dims + 1, type.length() - 1);
            };
            type = element + "[]".repeat(dims);
        }
        samples++;
        weight += bytes;
        types.merge(type, bytes, Long::sum);
        String source = null;
        StringJoiner stack = new StringJoiner(" ← ");
        int depth = 0;
        if (e.getStackTrace() != null) for (RecordedFrame f : e.getStackTrace().getFrames()) {
            RecordedMethod m = f.getMethod();
            if (m == null) continue;
            String cls = m.getType().getName();
            if (depth++ < 8) stack.add(cls + "." + m.getName() + ":" + f.getLineNumber());
            if (source != null || cls.startsWith("java.") || cls.startsWith("jdk.")
                || cls.startsWith("sun.") || cls.startsWith("javax.")) continue;
            String pkg = cls.substring(0, Math.max(0, cls.lastIndexOf('.')));
            source = cls.startsWith("net.minecraft.") ? "Minecraft" : owners.getOrDefault(pkg, "未知: " + pkg);
            if (depth > 8) stack.add("… " + cls + "." + m.getName());
            if (depth >= 8) break;
        }
        if (source == null) source = "未知/JDK";
        sources.merge(source, bytes, Long::sum);
        String thread = e.getThread() == null ? "?" : e.getThread().getJavaName();
        String key = source + " | " + thread + " | " + type + " | " + (depth == 0 ? "无栈" : stack);
        if (paths.size() >= 12000 && !paths.containsKey(key)) key = "其余路径（达到聚合上限）";
        paths.merge(key, bytes, Long::sum);
    }

    private void top(Formatter out, String title, Map<String,Long> map) {
        out.format("%n## %s（前 30）%n", title);
        map.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(30)
            .forEach(row -> out.format("%8.2f MiB/s %5.1f%%  %s%n", row.getValue() / 1048576d / seconds,
                100d * row.getValue() / weight, row.getKey()));
    }

    private void timing(Formatter out) {
        pauses.sort(Comparator.comparingLong(p -> p[0]));
        long total = 0, longest = 0, last = 0;
        for (long[] p : pauses) {
            total += Math.max(0, p[1] - Math.max(last, p[0]));
            longest = Math.max(longest, p[1] - p[0]);
            last = Math.max(last, p[1]);
        }
        out.format("%n## GC 顶层暂停：观测 %d 次 | 合计 %.3f ms | 最长 %.3f ms%n", pauses.size(), total/1e6, longest/1e6);
        if (pauses.isEmpty()) out.format("没有观测到暂停事件，无法判断慢帧是否与 GC 有关。%n");
        if (!aligned) out.format("时钟漂移，暂停对齐不可用。%n");
        int n = (int)Math.min(count, frames.length) - 1;
        if (n < 1) { out.format("有效帧不足。%n"); return; }
        long first = count - n - 1;
        long[] durations = new long[n];
        int slow = 0, over16 = 0, over33 = 0, hits = 0, j = 0;
        boolean match = aligned && !pauses.isEmpty() && lost == 0;
        StringBuilder details = new StringBuilder();
        for (int i=0; i<n; i++) {
            long a = frames[(int)((first+i) % frames.length)], b = frames[(int)((first+i+1) % frames.length)];
            long duration = durations[i] = b-a;
            if (duration <= 10_000_000) continue;
            slow++;
            if (duration > 16_670_000) over16++;
            if (duration > 33_330_000) over33++;
            while (j < pauses.size() && pauses.get(j)[1] <= a) j++;
            long upto = a, overlap = 0;
            for (int k=j; k<pauses.size() && pauses.get(k)[0]<b; k++) {
                long[] p = pauses.get(k);
                overlap += Math.max(0, Math.min(b,p[1])-Math.max(upto,p[0]));
                upto = Math.max(upto,p[1]);
            }
            if (overlap > 0) hits++;
            if (slow <= 200) details.append(String.format(Locale.ROOT,"%9.3f s   %8.3f ms   %s%n", a/1e9, duration/1e6,
                match ? String.format(Locale.ROOT,"%.3f / %.3f ms", overlap/1e6, (duration-overlap)/1e6) : "未知"));
        }
        Arrays.sort(durations);
        int tail = (n+99)/100;
        double mean = Arrays.stream(durations,n-tail,n).average().orElseThrow();
        out.format("渲染帧间隔 %d | 覆盖旧帧 %d | 1%% Low %.2f FPS（最慢 1%% 平均帧时换算）%n", n, first, 1e9/mean);
        out.format("P50 %.3f ms | P99 %.3f ms | P99.9 %.3f ms%n", durations[(n-1)/2]/1e6, durations[n-1-n/100]/1e6, durations[n-1-n/1000]/1e6);
        out.format(">10 ms: %d | >16.67 ms: %d | >33.33 ms: %d | >10 ms 且与暂停重叠: %s%n", slow, over16, over33, match ? hits : "未知");
        out.format("慢帧前 200 条：相对时间 | 帧间隔 | 暂停交集 / 其余时间（重叠不证明因果）%n%s", details);
    }
}
