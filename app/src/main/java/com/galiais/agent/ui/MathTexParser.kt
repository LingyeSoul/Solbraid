package com.galiais.agent.ui

/**
 * 原生离线 LaTeX 数学公式 AST 解析器（零 WebView 开销、纯 Kotlin 可单元测试）：
 * 支持 `\frac`/`\dfrac`/`\tfrac`、`\sqrt[n]{x}`、上下标 `x^{a}_{b}`、大型算子 `\sum`/`\int`/`\prod`/`\lim`、
 * `\left...\right` 自动伸缩定界符、`\begin{pmatrix|bmatrix|vmatrix|cases|aligned}...\end{...}` 矩阵与多行环境、
 * `\hat`/`\vec`/`\bar`/`\overline`/`\underline`/`\tilde`/`\dot` 装饰符、`\mathbb`/`\mathbf`/`\text`/`\mathrm` 以及完整希腊字母与数学符号表。
 */
internal sealed interface MathNode {
    data class Row(val items: List<MathNode>) : MathNode
    data class TextAtom(
        val text: String,
        val italic: Boolean = false,
        val bold: Boolean = false,
        val isOperator: Boolean = false,
    ) : MathNode
    data class Fraction(val numerator: MathNode, val denominator: MathNode) : MathNode
    data class Sqrt(val radicand: MathNode, val index: MathNode? = null) : MathNode
    data class Script(val base: MathNode, val sup: MathNode? = null, val sub: MathNode? = null) : MathNode
    data class BigOp(val symbol: String, val upper: MathNode? = null, val lower: MathNode? = null) : MathNode
    data class Accent(val base: MathNode, val kind: AccentKind) : MathNode
    data class Delimited(val left: String, val right: String, val body: MathNode) : MathNode
    data class Matrix(val leftDelim: String, val rightDelim: String, val rows: List<List<MathNode>>) : MathNode
    data class Boxed(val body: MathNode) : MathNode
    data class Stacked(val base: MathNode, val over: MathNode? = null, val under: MathNode? = null) : MathNode
    data class Space(val widthEm: Float) : MathNode
}

internal enum class AccentKind { HAT, BAR, OVERLINE, UNDERLINE, VEC, TILDE, DOT, DDOT, CANCEL }

internal object MathTexParser {
    private const val MAX_LEN = 4096
    private const val MAX_DEPTH = 14

    private const val MAX_NODES = 512
    private class BudgetExceeded : RuntimeException()

    fun isSafe(root: MathNode): Boolean {
        val pending = ArrayDeque<Pair<MathNode, Int>>()
        var count = 0
        pending.add(root to 1)
        while (pending.isNotEmpty()) {
            val (node, depth) = pending.removeLast()
            if (++count > MAX_NODES || depth > MAX_DEPTH) return false
            fun add(child: MathNode?) {
                if (child != null) pending.add(child to depth + 1)
            }
            when (node) {
                is MathNode.Row -> {
                    if (node.items.size > MAX_NODES - count - pending.size) return false
                    node.items.forEach(::add)
                }
                is MathNode.Matrix -> {
                    if (node.rows.size > MAX_NODES) return false
                    for (row in node.rows) {
                        if (row.size > MAX_NODES / node.rows.size) return false // UI pads every row to the widest cell count.
                        if (row.size > MAX_NODES - count - pending.size) return false
                        row.forEach(::add)
                    }
                }
                is MathNode.Fraction -> { add(node.numerator); add(node.denominator) }
                is MathNode.Sqrt -> { add(node.radicand); add(node.index) }
                is MathNode.Script -> { add(node.base); add(node.sup); add(node.sub) }
                is MathNode.BigOp -> { add(node.upper); add(node.lower) }
                is MathNode.Stacked -> { add(node.base); add(node.over); add(node.under) }
                is MathNode.Delimited -> add(node.body)
                is MathNode.Accent -> add(node.base)
                is MathNode.Boxed -> add(node.body)
                is MathNode.TextAtom, is MathNode.Space -> Unit
            }
        }
        return true
    }

    private val SYMBOL_MAP = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ϵ",
        "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ", "vartheta" to "ϑ",
        "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν",
        "xi" to "ξ", "pi" to "π", "varpi" to "ϖ", "rho" to "ρ", "varrho" to "ϱ",
        "sigma" to "σ", "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ", "phi" to "ϕ",
        "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ",
        "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "hbar" to "ℏ", "ell" to "ℓ",
        "Re" to "ℜ", "Im" to "ℑ", "aleph" to "ℵ", "emptyset" to "∅", "varnothing" to "∅",
        "pm" to "±", "mp" to "∓", "times" to "×", "div" to "÷", "cdot" to "·", "ast" to "∗",
        "star" to "⋆", "circ" to "∘", "bullet" to "•", "oplus" to "⊕", "otimes" to "⊗",
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "neq" to "≠", "ne" to "≠",
        "approx" to "≈", "equiv" to "≡", "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝",
        "ll" to "≪", "gg" to "≫", "in" to "∈", "notin" to "∉", "ni" to "∋",
        "subset" to "⊂", "subseteq" to "⊆", "supset" to "⊃", "supseteq" to "⊇",
        "cup" to "∪", "cap" to "∩", "setminus" to "∖", "forall" to "∀", "exists" to "∃",
        "neg" to "¬", "lnot" to "¬", "land" to "∧", "wedge" to "∧", "lor" to "∨", "vee" to "∨",
        "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔",
        "Rightarrow" to "⇒", "Leftarrow" to "⇐", "Leftrightarrow" to "⇔", "iff" to "⟺",
        "implies" to "⟹", "mapsto" to "↦", "uparrow" to "↑", "downarrow" to "↓",
        "ldots" to "…", "dots" to "…", "cdots" to "⋯", "vdots" to "⋮", "ddots" to "⋱",
        "angle" to "∠", "perp" to "⊥", "parallel" to "∥", "triangle" to "△", "degree" to "°",
        "because" to "∵", "therefore" to "∴", "mid" to "∣", "prime" to "′",
    )

    private val BIG_OPS = mapOf(
        "sum" to "∑", "prod" to "∏", "coprod" to "∐",
        "int" to "∫", "iint" to "∬", "iiint" to "∭", "oint" to "∮",
        "bigcup" to "⋃", "bigcap" to "⋂", "bigoplus" to "⨁", "bigotimes" to "⨂",
        "lim" to "lim", "limsup" to "lim sup", "liminf" to "lim inf",
        "max" to "max", "min" to "min", "sup" to "sup", "inf" to "inf", "argmax" to "arg max", "argmin" to "arg min",
    )

    private val UPRIGHT_FUNCS = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "log", "ln", "lg", "exp", "det", "dim", "ker",
        "gcd", "deg", "hom", "Pr", "mod", "bmod", "pmod", "Var", "Cov", "rank", "tr",
    )

    private val BLACKBOARD_MAP = mapOf(
        'R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ", 'C' to "ℂ",
        'P' to "ℙ", 'E' to "𝔼", 'F' to "𝔽", 'H' to "ℍ", 'K' to "𝕂",
    )

    fun parse(rawTex: String): MathNode {
        val clean = rawTex.trim()
            .removePrefix("$$").removeSuffix("$$")
            .removePrefix("\\[").removeSuffix("\\]")
            .trim()
            .take(MAX_LEN)
        if (clean.isEmpty()) return MathNode.TextAtom("")
        return try {
            Cursor(clean).parseSequence(emptySet(), 1).takeIf(::isSafe) ?: MathNode.TextAtom(clean)
        } catch (_: BudgetExceeded) {
            MathNode.TextAtom(clean)
        }
    }

    private class Cursor(private val s: String) {
        private var remaining = MAX_NODES
        private fun reserve(depth: Int, nodes: Int = 0) {
            remaining -= nodes
            if (depth > MAX_DEPTH || remaining < 0) throw BudgetExceeded()
        }
        var pos = 0

        fun eof(): Boolean = pos >= s.length
        fun peek(): Char = s[pos]

        fun skipSpaces() {
            while (!eof() && s[pos].isWhitespace()) pos++
        }

        fun peekCommandName(): String? {
            if (eof() || s[pos] != '\\') return null
            var i = pos + 1
            if (i >= s.length) return null
            if (!s[i].isLetter()) return s[i].toString()
            while (i < s.length && s[i].isLetter()) i++
            return s.substring(pos + 1, i)
        }

        fun readCommandName(): String {
            pos++ // skip '\'
            if (eof()) return ""
            if (!s[pos].isLetter()) return s[pos++].toString()
            val start = pos
            while (!eof() && s[pos].isLetter()) pos++
            return s.substring(start, pos)
        }

        fun readBraceText(): String {
            skipSpaces()
            if (eof()) return ""
            if (s[pos] != '{') return s[pos++].toString()
            pos++ // '{'
            var depth = 1
            val start = pos
            while (!eof() && depth > 0) {
                when (s[pos]) {
                    '\\' -> pos = (pos + 2).coerceAtMost(s.length)
                    '{' -> { depth++; pos++ }
                    '}' -> { depth--; if (depth > 0) pos++ }
                    else -> pos++
                }
            }
            val end = pos
            if (!eof() && s[pos] == '}') pos++
            return s.substring(start, end)
        }

        fun parseGroupOrAtom(depth: Int): MathNode {
            skipSpaces()
            reserve(depth)
            if (eof()) return MathNode.TextAtom("")
            if (s[pos] == '{') {
                pos++
                val inner = parseSequence(stopTokens = setOf("}"), depth = depth + 1)
                if (!eof() && s[pos] == '}') pos++
                return inner
            }
            return parseSingleAtom(depth + 1)
        }

        fun parseOptionalBracket(depth: Int): MathNode? {
            reserve(depth)
            skipSpaces()
            if (eof() || s[pos] != '[') return null
            pos++
            val inner = parseSequence(stopTokens = setOf("]"), depth = depth + 1)
            if (!eof() && s[pos] == ']') pos++
            return inner
        }

        fun parseSequence(stopTokens: Set<String>, depth: Int): MathNode {
            reserve(depth, 1)
            val items = ArrayList<MathNode>()
            while (!eof()) {
                skipSpaces()
                if (eof()) break
                val ch = s[pos]
                if (ch.toString() in stopTokens) break
                if (ch == '\\') {
                    val nextCmd = peekCommandName()
                    if (nextCmd != null && ("\\$nextCmd" in stopTokens || (nextCmd == "end" && "\\end" in stopTokens))) break
                    if (nextCmd == "right" && "\\right" in stopTokens) break
                    if (nextCmd == "\\" && "\\\\" in stopTokens) break
                }
                val base = parseSingleAtom(depth)
                var sup: MathNode? = null
                var sub: MathNode? = null
                while (true) {
                    skipSpaces()
                    if (eof()) break
                    when {
                        s[pos] == '^' && sup == null -> {
                            pos++
                            sup = parseGroupOrAtom(depth + 1)
                        }
                        s[pos] == '_' && sub == null -> {
                            pos++
                            sub = parseGroupOrAtom(depth + 1)
                        }
                        s[pos] == '\'' -> {
                            reserve(depth, 2)
                            var primes = 0
                            do {
                                pos++
                                primes++
                                skipSpaces()
                            } while (!eof() && s[pos] == '\'')
                            val prime = MathNode.TextAtom("′".repeat(primes))
                            sup = if (sup == null) prime else MathNode.Row(listOf(sup, prime))
                        }
                        else -> break
                    }
                }
                if (sup != null || sub != null) reserve(depth, 1)
                if (base is MathNode.BigOp && (sup != null || sub != null)) {
                    items.add(base.copy(upper = sup ?: base.upper, lower = sub ?: base.lower))
                } else if (sup != null || sub != null) {
                    items.add(MathNode.Script(base, sup, sub))
                } else {
                    items.add(base)
                }
            }
            return when (items.size) {
                0 -> MathNode.TextAtom("")
                1 -> items[0]
                else -> MathNode.Row(items)
            }
        }

        private fun readDelimiterToken(): String {
            skipSpaces()
            if (eof()) return ""
            if (s[pos] == '\\') {
                return when (val cmd = readCommandName()) {
                    "{", "lbrace" -> "{"
                    "}", "rbrace" -> "}"
                    "|", "Vert" -> "‖"
                    "langle" -> "⟨"
                    "rangle" -> "⟩"
                    "lfloor" -> "⌊"
                    "rfloor" -> "⌋"
                    "lceil" -> "⌈"
                    "rceil" -> "⌉"
                    else -> SYMBOL_MAP[cmd] ?: ""
                }
            }
            val c = s[pos++]
            return if (c == '.') "" else c.toString()
        }

        private fun parseSingleAtom(depth: Int): MathNode {
            reserve(depth, 2) // Includes secondary nodes for binom and negation.
            skipSpaces()
            if (eof()) return MathNode.TextAtom("")
            val ch = s[pos]
            if (ch == '{') {
                pos++
                val inner = parseSequence(setOf("}"), depth + 1)
                if (!eof() && s[pos] == '}') pos++
                return inner
            }
            if (ch == '\\') {
                val cmd = readCommandName()
                return when (cmd) {
                    "frac", "dfrac", "tfrac", "cfrac" -> {
                        val num = parseGroupOrAtom(depth + 1)
                        val den = parseGroupOrAtom(depth + 1)
                        MathNode.Fraction(num, den)
                    }
                    "binom", "dbinom", "tbinom" -> {
                        val num = parseGroupOrAtom(depth + 1)
                        val den = parseGroupOrAtom(depth + 1)
                        MathNode.Delimited("(", ")", MathNode.Matrix("", "", listOf(listOf(num), listOf(den))))
                    }
                    "sqrt" -> {
                        val idx = parseOptionalBracket(depth + 1)
                        val rad = parseGroupOrAtom(depth + 1)
                        MathNode.Sqrt(rad, idx)
                    }
                    "left" -> {
                        val leftDelim = readDelimiterToken()
                        val body = parseSequence(setOf("\\right", "}"), depth + 1)
                        var rightDelim = ""
                        if (peekCommandName() == "right") {
                            readCommandName()
                            rightDelim = readDelimiterToken()
                        }
                        MathNode.Delimited(leftDelim, rightDelim, body)
                    }
                    "begin" -> parseEnvironment(readBraceText().trim(), depth + 1)
                    "hat", "widehat" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.HAT)
                    "bar" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.BAR)
                    "overline" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.OVERLINE)
                    "underline" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.UNDERLINE)
                    "vec", "overrightarrow" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.VEC)
                    "tilde", "widetilde" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.TILDE)
                    "dot" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.DOT)
                    "ddot" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.DDOT)
                    "cancel", "bcancel", "xcancel" -> MathNode.Accent(parseGroupOrAtom(depth + 1), AccentKind.CANCEL)
                    "boxed" -> MathNode.Boxed(parseGroupOrAtom(depth + 1))
                    "overset", "stackrel" -> {
                        val over = parseGroupOrAtom(depth + 1)
                        val base = parseGroupOrAtom(depth + 1)
                        MathNode.Stacked(base = base, over = over)
                    }
                    "underset" -> {
                        val under = parseGroupOrAtom(depth + 1)
                        val base = parseGroupOrAtom(depth + 1)
                        MathNode.Stacked(base = base, under = under)
                    }
                    "substack" -> parseSubstack(depth + 1)
                    "not" -> parseNegatedRelation(depth + 1)
                    "text", "textrm", "mathrm", "operatorname", "mbox" ->
                        MathNode.TextAtom(readBraceText(), italic = false)
                    "mathbf", "boldsymbol", "bm" ->
                        MathNode.TextAtom(readBraceText(), italic = false, bold = true)
                    "mathbb" -> {
                        val raw = readBraceText()
                        val mapped = buildString { raw.forEach { append(BLACKBOARD_MAP[it] ?: it) } }
                        MathNode.TextAtom(mapped, italic = false, bold = true)
                    }
                    "mathcal", "mathit", "mathscr" -> MathNode.TextAtom(readBraceText(), italic = true)
                    "mathfrak" -> MathNode.TextAtom(readBraceText(), italic = false, bold = true)
                    "limits", "nolimits", "displaystyle", "textstyle", "scriptstyle", "big", "Big", "bigg", "Bigg" ->
                        MathNode.Space(0f)
                    ",", ":" -> MathNode.Space(0.22f)
                    ";" -> MathNode.Space(0.32f)
                    "quad" -> MathNode.Space(0.9f)
                    "qquad" -> MathNode.Space(1.6f)
                    "!" -> MathNode.Space(0f)
                    " ", "{" , "}", "%", "$", "&", "#", "_" -> MathNode.TextAtom(cmd)
                    "\\" -> MathNode.Space(0.4f)
                    else -> when {
                        cmd in BIG_OPS -> MathNode.BigOp(BIG_OPS[cmd]!!)
                        cmd in UPRIGHT_FUNCS -> MathNode.TextAtom(cmd, italic = false, isOperator = true)
                        cmd in SYMBOL_MAP -> MathNode.TextAtom(SYMBOL_MAP[cmd]!!, isOperator = cmd in setOf("pm", "mp", "times", "div", "cdot", "le", "leq", "ge", "geq", "neq", "ne", "approx", "equiv", "in", "notin", "to", "rightarrow", "Rightarrow", "Leftrightarrow"))
                        else -> MathNode.TextAtom(cmd, italic = false)
                    }
                }
            }
            pos++
            return when {
                ch.isLetter() -> MathNode.TextAtom(ch.toString(), italic = true)
                ch.isDigit() -> {
                    val sb = StringBuilder().append(ch)
                    while (!eof() && (s[pos].isDigit() || (s[pos] == '.' && pos + 1 < s.length && s[pos + 1].isDigit()))) {
                        sb.append(s[pos++])
                    }
                    MathNode.TextAtom(sb.toString(), italic = false)
                }
                ch in "+-=<>," -> MathNode.TextAtom(if (ch == '-') "−" else ch.toString(), isOperator = ch != ',')
                else -> MathNode.TextAtom(ch.toString(), italic = false)
            }
        }

        private fun parseSubstack(depth: Int): MathNode {
            reserve(depth)
            skipSpaces()
            if (eof() || s[pos] != '{') return parseGroupOrAtom(depth)
            pos++ // '{'
            val rows = ArrayList<List<MathNode>>()
            while (!eof()) {
                val rowNode = parseSequence(setOf("\\\\", "}"), depth + 1)
                rows.add(listOf(rowNode))
                skipSpaces()
                if (eof()) break
                when {
                    peekCommandName() == "\\" -> readCommandName()
                    s[pos] == '}' -> { pos++; break }
                    else -> break
                }
            }
            return MathNode.Matrix("", "", rows)
        }

        private fun parseNegatedRelation(depth: Int): MathNode {
            reserve(depth)
            skipSpaces()
            if (eof()) return MathNode.TextAtom("¬", isOperator = true)
            if (s[pos] == '=') {
                pos++
                return MathNode.TextAtom("≠", isOperator = true)
            }
            if (s[pos] == '<') {
                pos++
                return MathNode.TextAtom("≮", isOperator = true)
            }
            if (s[pos] == '>') {
                pos++
                return MathNode.TextAtom("≯", isOperator = true)
            }
            if (s[pos] == '\\') {
                val nextCmd = peekCommandName()
                val negated = when (nextCmd) {
                    "in" -> "∉"
                    "equiv" -> "≢"
                    "subset" -> "⊄"
                    "subseteq" -> "⊈"
                    "supset" -> "⊅"
                    "supseteq" -> "⊉"
                    "approx" -> "≉"
                    "sim" -> "≁"
                    "cong" -> "≇"
                    "mid" -> "∤"
                    "parallel" -> "∦"
                    "le", "leq" -> "≰"
                    "ge", "geq" -> "≱"
                    else -> null
                }
                if (negated != null) {
                    readCommandName()
                    return MathNode.TextAtom(negated, isOperator = true)
                }
            }
            return MathNode.Row(listOf(MathNode.TextAtom("¬", isOperator = true), parseSingleAtom(depth + 1)))
        }

        private fun parseEnvironment(envName: String, depth: Int): MathNode {
            reserve(depth)
            if (envName == "array") {
                // Skip optional column alignment spec like {ccc}
                skipSpaces()
                if (!eof() && s[pos] == '{') readBraceText()
            }
            val (leftD, rightD) = when (envName) {
                "pmatrix" -> "(" to ")"
                "bmatrix" -> "[" to "]"
                "Bmatrix" -> "{" to "}"
                "vmatrix" -> "|" to "|"
                "Vmatrix" -> "‖" to "‖"
                "cases", "dcases" -> "{" to ""
                else -> "" to ""
            }
            val rows = ArrayList<List<MathNode>>()
            var currentRow = ArrayList<MathNode>()
            while (!eof()) {
                val cell = parseSequence(setOf("&", "\\\\", "\\end"), depth + 1)
                currentRow.add(cell)
                skipSpaces()
                if (eof()) break
                when {
                    s[pos] == '&' -> pos++
                    peekCommandName() == "\\" -> {
                        readCommandName()
                        rows.add(currentRow)
                        currentRow = ArrayList()
                    }
                    peekCommandName() == "end" -> {
                        readCommandName()
                        readBraceText()
                        break
                    }
                    else -> break
                }
            }
            val isSingleEmptyText = currentRow.size == 1 && (currentRow[0] as? MathNode.TextAtom)?.let { it.text.isEmpty() } == true
            if (currentRow.isNotEmpty() && !isSingleEmptyText) {
                rows.add(currentRow)
            }
            return MathNode.Matrix(leftD, rightD, rows)
        }
    }
}
