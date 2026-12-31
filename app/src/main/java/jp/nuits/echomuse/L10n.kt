package jp.nuits.echomuse

/**
 * layout36: UI language switch (Japanese default / English).
 * The runtime owns persistence and mirrors the choice here so
 * every view builder and banner writer can pick its string
 * with [t] without threading the flag through call sites.
 * Japanese behaviour is unchanged: [t] returns the Japanese
 * string verbatim while [english] is false.
 */
object L10n {
    @Volatile
    var english: Boolean = false

    fun t(ja: String, en: String): String = if (english) en else ja
}
