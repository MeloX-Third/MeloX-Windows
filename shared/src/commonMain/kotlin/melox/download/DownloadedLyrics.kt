package melox.download

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import melox.lyrics.LyricAccompaniment
import melox.lyrics.LyricAgent
import melox.lyrics.LyricAgentAlignment
import melox.lyrics.LyricLine
import melox.lyrics.LyricSyllable
import melox.lyrics.LyricTimingKind
import melox.lyrics.LyricsDocument
import melox.music.model.MusicTrack
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pinned Android DownloadedLyrics: one codec for NetEase and provider
 * downloads, atomic writes, and an 8 MiB cap.
 */
internal object DownloadedLyrics {
    const val MAX_BYTES = 8 * 1024 * 1024

    suspend fun save(
        track: MusicTrack,
        target: File,
        load: suspend (MusicTrack) -> LyricsDocument,
    ): Boolean = try {
        val document = load(track)
        if (document.lines.isEmpty()) false else withContext(Dispatchers.IO) {
            val bytes = encode(document).put("version", 1).toString().toByteArray()
            if (bytes.size > MAX_BYTES) return@withContext false
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, "${target.name}.tmp")
            try {
                temporary.writeBytes(bytes)
                moveReplacing(temporary, target)
                true
            } catch (error: Throwable) {
                temporary.delete()
                throw error
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun read(target: File): LyricsDocument? = runCatching {
        if (target.length() !in 1L..MAX_BYTES.toLong()) return null
        decode(JSONObject(target.readText())).takeIf { it.lines.isNotEmpty() }
    }.getOrNull()

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun encode(document: LyricsDocument): JSONObject = JSONObject()
        .put("isUnsynchronized", document.isUnsynchronized)
        .put("pseudoTimingAllowed", document.pseudoTimingAllowed).put(
            "lines",
            JSONArray().apply {
                document.lines.forEach { line ->
                    put(
                        JSONObject()
                            .put("timeMs", line.timeMs)
                            .put("timingKind", line.timingKind.name)
                            .put("durationMs", line.durationMs ?: JSONObject.NULL)
                            .put("text", line.text)
                            .put("translation", line.translation ?: "")
                            .put("romanization", line.romanization ?: "")
                            .put("agentId", line.agent?.id ?: "")
                            .put("agentName", line.agent?.name ?: "")
                            .put("agentAlignment", line.agent?.alignment?.name ?: "")
                            .put(
                                "syllables",
                                JSONArray().apply {
                                    line.syllables.forEach { syllable ->
                                        put(syllableJson(syllable))
                                    }
                                },
                            )
                            .put(
                                "romanizationSyllables",
                                JSONArray().apply {
                                    line.romanizationSyllables.forEach { syllable ->
                                        put(syllableJson(syllable))
                                    }
                                },
                            )
                            .put(
                                "accompaniment",
                                JSONArray().apply {
                                    line.accompaniment.forEach { vocal ->
                                        put(
                                            JSONObject()
                                                .put("timeMs", vocal.timeMs)
                                                .put("durationMs", vocal.durationMs ?: JSONObject.NULL)
                                                .put("text", vocal.text)
                                                .put("agentId", vocal.agent?.id ?: "")
                                                .put("agentName", vocal.agent?.name ?: "")
                                                .put("agentAlignment", vocal.agent?.alignment?.name ?: "")
                                                .put("syllables", JSONArray().apply {
                                                    vocal.syllables.forEach { syllable ->
                                                        put(syllableJson(syllable))
                                                    }
                                                }),
                                        )
                                    }
                                },
                            ),
                    )
                }
            },
        )

    private fun syllableJson(syllable: LyricSyllable): JSONObject = JSONObject()
        .put("text", syllable.text)
        .put("startTimeMs", syllable.startTimeMs)
        .put("endTimeMs", syllable.endTimeMs)

    fun decode(value: JSONObject): LyricsDocument {
        val array = value.optJSONArray("lines") ?: JSONArray()
        val lines = buildList {
            for (index in 0 until array.length()) {
                val line = array.optJSONObject(index) ?: continue
                val syllablesArray = line.optJSONArray("syllables") ?: JSONArray()
                val syllables = buildList {
                    for (s in 0 until syllablesArray.length()) {
                        val item = syllablesArray.optJSONObject(s) ?: continue
                        add(
                            LyricSyllable(
                                text = item.optString("text"),
                                startTimeMs = item.optLong("startTimeMs"),
                                endTimeMs = item.optLong("endTimeMs"),
                            ),
                        )
                    }
                }
                val romanizationSyllablesArray = line.optJSONArray("romanizationSyllables") ?: JSONArray()
                val romanizationSyllables = buildList {
                    for (s in 0 until romanizationSyllablesArray.length()) {
                        val item = romanizationSyllablesArray.optJSONObject(s) ?: continue
                        add(
                            LyricSyllable(
                                text = item.optString("text"),
                                startTimeMs = item.optLong("startTimeMs"),
                                endTimeMs = item.optLong("endTimeMs"),
                            ),
                        )
                    }
                }
                fun decodeAgent(objectValue: JSONObject): LyricAgent? {
                    val id = objectValue.optString("agentId")
                    if (id.isBlank()) return null
                    val alignment = runCatching { LyricAgentAlignment.valueOf(objectValue.optString("agentAlignment")) }
                        .getOrDefault(LyricAgentAlignment.Normal)
                    return LyricAgent(id, objectValue.optString("agentName").ifBlank { id }, alignment)
                }
                val accompanimentArray = line.optJSONArray("accompaniment") ?: JSONArray()
                val accompaniment = buildList {
                    for (a in 0 until accompanimentArray.length()) {
                        val vocal = accompanimentArray.optJSONObject(a) ?: continue
                        val vocalSyllablesArray = vocal.optJSONArray("syllables") ?: JSONArray()
                        val vocalSyllables = buildList {
                            for (s in 0 until vocalSyllablesArray.length()) {
                                val item = vocalSyllablesArray.optJSONObject(s) ?: continue
                                add(LyricSyllable(item.optString("text"), item.optLong("startTimeMs"), item.optLong("endTimeMs")))
                            }
                        }
                        add(
                            LyricAccompaniment(
                                vocal.optLong("timeMs"),
                                vocal.optLong("durationMs", -1L).takeIf { it >= 0L },
                                vocal.optString("text"),
                                vocalSyllables,
                                agent = decodeAgent(vocal),
                            ),
                        )
                    }
                }
                add(
                    LyricLine(
                        timeMs = line.optLong("timeMs"),
                        timingKind = LyricTimingKind.entries.firstOrNull {
                            it.name == line.optString("timingKind")
                        } ?: LyricTimingKind.Precise,
                        durationMs = line.optLong("durationMs", -1L).takeIf { it >= 0L },
                        text = line.optString("text"),
                        syllables = syllables,
                        translation = line.optString("translation").takeIf(String::isNotBlank),
                        romanization = line.optString("romanization").takeIf(String::isNotBlank),
                        romanizationSyllables = romanizationSyllables,
                        agent = decodeAgent(line),
                        accompaniment = accompaniment,
                    ),
                )
            }
        }
        val isUnsynchronized = value.optBoolean("isUnsynchronized", false)
        return LyricsDocument(
            lines,
            isUnsynchronized = isUnsynchronized,
            pseudoTimingAllowed = value.optBoolean("pseudoTimingAllowed", !isUnsynchronized),
        )
    }
}
