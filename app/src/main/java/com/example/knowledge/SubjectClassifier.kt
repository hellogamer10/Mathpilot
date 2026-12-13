package com.example.knowledge

import com.example.math.QuestionType
import com.example.math.SubjectCategory

internal data class QuizOption(
    val label: String,
    val text: String
)

internal data class ClassifiedQuestion(
    val subject: SubjectCategory,
    val questionType: QuestionType,
    val cleanedQuestion: String,
    val options: List<QuizOption>,
    val assertion: String? = null,
    val reason: String? = null,
    val isTimeSensitive: Boolean = false,
    val requiresVisualDiagram: Boolean = false
)

/**
 * Deterministic multi-subject and question-format classifier.
 * Zero ML runtime memory overhead; detects subject, question structure (MCQ, True/False,
 * Fill in the Blanks, Assertion-Reason, Match the Following, Diagram/Chart, Numerical, Factual),
 * and extracts candidate answer options cleanly.
 */
internal object SubjectClassifier {

    private val OPTION_LINE_REGEX = Regex("""^\s*\(?([A-Da-d1-4])\s*[.):\]]\s+(.+?)\s*$""")
    private val ASSERTION_REGEX = Regex("""Assertion\s*\(?A\)?\s*[:\-]\s*(.+)""", RegexOption.IGNORE_CASE)
    private val REASON_REGEX = Regex("""Reason\s*\(?R\)?\s*[:\-]\s*(.+)""", RegexOption.IGNORE_CASE)

    fun classify(
        rawInput: String,
        overrideSubject: SubjectCategory? = null
    ): ClassifiedQuestion {
        val normalizedSpace = rawInput.trim()
        val lower = normalizedSpace.lowercase()
        val lines = normalizedSpace.lines().map { it.trim() }.filter { it.isNotEmpty() }

        val options = mutableListOf<QuizOption>()
        val stemLines = mutableListOf<String>()
        for (line in lines) {
            val optMatch = OPTION_LINE_REGEX.matchEntire(line)
            if (optMatch != null && lines.size >= 2) {
                options.add(QuizOption(optMatch.groupValues[1].uppercase(), optMatch.groupValues[2].trim()))
            } else {
                stemLines.add(line)
            }
        }
        val stem = if (stemLines.isNotEmpty()) stemLines.joinToString(" ") else normalizedSpace

        val assertion = lines.firstNotNullOfOrNull { ASSERTION_REGEX.find(it)?.groupValues?.get(1)?.trim() }
        val reason = lines.firstNotNullOfOrNull { REASON_REGEX.find(it)?.groupValues?.get(1)?.trim() }

        val requiresDiagram = Regex(
            """\b(?:in the (?:given )?(?:figure|diagram|graph|chart|map|table|circuit|image)|from the (?:figure|diagram|graph|chart|map|table)|refer to the (?:diagram|figure|map|chart))\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(lower)

        val isTimeSensitive = Regex(
            """\b(?:current(?:ly)?|today|this year|latest|202[4-9]|203\d|incumbent|who is the present|recent(?:ly)?)\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(lower)

        val questionType = detectQuestionType(lower, options, assertion, reason, requiresDiagram)
        val detectedSubject = if (overrideSubject != null && overrideSubject != SubjectCategory.AUTO) {
            overrideSubject
        } else {
            detectSubject(lower, options)
        }

        return ClassifiedQuestion(
            subject = detectedSubject,
            questionType = questionType,
            cleanedQuestion = stem,
            options = options,
            assertion = assertion,
            reason = reason,
            isTimeSensitive = isTimeSensitive,
            requiresVisualDiagram = requiresDiagram
        )
    }

    private fun detectQuestionType(
        lower: String,
        options: List<QuizOption>,
        assertion: String?,
        reason: String?,
        requiresDiagram: Boolean
    ): QuestionType {
        if (assertion != null && reason != null) return QuestionType.ASSERTION_REASON
        if (lower.contains("match the following") || lower.contains("column i") || lower.contains("list i")) {
            return QuestionType.MATCH_FOLLOWING
        }
        if (requiresDiagram) return QuestionType.VISUAL_DIAGRAM
        if (lower.contains("true or false") || lower.contains("true/false") ||
            Regex("""\b(?:is it true|state true or false)\b""").containsMatchIn(lower)
        ) {
            return QuestionType.TRUE_FALSE
        }
        if (lower.contains("___") || lower.contains("fill in the blank") || Regex("""\.\.\.|\[_+\]""").containsMatchIn(lower)) {
            return QuestionType.FILL_IN_BLANKS
        }
        if (options.size >= 2) return QuestionType.MCQ
        if (Regex("""^(?:define|what is meant by|meaning of|explain the term)\b""").containsMatchIn(lower)) {
            return QuestionType.DEFINITION
        }
        if (Regex("""^(?:explain|describe|why does|how does|discuss|compare)\b""").containsMatchIn(lower)) {
            return if (lower.length > 90) QuestionType.LONG_ANSWER else QuestionType.SHORT_ANSWER
        }
        if (Regex("""[+\-*/^=√∛∫]|(?:\b(?:sin|cos|tan|log|ln|det|lim|d/dx|gcd|lcm|mean|median|area|volume|perimeter|solve|calculate|compute|evaluate)\b)""").containsMatchIn(lower)) {
            return QuestionType.NUMERICAL
        }
        return QuestionType.DIRECT_FACTUAL
    }

    fun detectSubject(lower: String, options: List<QuizOption> = emptyList()): SubjectCategory {
        val optTexts = options.map { it.text.trim().lowercase() }.toSet()
        if (("a" in optTexts && "an" in optTexts) || ("in" in optTexts && "on" in optTexts && "at" in optTexts)) {
            return SubjectCategory.GRAMMAR
        }
        return when {
            Regex("""\b(ohm|voltage|volt|ampere|resistance|kinematics|velocity|acceleration|momentum|newton|joule|watt|kinetic energy|potential energy|gravity|refraction|lens|magnetic|circuit|thermodynamics|wavelength|frequency|hertz|force\s*=|f\s*=\s*ma)\b""").containsMatchIn(lower) ->
                SubjectCategory.PHYSICS
            Regex("""\b(molar mass|mole|molarity|ph\b|poh\b|acid|alkali|covalent|ionic|periodic table|atomic number|valency|hydrocarbon|isotope|oxidation|reduction|catalyst|h2o|co2|nacl|h2so4|ideal gas|avogadro|boyle)\b""").containsMatchIn(lower) ->
                SubjectCategory.CHEMISTRY
            Regex("""\b(mitochondria|photosynthesis|cell|dna|rna|enzyme|nucleus|chloroplast|osmosis|mitosis|meiosis|chromosome|hemoglobin|neuron|nephron|xylem|phloem|genetics|ecosystem|bacteria|virus|respiration|heart|liver|kidney)\b""").containsMatchIn(lower) ->
                SubjectCategory.BIOLOGY
            Regex("""\b(planet|galaxy|star|black hole|solar system|orbit|light year|parsec|supernova|comet|asteroid|eclipse|jupiter|saturn|mars|venus|mercury|neptune|uranus|milky way|hubble|kepler)\b""").containsMatchIn(lower) ->
                SubjectCategory.ASTRONOMY
            Regex("""\b(binary|hexadecimal|octal|algorithm|big-o|complexity|stack|queue|linked list|hash table|cpu|ram|cache|compiler|operating system|sql|database|boolean|xor|nand|logic gate|tcp|http|osi model|recursion|bit|byte)\b""").containsMatchIn(lower) ->
                SubjectCategory.COMPUTER_SCIENCE
            Regex("""\b(ecosystem|biodiversity|pollution|greenhouse|ozone|renewable|climate change|deforestation|carbon footprint|acid rain|conservation|watershed|sustainable|biodegradable)\b""").containsMatchIn(lower) ->
                SubjectCategory.ENVIRONMENTAL_SCIENCE
            Regex("""\b(gdp|gnp|inflation|deflation|microeconomics|macroeconomics|fiscal policy|monetary policy|elasticity|demand|supply|opportunity cost|tariff|central bank|recession|monopoly|oligopoly)\b""").containsMatchIn(lower) ->
                SubjectCategory.ECONOMICS
            Regex("""\b(constitution|parliament|democracy|fundamental rights|judiciary|supreme court|president|prime minister|federation|bicameral|amendment|citizen|election|municipality|panchayat|civics)\b""").containsMatchIn(lower) ->
                SubjectCategory.CIVICS
            Regex("""\b(sovereignty|treaty of|political|ideology|cold war|united nations|geopolitics|totalitarian|authoritarian|socialism|capitalism|liberalism|republic)\b""").containsMatchIn(lower) ->
                SubjectCategory.POLITICAL_SCIENCE
            Regex("""\b(war|revolution|empire|dynasty|treaty|independence|ancient|medieval|renaissance|civilization|king|emperor|pharaoh|battle of|century|colonial|1947|1776|1789|1914|1939|1945)\b""").containsMatchIn(lower) ->
                SubjectCategory.HISTORY
            Regex("""\b(capital of|continent|ocean|river|mountain|plateau|equator|latitude|longitude|monsoon|desert|archipelago|peninsula|strait|tropic of|highest peak|longest river|country)\b""").containsMatchIn(lower) ->
                SubjectCategory.GEOGRAPHY
            Regex("""\b(shakespeare|novel|poem|poet|author of|wrote|sonnet|metaphor|simile|alliteration|protagonist|tragedy|hamlet|macbeth|odyssey|iliad|novel|drama|literary)\b""").containsMatchIn(lower) ->
                SubjectCategory.LITERATURE
            Regex("""\b(noun|verb|adjective|adverb|pronoun|preposition|conjunction|interjection|tense|passive voice|active voice|synonym|antonym|article|plural of|past participle|grammar|punctuation|subject-verb)\b""").containsMatchIn(lower) ->
                SubjectCategory.GRAMMAR
            Regex("""\b(vocabulary|translate|meaning of the word|etymology|idiom|phrase|prefix|suffix|homophone|spanish|french|german|latin|hindi)\b""").containsMatchIn(lower) ->
                SubjectCategory.LANGUAGE
            Regex("""\b(current|latest|2025|2026|nobel prize|olympics|summit|recent)\b""").containsMatchIn(lower) ->
                SubjectCategory.CURRENT_AFFAIRS
            Regex("""\b(scientific|hypothesis|experiment|si unit|matter|energy|density|boiling point|freezing point)\b""").containsMatchIn(lower) ->
                SubjectCategory.SCIENCE
            Regex("""[+\-*/^=√∛∫<>≤≥]|(?:\b(?:sin|cos|tan|log|ln|det|lim|d/dx|gcd|lcm|mean|median|triangle|circle|cylinder|sphere|equation|factor|expand|solve|calculate)\b)""").containsMatchIn(lower) ->
                SubjectCategory.MATHEMATICS
            else -> SubjectCategory.GENERAL_KNOWLEDGE
        }
    }
}
