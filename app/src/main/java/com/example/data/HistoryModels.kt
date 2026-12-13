package com.example.data

import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SourceReference
import com.example.math.SubjectCategory

data class HistoryEntry(
    val id: Long,
    val question: String,
    val interpretedExpression: String,
    val answer: String,
    val exactFraction: String?,
    val steps: List<String>,
    val confidence: Float?,
    val source: ProblemSource,
    val createdAtMillis: Long,
    val subject: SubjectCategory = SubjectCategory.MATHEMATICS,
    val questionType: QuestionType = QuestionType.NUMERICAL,
    val explanation: String? = null,
    val sources: List<SourceReference> = emptyList(),
    val isUncertain: Boolean = false
)
