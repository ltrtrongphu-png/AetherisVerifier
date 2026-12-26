package dev.trongphu.verifier.scan;

import dev.trongphu.verifier.profile.ProfileDetector;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Reads a jar with ASM. No class is ever loaded, so no static initializer of the target runs. */
public final class StaticScanner {
    private static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;
    private static final int MAX_SITES = 5;
    private static final int MAX_CLASSES = 30_000;
    private static final long MAX_TOTAL_BYTES = 256L * 1024 * 1024;
    private static final int CALL_DEPTH = 4;

    /** A sign worth reviewing, with class#method as evidence. Never a verdict about the plugin. */
    public record Finding(String rule, String severity, String message, List<String> evidence) {}

    private final Rules.Loaded rules;
    private boolean deep;

    public StaticScanner() { this(Rules.load(null)); }

    public StaticScanner(Rules.Loaded rules) { this.rules = rules; }

    /** Deep mode follows lambdas and method references and looks twice as far from event handlers. */
    public StaticScanner deep(boolean value) { this.deep = value; return this; }

    public static StaticScanner withRules(Path dataFolder) {
        return new StaticScanner(Rules.load(dataFolder.resolve("rules.yml")));
    }

    /** Per-scan state for findings and the in-jar call graph. */
    private static final class Graph {
        final Map<String, Finding> findings = new LinkedHashMap<>();
        final Map<String, List<String>> calls = new java.util.HashMap<>();
        final Map<String, String> blockingIo = new java.util.HashMap<>();
        final Set<String> mainThread = new LinkedHashSet<>();
        boolean bukkitScheduler;
        String schedulerSite;

        Set<String> calls_() { return external; }
        private final Set<String> external = new LinkedHashSet<>();

        void add(String rule, String severity, String message, String evidence) {
            Finding f = findings.computeIfAbsent(rule, k -> new Finding(rule, severity, message, new ArrayList<>()));
            if (f.evidence().size() < MAX_SITES && !f.evidence().contains(evidence)) f.evidence().add(evidence);
        }
    }

    public record Handler(String owner, String method, String event, String priority, boolean ignoreCancelled) {}

    public static final class ApiUse {
        public final String category;
        public final String target;
        public int count;
        public final List<String> sites = new ArrayList<>();

        ApiUse(String category, String target) {
            this.category = category;
            this.target = target;
        }
    }

    public record Result(String jar, Map<String, Object> pluginYml, Map<String, Object> paperPluginYml,
                         boolean foliaSupported, int classes, List<Handler> handlers,
                         List<ApiUse> apiUses, List<String> warnings, List<Finding> findings,
                         int riskScore, List<String> capabilityHints, List<String> entryPoints, List<String> calls) {
        public String summary() {
            return classes + " class, " + handlers.size() + " @EventHandler, " + apiUses.size()
                    + " loại lời gọi đáng chú ý, folia-supported=" + foliaSupported
                    + (warnings.isEmpty() ? "" : ", " + warnings.size() + " cảnh báo");
        }
    }

    public Result scan(Path jarPath) throws IOException {
        List<Handler> handlers = new ArrayList<>();
        Map<String, ApiUse> uses = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Object> pluginYml = new LinkedHashMap<>();
        Map<String, Object> paperYml = new LinkedHashMap<>();
        warnings.addAll(rules.warnings());
        Graph graph = new Graph();
        int classes = 0;
        long total = 0;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            pluginYml = yaml(jar, "plugin.yml", warnings);
            paperYml = yaml(jar, "paper-plugin.yml", warnings);
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue;
                if (classes >= MAX_CLASSES || total >= MAX_TOTAL_BYTES) {
                    warnings.add("JAR quá lớn, chỉ quét " + classes + " class đầu");
                    break;
                }
                try {
                    byte[] bytes = read(jar, entry);
                    total += bytes.length;
                    new ClassReader(bytes).accept(visitor(handlers, uses, graph), ClassReader.SKIP_FRAMES);
                    classes++;
                } catch (IOException | RuntimeException e) {
                    warnings.add("Không đọc được " + name + ": " + e.getMessage());
                }
            }
        } catch (java.util.zip.ZipException e) {
            warnings.add("JAR hỏng, không quét được: " + e.getMessage());
        }
        boolean folia = flag(pluginYml) || flag(paperYml);
        if (folia && graph.bukkitScheduler) {
            graph.add("folia-bukkit-scheduler", "high",
                    "Khai folia-supported nhưng dùng BukkitScheduler", graph.schedulerSite);
        }
        mainThreadIo(graph, deep ? CALL_DEPTH * 2 : CALL_DEPTH);
        List<Finding> findings = new ArrayList<>(graph.findings.values());
        List<String> entryPoints = graph.mainThread.stream().map(StaticScanner::readable).sorted().toList();
        List<String> calls = List.copyOf(graph.calls_());
        List<String> commands = new ArrayList<>();
        for (Map<String, Object> yml : List.of(pluginYml, paperYml)) {
            if (yml.get("commands") instanceof Map<?, ?> m) m.keySet().forEach(k -> commands.add(String.valueOf(k)));
        }
        List<String> permissions = new ArrayList<>();
        for (Map<String, Object> yml : List.of(pluginYml, paperYml)) {
            if (yml.get("permissions") instanceof Map<?, ?> m) m.keySet().forEach(k -> permissions.add(String.valueOf(k)));
        }
        var profile = ProfileDetector.detect(new ProfileDetector.Input(
                handlers.stream().map(Handler::event).toList(), calls, commands, permissions));
        return new Result(jarPath.getFileName().toString(), pluginYml, paperYml, folia, classes,
                handlers, new ArrayList<>(uses.values()), warnings, findings, risk(findings),
                profile.detected().stream().map(c -> c.key()).toList(), entryPoints, calls);
    }

    /** 0..100: each rule counts once, weighted by severity. A review priority, not a verdict. */
    static int risk(List<Finding> findings) {
        int score = 0;
        for (Finding f : findings) score += f.severity().equals("high") ? 25 : f.severity().equals("medium") ? 10 : 3;
        return Math.min(100, score);
    }

    /** Follows calls from event handlers and commands. Lambdas are only followed in deep mode. */
    private static void mainThreadIo(Graph graph, int limit) {
        for (String entry : graph.mainThread) {
            Set<String> frontier = Set.of(entry), seen = new java.util.HashSet<>(frontier);
            for (int depth = 0; depth <= limit && !frontier.isEmpty(); depth++) {
                Set<String> next = new LinkedHashSet<>();
                for (String method : frontier) {
                    String io = graph.blockingIo.get(method);
                    if (io != null) {
                        graph.add("main-thread-io", "medium", "I/O hoặc SQL có khả năng chạy trên luồng chính",
                                readable(entry) + " -> " + io);
                    }
                    for (String callee : graph.calls.getOrDefault(method, List.of())) {
                        if (seen.add(callee)) next.add(callee);
                    }
                }
                frontier = next;
            }
        }
    }

    private static String readable(String key) { return key.substring(0, key.indexOf('(')).replace('/', '.'); }

    private static boolean flag(Map<String, Object> yml) {
        return Boolean.parseBoolean(String.valueOf(yml.get("folia-supported")));
    }

    private static byte[] read(JarFile jar, JarEntry entry) throws IOException {
        try (InputStream in = jar.getInputStream(entry)) {
            byte[] bytes = in.readNBytes(MAX_ENTRY_BYTES + 1);
            if (bytes.length > MAX_ENTRY_BYTES) throw new IOException("entry quá lớn");
            return bytes;
        }
    }

    private static Map<String, Object> yaml(JarFile jar, String name, List<String> warnings) {
        JarEntry entry = jar.getJarEntry(name);
        Map<String, Object> out = new LinkedHashMap<>();
        if (entry == null) return out;
        try {
            Object root = new Yaml(new SafeConstructor(new LoaderOptions()))
                    .load(new String(read(jar, entry), java.nio.charset.StandardCharsets.UTF_8));
            if (root instanceof Map<?, ?> map) map.forEach((k, v) -> out.put(String.valueOf(k), v));
        } catch (IOException | RuntimeException e) {
            warnings.add("Không đọc được " + name + ": " + e.getMessage());
        }
        return out;
    }

    private ClassVisitor visitor(List<Handler> handlers, Map<String, ApiUse> uses, Graph graph) {
        return new ClassVisitor(Opcodes.ASM9) {
            private String owner;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                owner = name.replace('/', '.');
            }

            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor, String signature, String[] exceptions) {
                Type[] args = Type.getArgumentTypes(descriptor);
                String event = args.length == 1 ? args[0].getClassName() : "?";
                String key = owner.replace('.', '/') + "#" + method + descriptor;
                if (method.equals("onCommand") || method.equals("onEnable") || method.equals("onDisable")) {
                    graph.mainThread.add(key);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                        if (!annotation.equals("Lorg/bukkit/event/EventHandler;")) return null;
                        graph.mainThread.add(key);
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            private String priority = "NORMAL";
                            private boolean ignoreCancelled;

                            @Override
                            public void visit(String name, Object value) {
                                if (name.equals("ignoreCancelled")) ignoreCancelled = (Boolean) value;
                            }

                            @Override
                            public void visitEnum(String name, String desc, String value) {
                                if (name.equals("priority")) priority = value;
                            }

                            @Override
                            public void visitEnd() {
                                handlers.add(new Handler(owner, method, event, priority, ignoreCancelled));
                            }
                        };
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String n, String d, org.objectweb.asm.Handle bsm, Object... args) {
                        if (!deep) return;
                        for (Object a : args) {
                            if (a instanceof org.objectweb.asm.Handle h) {
                                graph.calls.computeIfAbsent(key, k -> new ArrayList<>(2))
                                        .add(h.getOwner() + "#" + h.getName() + h.getDesc());
                            }
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String target, String name, String desc, boolean itf) {
                        String site = owner + "#" + method;
                        if (!target.startsWith("java/lang/") && graph.calls_().size() < 4000) {
                            graph.calls_().add(target.replace('/', '.') + "#" + name);
                        }
                        graph.calls.computeIfAbsent(key, k -> new ArrayList<>(2)).add(target + "#" + name + desc);
                        for (Rules.Rule rule : rules.rules()) {
                            if (rule.matches(target, name)) graph.add(rule.id(), rule.severity(), rule.message(), site);
                        }
                        String category = category(target, name);
                        if (category == null) return;
                        if (category.equals("sql") || category.equals("file-io") || category.equals("network")) {
                            graph.blockingIo.put(key, site + " (" + category + ")");
                        }
                        if (category.equals("bukkit-scheduler")) {
                            graph.bukkitScheduler = true;
                            graph.schedulerSite = site;
                        }
                        String call = target.replace('/', '.') + "#" + name;
                        ApiUse use = uses.computeIfAbsent(call, k -> new ApiUse(category, call));
                        use.count++;
                        if (use.sites.size() < MAX_SITES && !use.sites.contains(site)) use.sites.add(site);
                    }
                };
            }
        };
    }

    static String category(String owner, String name) {
        if (owner.equals("org/bukkit/scheduler/BukkitScheduler") || owner.equals("org/bukkit/scheduler/BukkitRunnable")
                || (name.startsWith("runTask") && !owner.startsWith("io/papermc/"))) return "bukkit-scheduler";
        if (owner.startsWith("java/sql/") || owner.startsWith("javax/sql/")) return "sql";
        if (owner.equals("java/nio/file/Files") || owner.equals("java/io/FileInputStream")
                || owner.equals("java/io/FileOutputStream") || owner.equals("java/io/FileWriter")
                || owner.equals("java/io/FileReader") || owner.equals("java/io/RandomAccessFile")) return "file-io";
        if (owner.startsWith("java/net/") && (name.equals("openConnection") || name.equals("openStream")
                || name.equals("send") || name.equals("connect"))) return "network";
        if (owner.startsWith("java/lang/reflect/") || (owner.equals("java/lang/Class") && name.equals("forName"))) return "reflection";
        if ((owner.equals("java/lang/Thread") && name.equals("sleep"))
                || (owner.equals("java/util/concurrent/CompletableFuture") && (name.equals("join") || name.equals("get")))) return "blocking";
        if (owner.equals("java/lang/Runtime") && name.equals("exec")) return "process";
        if (owner.equals("java/lang/ProcessBuilder") && name.equals("start")) return "process";
        return null;
    }
}
