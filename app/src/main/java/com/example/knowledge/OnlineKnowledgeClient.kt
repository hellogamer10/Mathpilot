package com.example.knowledge

import com.example.math.MathSolveResult
import com.example.math.ProblemSource

/**
 * Compatibility facade delegating zero-API-key public knowledge lookups to
 * [PublicKnowledgeRouter] while enforcing Offline-Only privacy guarantees:
 * - Strictly skipped whenever [offlineOnlyMode] is true.
 * - Never uploads screenshots, images, keys, or device identifiers.
 */
internal object OnlineKnowledgeClient {

    fun clearCache() {
        PublicKnowledgeRouter.clearCache()
    }

    fun lookupQuestion(
        rawInput: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?,
        offlineOnlyMode: Boolean
    ): MathSolveResult.Success? {
        if (offlineOnlyMode) return null
        return when (val res = PublicKnowledgeRouter.lookupAndVerify(rawInput, classified, source, confidence)) {
            is MathSolveResult.Success -> res
            is MathSolveResult.Failure -> null
        }
    }

    internal fun buildSearchQuery(question: String): String {
        val subj = SubjectClassifier.classify(question).subject
        return PublicKnowledgeRouter.buildFocusedSearchQuery(question, subj)
    }
}
