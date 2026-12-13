# QuizPilot

**QuizPilot** (upgraded from MathPilot) is a lightweight, universal Android screen scanner, draggable floating overlay assistant, deterministic symbolic math solver, and multi-subject quiz & academic helper designed for Android 10 through Android 16 and optimized for 2 GB–4 GB RAM devices.

## Architecture: Native Kotlin

QuizPilot is built 100% in **Kotlin** (Jetpack Compose Material 3 main UI, native Android `View` widgets for the floating overlay, `SQLiteOpenHelper` with non-destructive v1→v2 history migration, DataStore Preferences, and bundled ML Kit Text Recognition for offline OCR).

- **2 GB RAM Optimizations**:
  - Zero heavy networking/DI/ORM dependencies (no Retrofit, OkHttp, Hilt, Room/KSP, or Firebase). Optional public Wikipedia lookup uses Android's built-in `HttpURLConnection` + `org.json` with a 25-entry `LruCache` and 2.5s timeouts.
  - Pure Android `View` floating overlay (`DraggableOverlayContainer`) — drag from anywhere on the bar or pill, clamped cleanly inside screen bounds.
  - Pre-OCR 64-point luma frame deduplication, bounded `ImageReader` (`maxImages = 2`), max 1280px capture scaling, and immediate bitmap recycling.

## Supported Features & Scope

### 1. Deterministic Symbolic & Numerical Mathematics (Offline, Zero LLM Guessing)
- **Arithmetic & Number Systems**: Integers, decimals, negatives, exact fractions, mixed fractions (`1 3/4 + 1/4`), improper fractions, nested fractions, percentages (`25% of 200`), ratios & proportions, scientific notation (`1.5e6 * 2`), complex numbers (`(2+3i)*(1-4i)`).
- **Powers, Exponents & Radicals**: Squares/cubes/nth powers (`2^10`, `5^(-2)`), nth roots (`√25`, `∛125`, `⁴√81`), radical simplification (`√72 -> 6√2`), denominator rationalisation (`1/√2 -> √2/2`), symbolic power distribution (`(a^2*b^3)^(1/2)`), and strict `√(a+b)` vs `√a+b` AST scoping.
- **Stacked Fraction OCR Recovery**: Reconstructs vertical numerator / bar / denominator fractions detected in screen captures.
- **Algebra**: Polynomial expansion & factorisation, linear equations, quadratic & cubic/higher-degree equations, 2×2 & 3×3 simultaneous equation systems (`2x+y=5; x-y=1`), linear inequalities, absolute-value equations (`|2x-3|=5`), logarithmic & exponential equations.
- **Geometry & Coordinate Geometry**: Triangles, circles, rectangles/squares, polygons, 3D spheres/cylinders/cones/cubes, distance, midpoint, and slope.
- **Trigonometry**: `sin`, `cos`, `tan`, `csc`, `sec`, `cot`, inverse trig (`asin`, `acos`, `atan`), Degrees/Radians toggle, standard trig identities, and basic trig equations.
- **Calculus & Discrete Math**: Limits, symbolic derivatives (`d/dx`), definite integrals (Simpson's rule) & basic indefinite integrals, separable first-order ODEs, matrices (`det`, transpose, 2×2 inverse, `+`, `-`, `*`), vectors (`dot`, `cross`, `mag`), statistics (`mean`, `median`, `variance`, `stdev`), number theory (`gcd`, `lcm`, `isprime`, `primefactors`, `fib`), and AP/GP sequences.

### 2. Multi-Subject Academic & Quiz Support
- **19 Subject Categories** (`Auto` + manual override): Mathematics, Physics, Chemistry, Biology, Science, History, Geography, Civics, Political Science, Economics, General Knowledge, Computer Science, Environmental Science, Astronomy, Literature, Grammar, Language, Current Affairs, and Academic / General.
- **Question Types**: Numerical, MCQ, True/False, Fill in the Blanks, Assertion & Reason, Match the Following, Definition, Direct Factual, and Structured Answer.
- **Offline Quantitative Solvers**: Physics formulas (`F=ma`, `V=IR`, kinetic/potential energy, temperature conversion), Chemistry nested molar mass parser + periodic table + pH, Computer Science base conversions (binary/decimal/octal/hex) & logic gates, plus an offline academic knowledge base.
- **Optional Key-Free Wikipedia Lookup (Privacy-First)**:
  - **Zero personal API keys, zero Gemini/Wolfram/paid APIs.**
  - Never uploads screenshots or images — sends only sanitized text search keywords to the public Wikimedia Wikipedia REST/Search API and attaches clickable source citations.
  - Can be completely disabled anytime via **Settings → Offline-Only Mode (Disable All Networking)**.

### 3. Preserved Scanner, Floating Overlay & Auto-Select
- Screen capture (`MediaProjection`), full-screen candidate highlighting, drag-anywhere floating control bar & answer pill, and `QuizPilot Auto-Select` AccessibilityService (rebranded smoothly while keeping package/database/service identifiers compatible for existing users).

## Honest Known Limitations

- **Unlabeled Diagrams, Charts & Maps**: Questions that depend on unlabeled geometry diagrams, graphs, or map images without readable dimensions or coordinates cannot be solved from text OCR alone; QuizPilot detects this and asks for the missing values rather than guessing.
- **Non-Elementary Calculus & Complex PDEs**: Non-elementary antiderivatives, partial differential equations, and arbitrary transcendental equations without closed-form reductions will return an honest explanation/failure rather than a fabricated result.
- **Offline-Only Mode Scope**: When `Offline-Only Mode` is enabled, niche factual, current-affairs, or open-ended trivia questions outside the built-in offline knowledge base cannot be verified externally.
- **Android OS Restrictions**: `FLAG_SECURE` windows appear black to `MediaProjection`, and single-app capture on Android 14+ restricts OCR to that window.

## Building & GitHub Actions

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Output debug APK:
```text
app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions (`.github/workflows/android-apk.yml`) runs the full unit/Robolectric test suite, builds the debug APK, and uploads the `quizpilot-debug-apk` artifact.
