package com.hossamaldeenhassan.nazzel

import java.net.URI
import java.util.Locale

/**
 * Pure helpers for batch work: link parsing, duplicate detection, episode
 * naming, size estimates and version comparison. No Android types here so
 * the logic can be unit-tested on a plain JVM. Engine.validateUrl still
 * re-validates every link right before yt-dlp sees it; nothing in this file
 * is a substitute for that check.
 */

const val MAX_BATCH_LINKS = 50

data class ParsedLinks(
    val valid: List<String>,
    val invalid: List<String>,
    val duplicatesRemoved: Int,
    val overLimit: Int
)

private val urlRegex = Regex("https?://[^\\s,;\"'<>]+", RegexOption.IGNORE_CASE)

private fun cleanToken(raw: String): String =
    raw.trim().trim('<', '>', '"', '\'', '(', '[', '{')
        .trimEnd(')', ']', '}', '.', '،', '؛', '!', '?')

/** Structural mirror of Engine.validateUrl, without Android Uri. */
fun looksLikeSafePublicUrl(raw: String): Boolean {
    val url = raw.trim()
    if (url.isEmpty() || url.any { it.isWhitespace() || it.isISOControl() } || url.startsWith("-")) {
        return false
    }
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase().orEmpty()
    if ((scheme != "https" && scheme != "http") || host.isEmpty() || uri.userInfo != null) {
        return false
    }
    if (host == "localhost" || host.endsWith(".local")) return false
    if (host == "::1" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) {
        return false
    }
    val parts = host.split(".")
    if (parts.size == 4) {
        val n = parts.map { it.toIntOrNull() }
        if (n.all { it != null && it in 0..255 }) {
            val a = n[0]!!; val b = n[1]!!
            if (a == 10 || a == 127 || a == 0 || (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) || (a == 169 && b == 254)
            ) return false
        }
    }
    return true
}

/**
 * Parses a pasted block into links: one per line, or separated by spaces,
 * commas or semicolons; share-sheet prose around a link is ignored, lines
 * starting with # are comments. Exact duplicates are removed (counted),
 * invalid single-token lines are kept so the user sees what was skipped.
 */
fun parseLinks(text: String): ParsedLinks {
    val uncommented = text.lines()
        .filterNot { it.trimStart().startsWith("#") }
        .joinToString("\n")
    val found = urlRegex.findAll(uncommented).map { cleanToken(it.value) }.toList()
    val invalid = ArrayList<String>()
    if (found.isEmpty()) {
        uncommented.split(Regex("[\\s,;]+"))
            .map { cleanToken(it) }
            .filter { it.isNotBlank() }
            .forEach { invalid += it }
    } else {
        // A lone token on its own line that is not a link is probably a
        // broken link the user meant to include; prose lines are ignored.
        uncommented.lines().forEach { line ->
            val t = cleanToken(line)
            if (t.isNotBlank() && !t.contains(' ') && !urlRegex.containsMatchIn(t) &&
                t.length > 3 && t.contains('.')
            ) invalid += t
        }
    }
    val seen = HashSet<String>()
    val valid = ArrayList<String>()
    var duplicates = 0
    for (candidate in found) {
        if (!looksLikeSafePublicUrl(candidate)) {
            if (candidate !in invalid) invalid += candidate
            continue
        }
        if (!seen.add(candidate)) {
            duplicates++
            continue
        }
        valid += candidate
    }
    val overLimit = (valid.size - MAX_BATCH_LINKS).coerceAtLeast(0)
    return ParsedLinks(valid.take(MAX_BATCH_LINKS), invalid.distinct(), duplicates, overLimit)
}

/** Links found in clipboard text, only ever called from an explicit tap. */
fun extractClipboardLinks(text: String?): List<String> {
    if (text.isNullOrBlank()) return emptyList()
    return parseLinks(text).valid
}

fun normalizeTitle(raw: String): String {
    val noExt = raw.substringBeforeLast('.', raw)
    return noExt.lowercase(Locale.ROOT)
        .replace(Regex("[_\\-]+"), " ")
        .replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

/**
 * Duplicate guess by name and size: same normalized title (or one contains
 * the other) and, when both sizes are known, sizes within 2% / 1 MB.
 * Returns the existing file name when it looks like a duplicate.
 */
fun duplicateOf(
    title: String,
    approxBytes: Long,
    existing: List<Pair<String, Long>>
): String? {
    val wanted = normalizeTitle(title)
    if (wanted.length < 3) return null
    for ((name, size) in existing) {
        val have = normalizeTitle(name)
        if (have.length < 3) continue
        val nameMatch = have == wanted ||
            (have.length >= 8 && wanted.contains(have)) ||
            (wanted.length >= 8 && have.contains(wanted))
        if (!nameMatch) continue
        if (approxBytes <= 0L || size <= 0L) return name
        val tolerance = maxOf(1024L * 1024L, size / 50L)
        if (kotlin.math.abs(size - approxBytes) <= tolerance) return name
    }
    return null
}

fun truncateUtf8Bytes(text: String, maxBytes: Int): String {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text
    return String(bytes, 0, maxBytes, Charsets.UTF_8)
        .replace("\uFFFD", "").trimEnd()
}

/** Preserve Arabic/Chinese titles; replace only filesystem-illegal chars. */
fun sanitizeFileBase(raw: String): String =
    truncateUtf8Bytes(
        raw.replace(Regex("[\\/:*?\"<>|\\p{Cntrl}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim().trim('.'),
        180
    ).ifBlank { "video" }

/**
 * Short, filesystem-safe temporary template. Long titles with brackets can
 * make yt-dlp's .part rename fail on Android; the readable title is applied
 * only when publishing the finished file.
 */
fun downloadTitleTemplate(): String = "nazzel-%(id).40s-%(format_id).20s.%(ext)s"

/** Readable final name: sanitised title capped at 120 UTF-8 bytes plus id. */
fun readableFinalName(title: String, tempName: String, ext: String): String {
    val id = tempName.removePrefix("nazzel-").substringBefore('-').takeIf { it.isNotBlank() }
    val base = truncateUtf8Bytes(sanitizeFileBase(title), 120).trim().ifBlank { "video" }
    return if (id == null) "$base.$ext" else "$base [$id].$ext"
}

/**
 * Live compression estimate for Android. Resolution and quality are the
 * main size drivers; the preset also carries the speed trade-off (fast
 * caps frame rate, smallest keeps it and is slower). Target overrides.
 */
fun estimateCompressBytes(
    sourceBytes: Long,
    durationMs: Long,
    width: Int,
    height: Int,
    maxHeight: Int,
    bitsPerPixel: Double,
    audioKbps: Int,
    sourceCapFactor: Double,
    resolutionCapFactor: Double = 1.0,
    targetMb: Double? = null
): Long {
    if (targetMb != null) {
        return if (targetMb > 0) (targetMb * 1024.0 * 1024.0).toLong() else 0L
    }
    if (sourceBytes <= 0L || durationMs <= 0L) return 0L
    val sourceShort = minOf(width, height).takeIf { it > 0 } ?: maxHeight.takeIf { it > 0 } ?: 720
    val scale = if (maxHeight > 0) minOf(1.0, maxHeight.toDouble() / sourceShort) else 1.0
    val outWidth = maxOf(2, ((width.takeIf { it > 0 } ?: 1280) * scale).toInt())
    val outHeight = maxOf(2, ((height.takeIf { it > 0 } ?: 720) * scale).toInt())
    var videoBps = outWidth.toDouble() * outHeight * 30.0 * bitsPerPixel
    val sourceTotalBps = sourceBytes * 8.0 * 1000.0 / durationMs
    val sourceVideoBps = maxOf(80_000.0, sourceTotalBps - audioKbps * 1000.0)
    videoBps = minOf(videoBps, sourceVideoBps * sourceCapFactor)
    val resolutionCap = when {
        maxHeight in 1..360 -> 650_000.0
        maxHeight in 361..480 -> 1_000_000.0
        maxHeight in 481..720 -> 2_000_000.0
        else -> 4_000_000.0
    }
    videoBps = minOf(videoBps, resolutionCap * resolutionCapFactor).coerceIn(80_000.0, 20_000_000.0)
    return ((videoBps + audioKbps * 1000.0) * durationMs / 8000.0).toLong()
}

/** Optional organised episode naming, e.g. "مسلسل كذا - الحلقة 03". */
fun episodeName(series: String, startNumber: Int, index: Int, arabic: Boolean): String {
    val number = (startNumber.coerceAtLeast(1) + index)
    val padded = if (number < 100) number.toString().padStart(2, '0') else number.toString()
    val label = if (arabic) "الحلقة $padded" else "Episode $padded"
    val cleanSeries = sanitizeFileBase(series)
    return if (series.isBlank()) label else "$cleanSeries - $label"
}

/**
 * Approximate bytes for the one quality chosen for a whole batch, from the
 * per-link qualities Engine.fetch already estimated. 0 means honestly
 * unknown, never a fake zero-size promise.
 */
fun approxBytesFor(info: MediaInfo, height: Int, audioOnly: Boolean): Long {
    if (audioOnly) {
        return info.qualities.firstOrNull { it.audioOnly }?.approxBytes ?: 0L
    }
    if (height == 0) {
        return info.qualities.filter { !it.audioOnly }.maxOfOrNull { it.approxBytes } ?: 0L
    }
    val atOrBelow = info.qualities.filter { !it.audioOnly && it.height in 1..height }
    val best = atOrBelow.maxByOrNull { it.height }
        ?: info.qualities.filter { !it.audioOnly && it.height > height }.minByOrNull { it.height }
    return best?.approxBytes ?: 0L
}

enum class BudgetVerdict { NO_BUDGET, WITHIN, OVER, UNKNOWN }

fun budgetVerdict(knownBytes: Long, unknownCount: Int, budgetBytes: Long): BudgetVerdict = when {
    budgetBytes <= 0L -> BudgetVerdict.NO_BUDGET
    knownBytes > budgetBytes -> BudgetVerdict.OVER
    unknownCount > 0 -> BudgetVerdict.UNKNOWN
    else -> BudgetVerdict.WITHIN
}

fun humanSize(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    else -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
}

/** Numeric dotted-version compare; ignores a leading v and any suffix. */
fun compareVersions(a: String, b: String): Int {
    fun parts(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
            .split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    val left = parts(a)
    val right = parts(b)
    for (i in 0 until maxOf(left.size, right.size)) {
        val diff = (left.getOrNull(i) ?: 0) - (right.getOrNull(i) ?: 0)
        if (diff != 0) return diff
    }
    return 0
}

/** Arabic-Indic digits and decimal separators to plain ASCII numbers. */
fun normalizeDigitsInput(raw: String): String = raw.map { c ->
    when (c) {
        in '٠'..'٩' -> ('0' + (c - '٠'))
        '٫' -> '.'
        ',' -> '.'
        else -> c
    }
}.joinToString("")
