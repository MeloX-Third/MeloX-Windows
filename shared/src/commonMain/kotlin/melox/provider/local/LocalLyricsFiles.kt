package melox.provider.local

import melox.lyrics.LyricFileParser
import melox.lyrics.LyricsDocument

/** Resolve same-directory, same-basename sidecars without modifying user files. */
internal object LocalLyricsFiles {
    private val extensions=setOf("lrc","krc","qrc","ttml","lys","lyl","txt")
    fun read(location:String):LyricsDocument? =
        LocalSidecarCandidates.read(location,extensions) { _, bytes -> LyricFileParser.parse(bytes) }
            .maxWithOrNull(compareBy<LyricsDocument> { !it.isUnsynchronized }
        .thenBy { document -> document.lines.any { it.syllables.isNotEmpty() } }
        .thenBy { document -> document.lines.count { it.syllables.isNotEmpty() } }
        .thenBy { document -> document.lines.size })
}
