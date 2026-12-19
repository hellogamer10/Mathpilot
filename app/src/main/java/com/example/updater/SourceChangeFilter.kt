package com.example.updater

import java.net.URI

/**
 * Classifies repository file changes to separate real Android build-affecting changes
 * from documentation, temporary artifacts, and unrelated repo assets.
 * Also enforces HTTPS + trusted GitHub host allowlisting for all updater requests.
 */
object SourceChangeFilter {

    private val IGNORED_PREFIXES = listOf(
        "docs/",
        ".github/",
        ".aistudio/",
        ".build-outputs/",
        ".gradle/",
        "build/",
        "app/build/"
    )

    private val IGNORED_EXACT_NAMES = setOf(
        "readme.md",
        "readme",
        "readme.txt",
        "license",
        "license.md",
        "changelog.md",
        "contributing.md",
        "update-manifest.json",
        ".gitignore",
        ".env.example",
        "metadata.json"
    )

    private val RELEVANT_ROOT_FILES = setOf(
        "build.gradle.kts",
        "build.gradle",
        "settings.gradle.kts",
        "settings.gradle",
        "gradle.properties",
        "app/build.gradle.kts",
        "app/build.gradle",
        "app/proguard-rules.pro"
    )

    private val RELEVANT_EXTENSIONS = setOf(
        "kt", "kts", "java", "xml", "gradle", "properties", "pro", "toml", "ttf", "otf", "json"
    )

    private val NON_APP_IMAGE_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "webp", "gif", "svg", "bmp", "ico"
    )

    private val TEMP_EXTENSIONS = setOf(
        "tmp", "temp", "bak", "swp", "log", "part", "apk", "aab", "dex", "class", "jar"
    )

    fun isRelevantPath(rawPath: String): Boolean {
        val path = rawPath.trim().replace('\\', '/').trimStart('/')
        if (path.isEmpty()) return false
        val lower = path.lowercase()
        val fileName = lower.substringAfterLast('/')

        // Always ignore docs, CI workflows, manifest, build output, and temp files
        if (IGNORED_PREFIXES.any { lower.startsWith(it) }) return false
        if (fileName in IGNORED_EXACT_NAMES || lower in IGNORED_EXACT_NAMES) return false
        if (lower.contains("/build/") || lower.contains("/.gradle/")) return false

        val ext = fileName.substringAfterLast('.', "")
        if (ext == "md" || ext == "txt" || ext == "rst") return false
        if (ext in TEMP_EXTENSIONS) return false

        // Explicit build configuration files
        if (lower in RELEVANT_ROOT_FILES || lower.startsWith("gradle/")) return true

        // Application source, resources, manifest, and bundled assets
        if (lower.startsWith("app/src/main/")) {
            return true
        }

        // Ignore unrelated images/assets outside app/src/main/
        if (ext in NON_APP_IMAGE_EXTENSIONS) return false

        // Ignore unit test-only files from triggering app binary updates
        if (lower.startsWith("app/src/test/") || lower.startsWith("app/src/androidtest/")) return false

        return ext in RELEVANT_EXTENSIONS && lower.startsWith("app/")
    }

    fun filterRelevant(paths: List<String>): List<String> =
        paths.filter(::isRelevantPath).distinct()

    fun summarizeChangedFiles(paths: List<String>): String {
        val relevant = filterRelevant(paths)
        if (relevant.isEmpty()) return "No relevant app source changes"
        val names = relevant.take(4).map { it.substringAfterLast('/') }
        val extra = relevant.size - names.size
        val suffix = if (extra > 0) " (+$extra more)" else ""
        return "${relevant.size} source file${if (relevant.size == 1) "" else "s"} changed: ${names.joinToString(", ")}$suffix"
    }

    fun isTrustedHttpsUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        return runCatching {
            val uri = URI(trimmed)
            val host = uri.host?.lowercase() ?: return false
            host in UpdateConfig.TRUSTED_HOSTS && uri.userInfo == null
        }.getOrDefault(false)
    }

    fun isValidSha256Hex(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
