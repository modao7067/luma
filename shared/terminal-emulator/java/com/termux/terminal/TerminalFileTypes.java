package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class TerminalFileTypes {
    private static final Pattern LOCATION_SUFFIX = Pattern.compile(
        "(?::[0-9]+(?::[0-9]+)?(?:[-–][0-9]+(?::[0-9]+)?)?|#L[0-9]+(?:C[0-9]+)?(?:-L?[0-9]+(?:C[0-9]+)?)?)[)\\]}]*$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> TEXT_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "txt", "text", "log", "out", "csv", "tsv", "psv",
        "md", "markdown", "mdx", "rmd", "qmd", "rst", "adoc", "asciidoc", "org", "tex", "sty", "cls", "bib",
        "kt", "kts", "java", "groovy", "gradle", "scala", "sc", "clj", "cljs", "edn", "sbt", "pom", "ivy",
        "py", "pyi", "pyw", "rb", "pl", "pm", "php", "lua", "r", "jl", "dart", "swift", "m", "mm",
        "js", "mjs", "cjs", "jsx", "ts", "mts", "cts", "tsx", "vue", "svelte", "astro", "coffee",
        "c", "h", "cc", "cpp", "cxx", "c++", "hpp", "hh", "hxx", "h++", "cs", "fs", "fsx",
        "go", "rs", "zig", "nim", "v", "d", "hs", "ml", "mli", "ex", "exs", "erl", "elm",
        "s", "asm", "ld", "lds", "def", "idl", "aidl", "dts", "dtsi", "te", "cil",
        "wgsl", "glsl", "vert", "frag", "hlsl", "metal", "cu", "cuh", "cl", "sol", "move", "cairo",
        "sh", "bash", "zsh", "fish", "ksh", "ps1", "psm1", "bat", "cmd", "awk", "sed",
        "json", "jsonc", "json5", "jsonl", "ndjson", "ipynb",
        "xml", "xsd", "xsl", "plist", "html", "htm", "xhtml", "css", "scss", "sass", "less",
        "yaml", "yml", "toml", "ini", "cfg", "conf", "cnf", "config", "properties", "prop", "env", "lock", "pro",
        "cmake", "mk", "make", "ninja", "bazel", "bzl", "star", "gn", "gni", "bp", "ron", "kdl", "cue", "dhall",
        "hcl", "tf", "tfvars", "nix", "prisma", "xcconfig", "pbxproj", "entitlements", "strings", "arb", "po", "pot",
        "sql", "graphql", "gql", "proto", "thrift", "fbs", "capnp", "avsc",
        "patch", "diff", "srt", "vtt", "ics", "vcf", "eml", "http", "rest",
        "service", "socket", "timer", "target", "mount", "desktop", "rules", "rc",
        "mmd", "mermaid", "puml", "plantuml", "dot", "gv", "g4", "bnf", "ebnf",
        "csproj", "vbproj", "fsproj", "sln", "nuspec", "podspec", "gemspec", "cabal",
        "gitignore", "gitattributes", "gitmodules", "gitconfig", "editorconfig", "dockerignore",
        "npmrc", "nvmrc", "yarnrc", "bashrc", "bash_profile", "bash_aliases",
        "zshrc", "zprofile", "zshenv", "zlogin", "profile", "inputrc", "vimrc",
        "clang-format", "clang-tidy", "prettierrc", "eslintrc", "browserslistrc",
        "flake8", "pylintrc", "python-version", "node-version", "tool-versions", "htaccess"
    )));

    private static final Set<String> TEXT_FILENAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "makefile", "gnumakefile", "dockerfile", "containerfile", "jenkinsfile", "vagrantfile",
        "gemfile", "rakefile", "podfile", "procfile", "brewfile", "justfile", "cmakelists.txt",
        "kconfig", "kbuild", "license", "licence", "copying", "notice", "authors", "contributors",
        "maintainers", "owners", "patents", "security", "version", "readme", "changelog", "todo",
        "gradlew", "codeowners", "build", "workspace", "manifest"
    )));

    private static final Set<String> RASTER_IMAGE_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "avif", "heic", "heif"
    )));

    private static final Set<String> MARKDOWN_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "md", "markdown", "mdx"
    )));

    private static final Set<String> KNOWN_BINARY_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "apk", "aab", "zip", "gz", "tgz", "tar", "bz2", "xz", "zst", "7z", "rar",
        "mp3", "wav", "ogg", "flac", "m4a", "aac", "opus",
        "mp4", "webm", "mkv", "avi", "mov",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
        "so", "o", "a", "dex", "odex", "vdex", "art", "jar", "war", "ear", "class", "wasm", "pyc", "pyo",
        "db", "sqlite", "sqlite3", "ttf", "otf", "woff", "woff2", "ico", "bin", "elf", "img", "iso", "dmg"
    )));

    private TerminalFileTypes() {}

    public static String stripLocationSuffix(String value) {
        if (value == null || value.isEmpty()) return "";
        return LOCATION_SUFFIX.matcher(value.trim()).replaceFirst("");
    }

    public static String baseNameLower(String name) {
        if (name == null || name.isEmpty()) return "";
        String clean = name.trim();
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int hash = clean.indexOf('#');
        if (hash >= 0) clean = clean.substring(0, hash);
        clean = stripLocationSuffix(clean);
        if (clean.isEmpty() || clean.endsWith("/")) return "";
        int slash = clean.lastIndexOf('/');
        String base = slash >= 0 ? clean.substring(slash + 1) : clean;
        return base.toLowerCase(Locale.ROOT);
    }

    public static String extensionLower(String name) {
        String file = baseNameLower(name);
        if (file.isEmpty()) return "";
        int dot = file.lastIndexOf('.');
        if (dot < 0 || dot == file.length() - 1) return "";
        return file.substring(dot + 1);
    }

    public static boolean isTextName(String name) {
        String file = baseNameLower(name);
        if (file.isEmpty()) return false;
        if (TEXT_FILENAMES.contains(file)) return true;
        if (file.equals(".env") || file.startsWith(".env.")) return true;
        if (file.startsWith("dockerfile.") || file.startsWith("containerfile.") || file.startsWith("makefile.")) return true;
        int dot = file.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < file.length()) {
            return TEXT_EXTENSIONS.contains(file.substring(dot + 1));
        }
        return false;
    }

    public static boolean isSvgName(String name) {
        return "svg".equals(extensionLower(name));
    }

    public static boolean isTerminalTextPreviewable(String name) {
        return isTextName(name) || isSvgName(name);
    }

    public static boolean isRasterImageName(String name) {
        return RASTER_IMAGE_EXTENSIONS.contains(extensionLower(name));
    }

    public static boolean isPdfName(String name) {
        return "pdf".equals(extensionLower(name));
    }

    public static boolean isMarkdownName(String name) {
        return MARKDOWN_EXTENSIONS.contains(extensionLower(name));
    }

    public static boolean isKnownBinaryName(String name) {
        return KNOWN_BINARY_EXTENSIONS.contains(extensionLower(name));
    }

    public static boolean isKnownFileTarget(String value) {
        String file = baseNameLower(value);
        if (file.isEmpty()) return false;
        return isTerminalTextPreviewable(file)
            || isRasterImageName(file)
            || isPdfName(file)
            || isKnownBinaryName(file);
    }

    public static String mimeForName(String name) {
        String ext = extensionLower(name);
        switch (ext) {
            case "png": return "image/png";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            case "avif": return "image/avif";
            case "heic":
            case "heif": return "image/heif";
            case "svg": return "image/svg+xml";
            case "pdf": return "application/pdf";
            case "md":
            case "markdown":
            case "mdx": return "text/markdown";
            case "diff":
            case "patch": return "text/x-diff";
            case "json":
            case "jsonc":
            case "json5":
            case "ipynb": return "application/json";
            case "jsonl":
            case "ndjson": return "application/x-ndjson";
            case "xml":
            case "xsd":
            case "xsl":
            case "plist": return "application/xml";
            case "html":
            case "htm":
            case "xhtml": return "text/html";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "ogg": return "audio/ogg";
            case "m4a": return "audio/mp4";
            case "flac": return "audio/flac";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "zip": return "application/zip";
            case "gz":
            case "tgz": return "application/gzip";
            case "apk": return "application/vnd.android.package-archive";
            case "doc": return "application/msword";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls": return "application/vnd.ms-excel";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt": return "application/vnd.ms-powerpoint";
            case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default:
                return isTextName(name) ? "text/plain" : null;
        }
    }

    public static boolean hasBinaryMagic(byte[] bytes, int length) {
        if (bytes == null || length <= 0) return false;
        int n = Math.min(length, bytes.length);
        if (n >= 4 && bytes[0] == (byte) 0x7f && bytes[1] == 'E' && bytes[2] == 'L' && bytes[3] == 'F') return true;
        if (n >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
            && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a) return true;
        if (n >= 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff) return true;
        if (n >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
            && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') return true;
        if (n >= 5 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-') return true;
        if (n >= 4 && bytes[0] == 'P' && bytes[1] == 'K' && (bytes[2] == 3 || bytes[2] == 5 || bytes[2] == 7)
            && (bytes[3] == 4 || bytes[3] == 6 || bytes[3] == 8)) return true;
        if (n >= 2 && bytes[0] == 0x1f && bytes[1] == (byte) 0x8b) return true;
        if (n >= 6 && bytes[0] == (byte) 0xfd && bytes[1] == '7' && bytes[2] == 'z' && bytes[3] == 'X'
            && bytes[4] == 'Z' && bytes[5] == 0x00) return true;
        if (n >= 4 && bytes[0] == 0x28 && bytes[1] == (byte) 0xb5 && bytes[2] == 0x2f && bytes[3] == (byte) 0xfd) return true;
        if (n >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
            && ((bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P')
                || (bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E'))) return true;
        if (n >= 12 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') return true;
        if (n >= 4 && bytes[0] == 'O' && bytes[1] == 'g' && bytes[2] == 'g' && bytes[3] == 'S') return true;
        if (n >= 4 && bytes[0] == 'f' && bytes[1] == 'L' && bytes[2] == 'a' && bytes[3] == 'C') return true;
        if (n >= 16 && startsWithAscii(bytes, n, "SQLite format 3\0")) return true;
        if (n >= 4 && bytes[0] == 0x00 && bytes[1] == 'a' && bytes[2] == 's' && bytes[3] == 'm') return true;
        if (n >= 4 && bytes[0] == 'd' && bytes[1] == 'e' && bytes[2] == 'x' && bytes[3] == '\n') return true;
        return false;
    }

    private static boolean startsWithAscii(byte[] bytes, int n, String prefix) {
        if (n < prefix.length()) return false;
        for (int i = 0; i < prefix.length(); i++) {
            if ((bytes[i] & 0xff) != (prefix.charAt(i) & 0xff)) return false;
        }
        return true;
    }

    public static boolean looksLikeText(byte[] sample, int length) {
        if (sample == null || length <= 0) return false;
        int n = Math.min(length, Math.min(sample.length, 8192));
        if (hasBinaryMagic(sample, n)) return false;
        int i = 0;
        if (n >= 3 && sample[0] == (byte) 0xef && sample[1] == (byte) 0xbb && sample[2] == (byte) 0xbf) i = 3;
        int badControl = 0;
        int utf8Checked = 0;
        while (i < n) {
            int b = sample[i] & 0xff;
            if (b == 0) return false;
            if (b < 0x80) {
                if (b < 0x20 && b != '\t' && b != '\n' && b != '\r' && b != '\f' && b != 0x1b) {
                    badControl++;
                } else if (b == 0x7f) {
                    badControl++;
                }
                i++;
                utf8Checked++;
                continue;
            }
            int seqLen;
            int cp;
            if ((b & 0xe0) == 0xc0) {
                seqLen = 2;
                cp = b & 0x1f;
            } else if ((b & 0xf0) == 0xe0) {
                seqLen = 3;
                cp = b & 0x0f;
            } else if ((b & 0xf8) == 0xf0) {
                seqLen = 4;
                cp = b & 0x07;
            } else {
                return false;
            }
            if (i + seqLen > n) {
                if (n < length) break;
                return false;
            }
            for (int j = 1; j < seqLen; j++) {
                int cont = sample[i + j] & 0xff;
                if ((cont & 0xc0) != 0x80) return false;
                cp = (cp << 6) | (cont & 0x3f);
            }
            if ((seqLen == 2 && cp < 0x80)
                || (seqLen == 3 && (cp < 0x800 || (cp >= 0xd800 && cp <= 0xdfff)))
                || (seqLen == 4 && (cp < 0x10000 || cp > 0x10ffff))) {
                return false;
            }
            i += seqLen;
            utf8Checked++;
        }
        return utf8Checked == 0 || (badControl * 100 <= utf8Checked);
    }

    public static String decodeUtf8Fallback(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
