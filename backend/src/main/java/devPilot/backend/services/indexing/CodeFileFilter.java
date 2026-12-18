package devPilot.backend.services.indexing;

import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Decides which repository files are worth embedding, and in which order.
 *
 * <p>Every embedded chunk costs an API call (and free tiers allow very few per minute), so the
 * filter skips build output, dependencies, generated files and big data files, and the ordering
 * puts READMEs and real source code ahead of tests and config.
 */
@Component
public class CodeFileFilter {

    /** Data-like files above this size are almost never useful for answering code questions. */
    private static final long DATA_LIKE_MAX_BYTES = 30_000L;

    /** Files with less non-whitespace content than this are not worth an embedding call. */
    private static final int MIN_USEFUL_CHARS = 30;

    private static final Set<String> SKIP_DIR_PARTS = Set.of(
            "node_modules",
            ".git",
            "dist",
            "build",
            "target",
            ".next",
            ".nuxt",
            ".turbo",
            ".cache",
            ".gradle",
            ".mvn",
            "vendor",
            "__pycache__",
            "__snapshots__",
            "venv",
            ".venv",
            "site-packages",
            "generated",
            ".idea",
            ".vscode",
            "coverage",
            "out");

    private static final Set<String> CODE_EXTENSIONS = Set.of(
            "java", "kt", "kts", "scala",
            "ts", "tsx", "js", "jsx", "mjs", "cjs",
            "py", "go", "rs", "rb", "php",
            "c", "h", "cpp", "hpp", "cs",
            "swift", "m", "mm",
            "vue", "svelte");

    private static final Set<String> OTHER_ALLOWED_EXTENSIONS = Set.of(
            "md", "mdx", "txt",
            "yml", "yaml", "json", "toml", "xml",
            "properties", "gradle", "sql",
            "sh", "bash", "zsh",
            "dockerfile", "makefile",
            "html", "css", "scss", "sass");

    /** Extensions that are mostly data or styling, so they get a smaller size cap. */
    private static final Set<String> DATA_LIKE_EXTENSIONS = Set.of(
            "json", "xml", "yml", "yaml", "txt", "html",
            "css", "scss", "sass", "sql", "toml", "properties");

    private static final Set<String> SKIP_FILENAMES = Set.of(
            "package-lock.json",
            "npm-shrinkwrap.json",
            "yarn.lock",
            "pnpm-lock.yaml",
            "composer.lock",
            "cargo.lock",
            "poetry.lock");

    private static final Set<String> SKIP_SUFFIXES = Set.of(
            ".min.js",
            ".min.css",
            ".d.ts",
            ".snap",
            ".bundle.js",
            ".chunk.js",
            ".pb.go");

    /** Root-level files that describe what a project is, so they are indexed first. */
    private static final Set<String> ROOT_KEY_FILES = Set.of(
            "package.json",
            "pom.xml",
            "build.gradle",
            "pyproject.toml",
            "requirements.txt",
            "docker-compose.yml",
            "docker-compose.yaml",
            "dockerfile",
            "makefile");

    // e.g. backend/src/main/java/devPilot/backend/repository/Filename.java
    public boolean isEligible(String path, long sizeBytes, long maxFileBytes) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = path.replace('\\', '/');
        String lower = normalized.toLowerCase(Locale.ROOT);

        for (String part : lower.split("/")) {
            if (SKIP_DIR_PARTS.contains(part)) {
                return false;
            }
        }

        String fileName = fileNameOf(lower);
        if (SKIP_FILENAMES.contains(fileName)) {
            return false;
        }
        if (fileName.startsWith(".")) {
            return false;
        }
        for (String suffix : SKIP_SUFFIXES) {
            if (fileName.endsWith(suffix)) {
                return false;
            }
        }
        if (sizeBytes > maxFileBytes) {
            return false;
        }

        if ("dockerfile".equals(fileName) || "makefile".equals(fileName)) {
            return true;
        }

        int dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        String ext = fileName.substring(dot + 1);
        if (!CODE_EXTENSIONS.contains(ext) && !OTHER_ALLOWED_EXTENSIONS.contains(ext)) {
            return false;
        }
        return !DATA_LIKE_EXTENSIONS.contains(ext) || sizeBytes <= DATA_LIKE_MAX_BYTES;
    }

    /**
     * Lower number = indexed earlier. 0 = project overview files, 1 = source code,
     * 2 = docs and config, 3 = tests.
     */
    public int priority(String path) {
        String lower = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        String fileName = fileNameOf(lower);
        boolean atRoot = lower.indexOf('/') < 0;

        if (isTestPath(lower, fileName)) {
            return 3;
        }
        if (atRoot && (fileName.startsWith("readme") || ROOT_KEY_FILES.contains(fileName))) {
            return 0;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0 && CODE_EXTENSIONS.contains(fileName.substring(dot + 1))) {
            return 1;
        }
        return 2;
    }

    public boolean hasUsefulContent(String content) {
        if (content == null) {
            return false;
        }
        int meaningful = 0;
        for (int i = 0; i < content.length(); i++) {
            if (!Character.isWhitespace(content.charAt(i))) {
                meaningful++;
                if (meaningful >= MIN_USEFUL_CHARS) {
                    return true;
                }
            }
        }
        return false;
    }

    public String detectLanguage(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        String fileName = fileNameOf(lower);
        if ("dockerfile".equals(fileName)) {
            return "dockerfile";
        }
        if ("makefile".equals(fileName)) {
            return "makefile";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) {
            return "text";
        }
        return fileName.substring(dot + 1);
    }

    private static boolean isTestPath(String lowerPath, String fileName) {
        return lowerPath.startsWith("test/")
                || lowerPath.startsWith("tests/")
                || lowerPath.contains("/test/")
                || lowerPath.contains("/tests/")
                || lowerPath.contains("/__tests__/")
                || fileName.contains(".test.")
                || fileName.contains(".spec.")
                || fileName.startsWith("test_")
                || fileName.endsWith("test.java")
                || fileName.endsWith("tests.java");
    }

    private static String fileNameOf(String lowerPath) {
        return lowerPath.substring(lowerPath.lastIndexOf('/') + 1);
    }
}
