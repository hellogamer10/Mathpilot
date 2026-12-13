package com.example.data

import com.example.math.ProblemSource

data class HistoryEntry(
    val id: Long,
    val question: String,
    val interpretedExpression: String,
    val answer: String,
    val exactFraction: String?,
    val steps: List<String>,
    val confidence: Float?,
    val source: ProblemSource,
    val createdAtMillis: Long
)
