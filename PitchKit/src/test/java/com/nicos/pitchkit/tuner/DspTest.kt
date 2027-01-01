package com.nicos.pitchkit.tuner

import com.nicos.pitchkit.tuner.models.InstrumentProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Plain JVM tests for the DSP pipeline: no device, no microphone.
 * Run with: ./gradlew :PitchKit:testDebugUnitTest
 */
class DspTest {

    private val sr = 44100

    /** Pure sine wave, like one clean string. */
    private fun sine(freq: Double, n: Int = 8192, amp: Float = 0.5f) =
        FloatArray(n) { (amp * sin(2 * PI * freq * it / sr)).toFloat() }

    /** Chroma vector with the given pitch classes at full strength (0 = C … 11 = B). */
    private fun chroma(vararg pcs: Int) = DoubleArray(12).apply { pcs.forEach { this[it] = 1.0 } }

    /** Empty spectrum: no bass note found, so no bass bonus affects the chord scores. */
    private val noSpectrum = DoubleArray(4096)

    // ---------- YIN ----------

    @Test
    fun yin_detectsLowE_within1Hz() {
        val yin = YinPitchDetector(sampleRate = sr, minFreq = 60.0, maxFreq = 1500.0)
        assertEquals(82.41f, yin.detect(sine(82.41)), 1f)      // E2
    }

    @Test
    fun yin_detectsA4_within1Hz() {
        val yin = YinPitchDetector(sampleRate = sr, minFreq = 60.0, maxFreq = 1500.0)
        assertEquals(440f, yin.detect(sine(440.0)), 1f)
    }

    @Test
    fun yin_silence_returnsMinusOne() {
        val yin = YinPitchDetector(sampleRate = sr, minFreq = 60.0, maxFreq = 1500.0)
        assertEquals(-1f, yin.detect(FloatArray(8192)), 0f)    // no NaN, no fake pitch
    }

    // ---------- NoteMapper ----------

    @Test
    fun noteMapper_a440_isA_inTune() {
        val n = NoteMapper.frequencyToNote(440f)!!
        assertEquals("A", n.name)
        assertEquals("A4", n.nameWithOctave)
        assertEquals(0.0, n.cents, 0.5)
    }

    @Test
    fun noteMapper_slightlySharp_givesPositiveCents() {
        val n = NoteMapper.frequencyToNote(442f)!!              // ~+7.85 cents
        assertEquals("A", n.name)
        assertEquals(7.85, n.cents, 0.5)
    }

    @Test
    fun noteMapper_useFlats_givesBb() {
        assertEquals("Bb", NoteMapper.frequencyToNote(466.16f, useFlats = true)!!.name)
        assertEquals("A#", NoteMapper.frequencyToNote(466.16f)!!.name)   // default = sharps
    }

    @Test
    fun noteMapper_zeroOrNegative_isNull() {
        assertNull(NoteMapper.frequencyToNote(0f))
        assertNull(NoteMapper.frequencyToNote(-1f))             // YIN's "no pitch"
    }

    // ---------- HighPassFilter ----------

    @Test
    fun highPass_removesDcOffset() {
        val hp = HighPassFilter(cutoffHz = 35.0, sampleRate = sr)
        val out = hp.process(FloatArray(8192) { 0.5f })         // constant = pure DC
        assertEquals(0f, out.last(), 0.001f)                     // decays to zero
    }

    @Test
    fun highPass_keepsLowE() {                                   // bug #1 regression
        val hp = HighPassFilter(cutoffHz = 35.0, sampleRate = sr)
        val tail = hp.process(sine(82.41)).takeLast(4096)        // skip the start-up part
        val peak = tail.maxOf { abs(it) }
        assertTrue("E2 weakened to $peak", peak > 0.4f)          // input 0.5 → expect ~0.46
    }

    @Test
    fun highPass_twoBuffers_equalsOneLongBuffer() {              // state kept across buffers
        val s = sine(110.0, n = 16384)
        val whole = HighPassFilter(35.0, sr).process(s)
        val hp = HighPassFilter(35.0, sr)
        val split = hp.process(s.copyOfRange(0, 8192)) + hp.process(s.copyOfRange(8192, 16384))
        assertArrayEquals(whole, split, 0f)                      // identical = no click at the edge
    }

    // ---------- ChordDetector ----------

    @Test
    fun chord_cMajor_isC() {
        val det = ChordDetector(sr, InstrumentProfile.Guitar)
        repeat(3) { det.detect(noSpectrum, chroma(0, 4, 7)) }   // fill the 3-frame average
        assertEquals("C", det.detect(noSpectrum, chroma(0, 4, 7))?.name)
    }

    @Test
    fun chord_aMinor_isAm() {
        val det = ChordDetector(sr, InstrumentProfile.Guitar)
        repeat(3) { det.detect(noSpectrum, chroma(9, 0, 4)) }   // A C E
        assertEquals("Am", det.detect(noSpectrum, chroma(9, 0, 4))?.name)
    }

    @Test
    fun chord_useFlats_givesBbName() {
        val det = ChordDetector(sr, InstrumentProfile.Guitar.copy(useFlats = true))
        repeat(3) { det.detect(noSpectrum, chroma(10, 2, 5)) }  // Bb D F
        assertEquals("Bb", det.detect(noSpectrum, chroma(10, 2, 5))?.name)
    }

    @Test
    fun chord_afterNewStrum_switchesCToEm() {                    // S1 + S2 regression
        val det = ChordDetector(sr, InstrumentProfile.Guitar)
        repeat(4) { det.detect(noSpectrum, chroma(0, 4, 7)) }   // C is showing
        det.onNewStrum()                                         // player strums Em
        assertEquals("Em", det.detect(noSpectrum, chroma(4, 7, 11))?.name)   // first frame already Em
    }

    @Test
    fun chord_withoutStrum_stillSwitchesWithinFewFrames() {      // S1: must never get stuck
        val det = ChordDetector(sr, InstrumentProfile.Guitar)
        repeat(4) { det.detect(noSpectrum, chroma(0, 4, 7)) }   // C
        val names = (1..4).map { det.detect(noSpectrum, chroma(4, 7, 11))?.name }
        assertEquals("Em", names.last())
    }

    @Test
    fun chord_silenceChroma_isNull() {
        val det = ChordDetector(sr, InstrumentProfile.Guitar)
        assertNull(det.detect(noSpectrum, DoubleArray(12)))
    }

    // ---------- TunerEngine.smooth ----------

    private val a = TuningResult.Note("A", 0.0, 110f, octave = 2, nameWithOctave = "A2")
    private val e = TuningResult.Note("E", 0.0, 82.4f, octave = 2, nameWithOctave = "E2")

    @Test
    fun smooth_oneFrame_isNotEnough() {                          // bug #2 regression
        val engine = TunerEngine()                               // does NOT open the mic
        assertEquals(TuningResult.Silence, engine.smooth(a))   // 1 of 4 → still Silence
        assertEquals(a, engine.smooth(a))                             // 2 of 4 → A
    }

    @Test
    fun smooth_needsTwoFramesToSwitch() {
        val engine = TunerEngine()
        engine.smooth(a); engine.smooth(a)
        assertEquals("A", (engine.smooth(e) as TuningResult.Note).name)  // 1× E → keep A
        assertEquals("E", (engine.smooth(e) as TuningResult.Note).name)  // 2× E → switch
    }

    @Test
    fun smooth_singleGlitch_isIgnored() {
        val engine = TunerEngine()
        engine.smooth(a); engine.smooth(a)
        engine.smooth(e)                                         // one-frame flicker
        assertEquals("A", (engine.smooth(a) as TuningResult.Note).name)
    }

    @Test
    fun noteMapper_lowE_isE2() {
        val n = NoteMapper.frequencyToNote(82.41f)!!
        assertEquals("E", n.name)
        assertEquals(2, n.octave)
        assertEquals("E2", n.nameWithOctave)
    }

    @Test
    fun noteMapper_highE_isE4() {                            // same name, different octave
        val n = NoteMapper.frequencyToNote(329.63f)!!
        assertEquals("E", n.name)
        assertEquals(4, n.octave)
    }

    @Test
    fun noteMapper_useFlats_keepsOctave() {
        assertEquals("Bb4", NoteMapper.frequencyToNote(466.16f, useFlats = true)!!.nameWithOctave)
    }

    @Test
    fun smooth_singleOctaveJump_isIgnored() {                // octave is part of the debounce key
        val engine = TunerEngine()
        val e3 = TuningResult.Note("E", 0.0, 164.8f, octave = 3, nameWithOctave = "E3")
        engine.smooth(e); engine.smooth(e)                   // E2 is showing
        engine.smooth(e3)                                    // one-frame octave glitch
        assertEquals("E2", (engine.smooth(e) as TuningResult.Note).nameWithOctave)
    }

    @Test
    fun engine_noteFor_keepsOctave() {                     // D2 regression: octave must reach the app
        val n = TunerEngine().noteFor(82.41f) as TuningResult.Note
        assertEquals("E", n.name)
        assertEquals(2, n.octave)
        assertEquals("E2", n.nameWithOctave)
    }

    @Test
    fun engine_noteFor_noPitch_isSilence() {
        assertEquals(TuningResult.Silence, TunerEngine().noteFor(-1f))   // YIN found nothing
    }

    @Test
    fun engine_noteFor_useFlats() {
        val n = TunerEngine(InstrumentProfile.Guitar.copy(useFlats = true)).noteFor(466.16f) as TuningResult.Note
        assertEquals("Bb4", n.nameWithOctave)
    }

    @Test
    fun smooth_sameNameOtherOctave_updatesImmediately() {    // debounce key = name only
        val engine = TunerEngine()
        val e4 = TuningResult.Note("E", 0.0, 329.6f, octave = 4, nameWithOctave = "E4")
        engine.smooth(e); engine.smooth(e)                   // E2 is showing
        val shown = engine.smooth(e4) as TuningResult.Note   // same name "E", other octave
        assertEquals("E4", shown.nameWithOctave)             // updated right away, no 2-frame wait
    }
}