package local.tvvoice

/**
 * Streaming-first transport contract (DIP / OCP) decoupling [Voice] from backend execution mode:
 * - [VoiceBackendConfig.LanRelay] delegates audio + planning to a cross-platform LAN Docker/Python host.
 * - [VoiceBackendConfig.Standalone] executes transcription ([SpeechTranscriber]) and autonomous
 *   multi-step agent planning ([TvAgentHarness] + [LlmProvider]) directly on Android TV.
 */
internal interface VoiceSessionTransport : AutoCloseable {
    fun cancel()

    override fun close()
}
