package melox.music.model

internal object TrackIsrc {
    private val pattern = Regex("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}")
    fun isValid(value: String): Boolean = pattern.matches(value)
}
