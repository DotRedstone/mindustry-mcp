package mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** [Architecture] 静态守护 6 层无环包依赖与禁止内部 JSON 往返规则。 */
final class ArchitectureTest {
    private static final Pattern PKG = Pattern.compile("^package\\s+([\\w.]+);", Pattern.MULTILINE);
    private static final Pattern IMPORT = Pattern.compile(
        "^import\\s+(?:static\\s+)?(mcp(?:\\.\\w+)*)\\.(?:\\w+|\\*);", Pattern.MULTILINE);
    private static final Pattern JSON_READER_IMPORT = Pattern.compile(
        "^import\\s+arc\\.util\\.serialization\\.JsonReader;", Pattern.MULTILINE);
    private static final Pattern JVAL_READ = Pattern.compile("\\bJval\\.read\\s*\\(");
    private static final Pattern STATIC_JVAL_READ = Pattern.compile(
        "^import\\s+static\\s+arc\\.util\\.serialization\\.Jval\\.read\\s*;", Pattern.MULTILINE);
    private static final Pattern STATIC_JVAL_WILD = Pattern.compile(
        "^import\\s+static\\s+arc\\.util\\.serialization\\.Jval\\.\\*;", Pattern.MULTILINE);
    private static final Pattern BARE_READ_CALL = Pattern.compile("(?<![.\\w])read\\s*\\(");
    private static final Pattern LOCAL_READ_DEF = Pattern.compile("\\bread\\s*\\([^;{]*\\)\\s*\\{");

    static void run() {
        String rootProp = System.getProperty("mcp.src");
        check(rootProp != null && !rootProp.isBlank(), "missing -Dmcp.src property");
        Path root = Path.of(rootProp);
        check(Files.isDirectory(root), "mcp.src directory not found: " + root);

        Map<String, Set<String>> deps = new TreeMap<>();
        List<Path> files = new ArrayList<>();
        try (var stream = Files.walk(root)) {
            stream.filter(p -> p.toString().endsWith(".java")).sorted().forEach(files::add);
        } catch (IOException e) {
            throw new AssertionError("failed to walk " + root, e);
        }
        check(!files.isEmpty(), "no java files found under " + root);

        for (Path file : files) {
            String rel = root.relativize(file).toString().replace('\\', '/');
            String text;
            try {
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new AssertionError("failed to read " + rel, e);
            }
            Matcher pm = PKG.matcher(text);
            check(pm.find(), "missing package declaration: " + rel);
            String pkg = pm.group(1);
            deps.computeIfAbsent(pkg, ignored -> new TreeSet<>());

            Matcher im = IMPORT.matcher(text);
            while (im.find()) {
                String target = im.group(1);
                if (target.equals(pkg)) continue;
                // 跳过同包类或类静态导入（如 import static mcp.power.PowerLink.xy;）
                if (target.startsWith(pkg + ".")) {
                    String rest = target.substring(pkg.length() + 1);
                    if (Character.isUpperCase(rest.charAt(0))) continue;
                }
                String targetPkg = packageOf(target);
                if (targetPkg.equals(pkg)) continue;
                deps.get(pkg).add(targetPkg);
                check(!pkg.equals("mcp.core"),
                    "mcp.core must not depend on " + targetPkg + " (" + rel + ")");
                check(!(!pkg.equals("mcp") && targetPkg.equals("mcp")),
                    "subpackage " + pkg + " must not import root package mcp (" + rel + ")");
                if (pkg.equals("mcp.logistics")) {
                    check(!targetPkg.equals("mcp.construction") && !targetPkg.equals("mcp.mining"),
                        "mcp.logistics must not depend on " + targetPkg + " (" + rel + ")");
                }
                if (pkg.equals("mcp.mining")) {
                    check(!targetPkg.equals("mcp.construction"),
                        "mcp.mining must not depend on mcp.construction (" + rel + ")");
                }
            }

            if (JSON_READER_IMPORT.matcher(text).find()) {
                check(rel.equals("mcp/MindustryMcpServer.java"),
                    "JsonReader is only allowed in mcp/MindustryMcpServer.java, found in " + rel);
            }
            boolean bareJvalRead = STATIC_JVAL_WILD.matcher(text).find()
                && !LOCAL_READ_DEF.matcher(text).find()
                && BARE_READ_CALL.matcher(text).find();
            check(!JVAL_READ.matcher(text).find() && !STATIC_JVAL_READ.matcher(text).find() && !bareJvalRead,
                "Jval.read is forbidden in production sources: " + rel);
        }

        // 检查全仓包依赖无环
        Set<String> visiting = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        for (String pkg : deps.keySet()) {
            dfs(pkg, deps, visiting, visited);
        }
        System.out.println("ArchitectureTest OK (" + files.size() + " files, " + deps.size() + " packages, 0 cycles)");
    }

    private static String packageOf(String target) {
        String[] parts = target.split("\\.");
        if (parts.length >= 2 && Character.isUpperCase(parts[parts.length - 1].charAt(0))) {
            return String.join(".", Arrays.copyOf(parts, parts.length - 1));
        }
        return target;
    }

    private static void dfs(String pkg, Map<String, Set<String>> deps, Set<String> visiting, Set<String> visited) {
        if (visited.contains(pkg)) return;
        if (!visiting.add(pkg)) {
            throw new AssertionError("package dependency cycle detected: " + visiting + " -> " + pkg);
        }
        for (String next : deps.getOrDefault(pkg, Set.of())) {
            dfs(next, deps, visiting, visited);
        }
        visiting.remove(pkg);
        visited.add(pkg);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
