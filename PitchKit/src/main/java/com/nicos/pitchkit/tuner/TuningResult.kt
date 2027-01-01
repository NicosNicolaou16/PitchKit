package com.nicos.pitchkit.tuner

/**
 * The public result of pitch/chord detection.
 */
public sealed class TuningResult {
    /**
     * A single detected note.
     * @param name           note name without octave, e.g. "E" or "A#".
     * @param cents          deviation from perfect pitch (-50..+50); 0 = in tune.
     * @param freq           detected frequency in Hz.
     * @param octave         scientific-pitch octave: 2 for the low E string (E2), 4 for A440 (A4).
     * @param nameWithOctave name + octave, e.g. "E2". Use it to tell E2 from E4.
     */
    public data class Note(
        val name: String,
        val cents: Double,
        val freq: Float,
        val octave: Int = 0,                  // default → existing code that builds Note keeps compiling
        val nameWithOctave: String = name,    // default → falls back to the plain name
    ) : TuningResult()

    /**
     * A detected chord, e.g. "Am" or "Cmaj7".
     * @param name the chord name.
     */
    public data class Chord(val name: String) : TuningResult()

    /** No sound / below the detection threshold. */
    public data object Silence : TuningResult()
}