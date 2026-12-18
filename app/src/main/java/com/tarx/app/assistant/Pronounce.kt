package com.tarx.app.assistant

/** The name is written "Tarx" but said "tars". Text-to-speech engines would read the x as "ks", so spoken text goes through here. */
object Pronounce {
    private val NAME = Regex("\\bTarx\\b", RegexOption.IGNORE_CASE)
    fun forSpeech(text: String): String = NAME.replace(text, "Tars")
}
