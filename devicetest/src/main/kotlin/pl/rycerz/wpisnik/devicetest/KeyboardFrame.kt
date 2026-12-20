package pl.rycerz.wpisnik.devicetest

private val inputMethod = Regex("""\b(?:type=ime|mType=ITYPE_IME)\b""")
private val visible = Regex("""\b(?:visible|mVisible)=true\b""")
private val frame = Regex("""\b(?:frame|mFrame)=\[\d+,(\d+)\]\[\d+,(\d+)\]""")

/** The visible input method frame includes suggestions. Its accessibility window
 * can extend above the keyboard and cover the entire app with a transparent view. */
internal fun keyboardTop(dump: String, height: Int, firstKey: Int): Int? {
    val tops = dump.lineSequence().filter { inputMethod.containsMatchIn(it) && visible.containsMatchIn(it) }
        .mapNotNull { frame.find(it)?.groupValues }
        .filter { it[2].toIntOrNull() == height }
        .mapNotNull { it[1].toIntOrNull() }
        .distinct()
    return tops.singleOrNull()?.takeIf { it in 1..firstKey && firstKey < height }
}
