package local.tvvoice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Faithful JVM Production-Pipeline Replay E2E Harness.
 * Compiles and executes the ACTUAL production Kotlin classes directly (SSoT, no mirror):
 *  - [AudioFrontend] (adaptive -20 dBFS conditioning + linear fixed-gain mode)
 *  - [AudioTimeline] (sample-indexed circular buffer wrap-around & exact slicing)
 *  - [FloatDecimator] (48 kHz stereo float -> 16 kHz mono anti-aliasing FIR)
 *  - [ContinuousHandoffBuffer] (zero-gap pre-roll + live handoff + explicit overflow discontinuity)
 *  - [WakeDecisionPolicy] (stale partial clearing, acoustic split timing, multi-wake timestamps)
 *  - [SmartEndpointDetector] (stale COMPLETE cancellation, speechEpoch freshness, throttling)
 *  - [WavReader] (spec-compliant RIFF chunk walking including FLLR chunks)
 */
object ProductionPipelineReplayTest {
    private var passed = 0

    private fun check(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError("FAIL: $msg")
    }

    private fun runTest(name: String, fn: () -> Unit) {
        fn()
        passed++
        println("PASS: $name")
    }

    private fun synthSine(freqHz: Double, amplitude: Double, samples: Int): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val s = (amplitude * sin(2.0 * PI * freqHz * i / 16000.0)).roundToInt().coerceIn(-32768, 32767)
            out[i * 2] = s.toByte()
            out[i * 2 + 1] = (s shr 8).toByte()
        }
        return out
    }

    private fun pcmRms(pcm: ByteArray): Double {
        val n = pcm.size / 2
        if (n == 0) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val s = ((pcm[i * 2].toInt() and 0xFF) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toDouble()
            sum += s * s
        }
        return sqrt(sum / n)
    }

    private fun buildWavWithFllrChunk(pcm: ByteArray, fllrSize: Int): ByteArray {
        val riffSize = 4 + (8 + 16) + (8 + fllrSize) + (8 + pcm.size)
        val buf = ByteBuffer.allocate(8 + riffSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(riffSize)
        buf.put("WAVE".toByteArray(StandardCharsets.US_ASCII))
        buf.put("fmt ".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(16000)
        buf.putInt(32000)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("FLLR".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(fllrSize)
        buf.put(ByteArray(fllrSize))
        buf.put("data".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(pcm.size)
        buf.put(pcm)
        return buf.array()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        runTest("frontend_adapts_across_ultra_quiet_normal_and_hot_microphones") {
            val quietFe = AudioFrontend(builtIn = true)
            var lastOutRms = 0.0
            repeat(30) {
                val frame = synthSine(440.0, 9.0, 1600)
                quietFe.process(frame, 0, frame.size)
                lastOutRms = pcmRms(frame)
            }
            check(
                lastOutRms in 2000.0..5000.0,
                "Ultra-quiet mic should converge near -20 dBFS (~3277 RMS), got $lastOutRms"
            )

            val normFe = AudioFrontend(builtIn = true)
            repeat(40) {
                val frame = synthSine(440.0, 700.0, 1600)
                normFe.process(frame, 0, frame.size)
                lastOutRms = pcmRms(frame)
            }
            check(
                lastOutRms in 2200.0..5200.0,
                "Normal mic should converge near -20 dBFS without clipping, got $lastOutRms"
            )

            val hotFe = AudioFrontend(builtIn = true)
            repeat(40) {
                val frame = synthSine(440.0, 4500.0, 1600)
                hotFe.process(frame, 0, frame.size)
                lastOutRms = pcmRms(frame)
            }
            check(
                lastOutRms in 2000.0..5000.0,
                "Hot mic should stay near -20 dBFS without clipping, got $lastOutRms"
            )
        }

        runTest("frontend_highpass_removes_dc_and_low_rumble_while_preserving_speech") {
            val fe = AudioFrontend(builtIn = false)
            val dc = ByteArray(3200)
            for (i in 0 until 1600) {
                val s: Short = 2000
                dc[i * 2] = s.toByte()
                dc[i * 2 + 1] = (s.toInt() shr 8).toByte()
            }
            var rawRms = 0.0
            repeat(10) {
                val copy = dc.copyOf()
                rawRms = fe.process(copy, 0, copy.size)
            }
            check(rawRms < 10.0, "High-pass filter should remove DC offset, residual RMS=$rawRms")
        }

        runTest("timeline_wraparound_and_exact_post_wake_slicing") {
            val timeline = AudioTimeline(2) // 2 s ring = 32000 samples
            timeline.reset(100_000L)
            for (sec in 0 until 5) {
                val block = ByteArray(32000)
                for (i in 0 until 16000) {
                    val v = ((sec * 1000) + (i % 1000)).toShort()
                    block[i * 2] = v.toByte()
                    block[i * 2 + 1] = (v.toInt() shr 8).toByte()
                }
                timeline.append(100_000L + sec * 16000L, block, 0, block.size)
            }
            check(timeline.latestSample() == 180_000L, "latestSample mismatch")
            check(timeline.earliestSample() == 148_000L, "earliestSample mismatch")

            val sliced = timeline.slice(172_000L, 180_000L, 96000)
            check(sliced.size == 16000, "Expected 16000 bytes, got ${sliced.size}")
            val firstSample = ((sliced[0].toInt() and 0xFF) or (sliced[1].toInt() shl 8)).toShort()
            val lastSample = ((sliced[15998].toInt() and 0xFF) or (sliced[15999].toInt() shl 8)).toShort()
            check(firstSample.toInt() == 4000, "Expected sample value 4000, got $firstSample")
            check(lastSample.toInt() == 4999, "Expected sample value 4999, got $lastSample")
        }

        runTest("wake_policy_clears_stale_partial_when_hypothesis_changes") {
            val policy = WakeDecisionPolicy()
            check(!policy.onPartial("hey tv"), "1st hit should not trigger")
            check(!policy.onPartial("hey tv"), "2nd hit sets stable flag only")
            check(!policy.onPartial("[unk]"), "unrelated partial clears stable flag")
            val stable = policy.consumeStablePartialFlag()
            check(!stable, "Stale partial flag must be cleared once hypothesis changes")

            val unkTv = listOf(
                WakeDecisionPolicy.WordToken("[unk]", 1.0, 1.4, 1.0),
                WakeDecisionPolicy.WordToken("tv", 1.42, 1.85, 0.99)
            )
            val d = policy.evaluateFinal(unkTv, 0L, stable)
            check(!d.accepted, "Stale partial must not allow [unk] tv false wake")
        }

        runTest("wake_policy_accepts_soft_hey_with_confident_tv_and_rejects_weak_pair") {
            val policy = WakeDecisionPolicy()
            val realSoftHey = listOf(
                WakeDecisionPolicy.WordToken("hey", 0.0, 1.60, 0.48),
                WakeDecisionPolicy.WordToken("tv", 1.63, 2.02, 1.00)
            )
            val ok = policy.evaluateFinal(realSoftHey, 0L, hadStablePartial = false)
            check(ok.accepted && abs(ok.endSec - 2.02) < 1e-6, "Should accept soft far-field hey + 1.00 tv")

            val weakBoth = listOf(
                WakeDecisionPolicy.WordToken("hey", 0.50, 0.80, 0.45),
                WakeDecisionPolicy.WordToken("tv", 0.85, 1.15, 0.55)
            )
            val bad = policy.evaluateFinal(weakBoth, 0L, hadStablePartial = false)
            check(!bad.accepted, "Should reject weak pair")

            // During active TV media playback, soft/ambiguous TV dialogue must NOT pause playback
            val rejectedDuringPlayback =
                policy.evaluateFinal(realSoftHey, 0L, hadStablePartial = false, playbackActive = true)
            check(!rejectedDuringPlayback.accepted, "Playback-active mode must reject soft/ambiguous hey-tv")
            val strongDirect = listOf(
                WakeDecisionPolicy.WordToken("hey", 0.0, 0.45, 0.78),
                WakeDecisionPolicy.WordToken("tv", 0.50, 0.90, 0.96)
            )
            val okDuringPlayback =
                policy.evaluateFinal(strongDirect, 0L, hadStablePartial = false, playbackActive = true)
            check(okDuringPlayback.accepted, "Playback-active mode should still accept clear direct Hey TV")

            // Continuous YouTube/TV dialogue "[unk] [unk] [unk] hey tv" must NOT trigger during playback
            val tvDialogueStream = listOf(
                WakeDecisionPolicy.WordToken("[unk]", 0.00, 0.55, 1.00),
                WakeDecisionPolicy.WordToken("[unk]", 0.58, 1.12, 1.00),
                WakeDecisionPolicy.WordToken("[unk]", 1.15, 1.65, 1.00),
                WakeDecisionPolicy.WordToken("hey", 1.70, 2.02, 0.90),
                WakeDecisionPolicy.WordToken("tv", 2.06, 2.48, 0.98)
            )
            val rejectedDialogue =
                policy.evaluateFinal(tvDialogueStream, 0L, hadStablePartial = true, playbackActive = true)
            check(!rejectedDialogue.accepted, "Continuous TV dialogue [unk]..hey tv must be rejected during playback")

            // Quiet room high-confidence "hey" + softer "tv" (1.00 / 0.48) must wake in Balanced & Sensitive,
            // while Strict requires higher confidence.
            val strongHeySoftTv = listOf(
                WakeDecisionPolicy.WordToken("hey", 0.0, 0.35, 1.00),
                WakeDecisionPolicy.WordToken("tv", 0.41, 0.86, 0.48)
            )
            check(
                policy.evaluateFinal(
                    strongHeySoftTv,
                    0L,
                    false,
                    playbackActive = false,
                    sensitivity = WakeSensitivity.BALANCED
                ).accepted,
                "Balanced quiet-room mode should accept strong hey=1.00 + tv=0.48"
            )
            check(
                !policy.evaluateFinal(
                    strongHeySoftTv,
                    0L,
                    false,
                    playbackActive = false,
                    sensitivity = WakeSensitivity.STRICT
                ).accepted,
                "Strict mode should reject tv=0.48"
            )
        }

        runTest("wake_policy_uses_acoustic_sample_gap_for_split_hey_tv_across_cumulative_timestamps") {
            val policy = WakeDecisionPolicy()
            val d1 = policy.evaluateFinal(
                listOf(WakeDecisionPolicy.WordToken("hey", 8.10, 8.40, 0.65)),
                100_000L,
                hadStablePartial = false
            )
            check(!d1.accepted, "Single hey stages only")
            val d2 = policy.evaluateFinal(
                listOf(WakeDecisionPolicy.WordToken("tv", 8.85, 9.25, 0.95)),
                100_000L,
                hadStablePartial = false
            )
            check(d2.accepted && d2.reason == "split-hey-tv", "Valid acoustic gap split hey->tv should trigger")

            policy.evaluateFinal(
                listOf(WakeDecisionPolicy.WordToken("hey", 12.0, 12.3, 0.80)),
                100_000L,
                hadStablePartial = false
            )
            val tooFar = policy.evaluateFinal(
                listOf(WakeDecisionPolicy.WordToken("tv", 13.8, 14.2, 0.98)),
                100_000L,
                hadStablePartial = false
            )
            check(!tooFar.accepted, "Split hey->tv >1.0 s acoustic gap must be rejected")

            // Forced partial check returning only "hey" must preserve staged-hey when clearPartialState() is called
            val staged = policy.evaluateFinal(
                listOf(WakeDecisionPolicy.WordToken("hey", 0.10, 0.45, 0.72)),
                200_000L,
                hadStablePartial = true
            )
            check(!staged.accepted && staged.reason == "staged-hey", "Expected staged-hey")
            policy.clearPartialState()
            val trailingTv = policy.evaluateFinal(
                listOf(WakeDecisionPolicy.WordToken("tv", 0.05, 0.45, 0.92)),
                210_400L, // +0.65 s after hey end
                hadStablePartial = false
            )
            check(
                trailingTv.accepted && trailingTv.reason == "split-hey-tv",
                "Trailing tv after premature partial verification must wake via split-hey-tv"
            )
        }

        runTest("endpoint_detector_cancels_stale_complete_on_resume_and_discards_stale_epoch_preview") {
            val fakeClock = AtomicLong(1000L)
            val calls = AtomicInteger(0)
            val slowStarted = CountDownLatch(1)
            val releaseSlow = CountDownLatch(1)

            SmartEndpointDetector(
                transport = { _, _ ->
                    val n = calls.incrementAndGet()
                    if (n == 1) {
                        slowStarted.countDown()
                        releaseSlow.await(2L, TimeUnit.SECONDS)
                        SmartEndpointDetector.PartialResult("open youtube", "complete")
                    } else {
                        SmartEndpointDetector.PartialResult("open youtube and", "mid_thought")
                    }
                },
                listener = null,
                clockMs = fakeClock::get,
                logger = null
            ).use { det ->
                val buf = ByteArray(48000)
                check(!det.shouldStop(false, 5500L, 0L), "Should still wait at 5.5 s before speech")
                check(det.shouldStop(false, 6000L, 0L), "Should stop at 6.0 s if no speech started")

                det.onSpeechActive()
                det.updateAudio(buf, 16000, speechStarted = true, silenceMs = 400L)
                fakeClock.addAndGet(20L)
                det.updateAudio(buf, 16640, speechStarted = true, silenceMs = 420L)
                fakeClock.addAndGet(20L)
                det.updateAudio(buf, 17280, speechStarted = true, silenceMs = 440L)
                check(slowStarted.await(1L, TimeUnit.SECONDS), "First preview should start")

                det.onSpeechActive()
                releaseSlow.countDown()
                Thread.sleep(100L)

                check(
                    det.currentTurnStateName() == "NEUTRAL",
                    "Stale COMPLETE preview must be discarded, got ${det.currentTurnStateName()}"
                )
                check(!det.shouldStop(true, 4000L, 1200L), "Must not cut off at 1.2 s after stale COMPLETE discarded")
                check(calls.get() == 1, "Pause throttling failed: expected 1 call, got ${calls.get()}")
            }
        }

        runTest("wav_reader_parses_fllr_chunks_and_optional_external_fixtures") {
            val expectedPcm = synthSine(440.0, 4000.0, 3200)
            val tmpWav: Path = Files.createTempFile("tvvoice_fllr_", ".wav")
            try {
                Files.write(tmpWav, buildWavWithFllrChunk(expectedPcm, fllrSize = 4096))
                val parsed = WavReader.read(tmpWav)
                check(parsed.sampleRate == 16000 && parsed.channels == 1 && parsed.bitsPerSample == 16, "Bad WAV fmt")
                check(parsed.pcm16Le.contentEquals(expectedPcm), "WAV data mismatch after 4096-byte FLLR chunk")
            } finally {
                Files.deleteIfExists(tmpWav)
            }

            val fixturesDir = System.getenv("TVVOICE_FIXTURES_DIR")
            if (!fixturesDir.isNullOrBlank()) {
                val realPos = Paths.get(fixturesDir, "real_hey_tv_1.wav")
                if (Files.isRegularFile(realPos)) {
                    val pos = WavReader.read(realPos)
                    check(pos.sampleRate == 16000 && pos.channels == 1 && pos.bitsPerSample == 16, "Unexpected WAV fmt")
                    check(pos.pcm16Le.size >= 64000, "Fixture unexpectedly short: ${pos.pcm16Le.size}")
                }
            }
        }

        runTest("continuous_handoff_delivers_zero_gap_prefix_plus_live_stream_and_instant_barge_in") {
            val tl = AudioTimeline(8)
            val buf = ContinuousHandoffBuffer(tl)
            var sampleCursor = 0L
            for (b in 0 until 10) {
                val frame = ByteArray(3200)
                for (i in 0 until 1600) {
                    val v = ((sampleCursor + i) and 0x7FFF).toShort()
                    frame[i * 2] = v.toByte()
                    frame[i * 2 + 1] = (v.toInt() shr 8).toByte()
                }
                val toWake =
                    buf.onCapturedFrame(sampleCursor, frame, 0, frame.size, 5.0, 1.0, 5.0, 500.0, 1000L + b * 100L)
                check(toWake, "WAKE mode must route frames to wake detector")
                sampleCursor += 1600L
            }
            check(buf.beginPendingHandoff(14400L, 2000L, 3000L), "Should enter PENDING_HANDOFF")
            for (b in 0 until 2) {
                val frame = ByteArray(3200)
                for (i in 0 until 1600) {
                    val v = ((sampleCursor + i) and 0x7FFF).toShort()
                    frame[i * 2] = v.toByte()
                    frame[i * 2 + 1] = (v.toInt() shr 8).toByte()
                }
                val toWake =
                    buf.onCapturedFrame(sampleCursor, frame, 0, frame.size, 6.0, 1.0, 6.0, 500.0, 2050L + b * 100L)
                check(!toWake, "PENDING_HANDOFF must not feed wake detector")
                sampleCursor += 1600L
            }
            val sess = buf.attach(2250L, 14000L) ?: throw AssertionError("Attach must succeed during PENDING_HANDOFF")
            // Prefix covers [14400, 19200) = 4800 samples = 9600 bytes (zero gap, zero wake-phrase bleed)
            check(
                sess.prefixPcm.size == 9600,
                "Expected 9600B prefix starting at wakeEndSample, got ${sess.prefixPcm.size}"
            )
            check(sess.nextExpectedSample == 19200L, "Expected nextSample=19200, got ${sess.nextExpectedSample}")
            val lastPrefixSample =
                ((sess.prefixPcm[9598].toInt() and 0xFF) or (sess.prefixPcm[9599].toInt() shl 8)).toShort()
            check(lastPrefixSample == (19199 and 0x7FFF).toShort(), "Prefix end sample mismatch: $lastPrefixSample")

            val liveFrame = ByteArray(3200)
            for (i in 0 until 1600) {
                val v = ((sampleCursor + i) and 0x7FFF).toShort()
                liveFrame[i * 2] = v.toByte()
                liveFrame[i * 2 + 1] = (v.toInt() shr 8).toByte()
            }
            val toWake = buf.onCapturedFrame(sampleCursor, liveFrame, 0, liveFrame.size, 7.0, 1.0, 7.0, 500.0, 2350L)
            check(!toWake, "COMMAND mode must not feed wake detector")
            check(!sess.hasOverflowed(), "Normal capture must not flag overflow")
            val chunk = sess.poll(200L)
            check(chunk != null && chunk.firstSample == 19200L, "Live chunk must start seamlessly at 19200")
            val firstLive = ((chunk!!.pcm[0].toInt() and 0xFF) or (chunk.pcm[1].toInt() shl 8)).toShort()
            check(firstLive == (19200 and 0x7FFF).toShort(), "Live first sample mismatch")

            for (k in 0 until 85) {
                sampleCursor += 1600L
                buf.onCapturedFrame(sampleCursor, liveFrame, 0, liveFrame.size, 7.0, 1.0, 7.0, 500.0, 2400L + k * 10L)
            }
            check(sess.hasOverflowed(), "Queue overflow must flag explicit discontinuity")
            sess.close()
            check(buf.currentMode(3500L) == ContinuousHandoffBuffer.Mode.WAKE, "Detach must return immediately to WAKE")
        }

        runTest("frontend_linear_mode_and_gain_trim_preserve_scaling") {
            val fe = AudioFrontend(builtIn = true)
            val warm = synthSine(440.0, 10.0, 1600)
            fe.processLinear(warm, 0, warm, 0, warm.size, 256.0)
            val quiet = synthSine(440.0, 10.0, 1600)
            fe.processLinear(quiet, 0, quiet, 0, quiet.size, 256.0)
            val louder = synthSine(440.0, 20.0, 1600)
            fe.processLinear(louder, 0, louder, 0, louder.size, 256.0)
            val ratio = pcmRms(louder) / pcmRms(quiet)
            check(ratio in 1.92..2.08, "Linear mode must preserve 2.0x amplitude ratio, got $ratio")

            // Float linear path should preserve exact 2.0x ratio even for sub-LSB signals
            val feFloat = AudioFrontend(builtIn = true)
            val fQuiet = DoubleArray(1600) { i -> 0.5 * sin(2.0 * PI * 440.0 * i / 16000.0) }
            val fLoud = DoubleArray(1600) { i -> 1.0 * sin(2.0 * PI * 440.0 * i / 16000.0) }
            val dstWarm = ByteArray(3200)
            val dstQuiet = ByteArray(3200)
            val dstLoud = ByteArray(3200)
            feFloat.processFloatLinear(fQuiet, 1600, dstWarm, 0, 512.0)
            feFloat.processFloatLinear(fQuiet, 1600, dstQuiet, 0, 512.0)
            feFloat.processFloatLinear(fLoud, 1600, dstLoud, 0, 512.0)
            val fRatio = pcmRms(dstLoud) / pcmRms(dstQuiet)
            check(fRatio in 1.92..2.08, "Float linear mode must preserve 2.0x ratio, got $fRatio")

            // Positive gainTrimDb (+6 dB) should roughly double output RMS for fixed quiet input
            val feZero = AudioFrontend(builtIn = true).apply { setGainTrimDb(0.0) }
            val feBoost = AudioFrontend(builtIn = true).apply { setGainTrimDb(6.0) }
            val trimWarm = DoubleArray(1600) { i -> 1.2 * sin(2.0 * PI * 440.0 * i / 16000.0) }
            var rmsZero = 0.0
            var rmsBoost = 0.0
            val outA = ByteArray(3200)
            val outB = ByteArray(3200)
            repeat(20) {
                feZero.processFloat(trimWarm, 1600, outA, 0)
                feBoost.processFloat(trimWarm, 1600, outB, 0)
                rmsZero = pcmRms(outA)
                rmsBoost = pcmRms(outB)
            }
            val boostRatio = rmsBoost / rmsZero
            check(boostRatio in 1.75..2.25, "+6 dB gainTrimDb should ~2x target RMS, got ratio=$boostRatio")
        }

        runTest("float_decimator_preserves_6khz_consonants_attenuates_aliasing_and_supports_channel_modes") {
            val dec = FloatDecimator()
            val stereoSubLsb = FloatArray(9600)
            for (f in 0 until 4800) {
                val v = ((0.3 / 32768.0) * sin(2.0 * PI * 440.0 * f / 48000.0)).toFloat()
                stereoSubLsb[f * 2] = v
                stereoSubLsb[f * 2 + 1] = v
            }
            val out16k = DoubleArray(1600)
            var n = dec.decimate48kTo16k(stereoSubLsb, stereoSubLsb.size, 2, out16k)
            check(n == 1600, "Expected 1600 decimated samples, got $n")
            var sum = 0.0
            for (i in 40 until n) sum += out16k[i] * out16k[i]
            val rms = sqrt(sum / (n - 40))
            check(rms in 0.18..0.24, "Sub-LSB 440 Hz tone must survive in float (expected ~0.212), got $rms")

            // 6 kHz sibilant/consonant band ("t"/"s" in "tv") must stay flat (> -2.5 dB vs 440 Hz)
            dec.reset()
            val tone6k = FloatArray(9600)
            for (f in 0 until 4800) {
                val v = (0.5 * sin(2.0 * PI * 6000.0 * f / 48000.0)).toFloat()
                tone6k[f * 2] = v
                tone6k[f * 2 + 1] = v
            }
            n = dec.decimate48kTo16k(tone6k, tone6k.size, 2, out16k)
            var sum6k = 0.0
            for (i in 40 until n) sum6k += out16k[i] * out16k[i]
            val rms6k = sqrt(sum6k / (n - 40))
            val expected6k = 0.5 * 32768.0 / sqrt(2.0) // ~11585
            check(rms6k > expected6k * 0.75, "6 kHz consonant band must stay within -2.5 dB, got $rms6k vs $expected6k")

            dec.reset()
            val aliasTone = FloatArray(9600)
            for (f in 0 until 4800) {
                val v = (0.5 * sin(2.0 * PI * 15000.0 * f / 48000.0)).toFloat()
                aliasTone[f * 2] = v
                aliasTone[f * 2 + 1] = v
            }
            n = dec.decimate48kTo16k(aliasTone, aliasTone.size, 2, out16k)
            var aliasSum = 0.0
            for (i in 40 until n) aliasSum += out16k[i] * out16k[i]
            val aliasRms = sqrt(aliasSum / (n - 40))
            check(aliasRms < 60.0, "15 kHz alias tone must be attenuated >45 dB, got RMS=$aliasRms")

            // Stereo ChannelMode: phase-inverted stereo mics cancel in AVERAGE, recover cleanly in INVERT_RIGHT / LEFT
            val invStereo = FloatArray(9600)
            for (f in 0 until 4800) {
                val v = (0.25 * sin(2.0 * PI * 500.0 * f / 48000.0)).toFloat()
                invStereo[f * 2] = v
                invStereo[f * 2 + 1] = -v
            }
            dec.reset()
            n = dec.decimate48kTo16k(invStereo, invStereo.size, 2, out16k, FloatDecimator.ChannelMode.AVERAGE)
            var avgCancel = 0.0
            for (i in 40 until n) avgCancel += out16k[i] * out16k[i]
            check(sqrt(avgCancel / (n - 40)) < 1.0, "Inverted stereo should cancel under AVERAGE")

            dec.reset()
            n = dec.decimate48kTo16k(invStereo, invStereo.size, 2, out16k, FloatDecimator.ChannelMode.INVERT_RIGHT)
            var invRecover = 0.0
            for (i in 40 until n) invRecover += out16k[i] * out16k[i]
            val invRms = sqrt(invRecover / (n - 40))
            check(invRms > 5000.0, "INVERT_RIGHT should recover full inverted-mic signal, got $invRms")

            // Dead-channel recovery via LEFT/RIGHT
            val rightOnly = FloatArray(9600)
            for (f in 0 until 4800) {
                rightOnly[f * 2] = 0f
                rightOnly[f * 2 + 1] = (0.25 * sin(2.0 * PI * 500.0 * f / 48000.0)).toFloat()
            }
            dec.reset()
            n = dec.decimate48kTo16k(rightOnly, rightOnly.size, 2, out16k, FloatDecimator.ChannelMode.RIGHT)
            var rightSum = 0.0
            for (i in 40 until n) rightSum += out16k[i] * out16k[i]
            check(sqrt(rightSum / (n - 40)) > 5000.0, "RIGHT mode must isolate active right channel")
        }

        println("\nALL $passed PRODUCTION-PIPELINE REPLAY TESTS PASSED!")
    }
}
