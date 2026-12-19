package com.example.knowledge

import com.example.math.SubjectCategory
import java.security.MessageDigest

/**
 * Computes deterministic, canonical SHA-256 fingerprints of classified quiz questions
 * so minor whitespace/punctuation jitter never triggers duplicate solves or API calls.
 */
internal object QuestionFingerprint {

    fun compute(
        classified: ClassifiedQuestion,
        overrideSubject: SubjectCategory = SubjectCategory.AUTO,
        selectionZoneKey: String? = null
    ): String {
        val effectiveSubject = if (overrideSubject != SubjectCategory.AUTO) {
            overrideSubject
        } else {
            classified.subject
        }
        val normalizedStem = normalizeTextForHash(classified.cleanedQuestion)
        val normalizedOpts = classified.options
            .map { "${it.label.uppercase()}:${normalizeTextForHash(it.text)}" }
            .sorted()
            .joinToString("|")
        val zonePart = selectionZoneKey?.takeIf { it.isNotBlank() && it != "FULL" } ?: "FULL"

        val canonical = "${effectiveSubject.name}::$zonePart::$normalizedStem::$normalizedOpts"
        return sha256Hex(canonical)
    }

    fun computeRaw(
        rawText: String,
        overrideSubject: SubjectCategory = SubjectCategory.AUTO
    ): String {
        val cleaned = OcrTextCleaner.cleanPreservingMeaning(rawText)
        val classified = SubjectClassifier.classify(cleaned, overrideSubject)
        return compute(classified, overrideSubject)
    }

    private fun normalizeTextForHash(input: String): String {
        return input.lowercase()
            .replace("×", "*")
            .replace("÷", "/")
            .replace("−", "-")
            .replace(Regex("""[\s]+"""), " ")
            .replace(Regex("""[.,!?;:'"]+$"""), "")
            .trim()
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(Character.forDigit((b.toInt() shr 4) and 0xF, 16))
            sb.append(Character.forDigit(b.toInt() and 0xF, 16))
        }
        return sb.toString()
    }
}
