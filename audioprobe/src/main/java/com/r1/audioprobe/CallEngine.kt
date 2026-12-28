package com.r1.audioprobe

/**
 * One way of holding a spoken conversation, as far as the screen is concerned.
 *
 * 通話 is one screen with more than one thing behind it: a live OpenAI session
 * that answers in its own voice, and — separately — the Hermes agent spoken to
 * and read back. They differ in everything that happens between a sentence
 * ending and a reply starting, and in nothing the screen shows. So the screen is
 * written against this, and what is on the other end is somebody else's
 * business.
 *
 * Callbacks arrive on whatever thread the engine happens to be on. The screen
 * posts them to its own.
 */
interface CallEngine {

    /**
     * Where the conversation is, in the terms a person on the other side of it
     * would use.
     *
     * [THINKING] is the gap between the end of a sentence and the start of the
     * reply. For a live session it is short enough to miss; for an agent that
     * runs tools it is most of the wait, and a screen that said "listening"
     * through it would be inviting somebody to speak into a closed microphone.
     *
     * [CONSULTING] is the live session waiting on Hermes: longer than thinking,
     * and for a different reason, so it is said differently. The microphone is
     * shut for it as well.
     */
    enum class State { CONNECTING, LISTENING, THINKING, CONSULTING, SPEAKING, CLOSED, FAILED }

    /** A piece of text for the screen, and which side of the call it is from. */
    sealed interface Line

    /** The next fragment of what the device is saying. Appended, not replaced. */
    data class Said(val text: String) : Line

    /** What the person said, whole, once it has been transcribed. */
    data class Heard(val text: String) : Line

    /** A new reply is beginning; what was on screen for the last one can go. */
    object ReplyStarted : Line

    fun start()

    /** Ends the call. Safe to call twice, and from any state. */
    fun stop()

    /**
     * Stops the reply in progress and goes back to listening.
     *
     * A tap, because a voice cannot do it: the microphone is shut while the
     * speaker is talking, which is what keeps the device from answering itself.
     */
    fun interrupt()

    /**
     * The media volume to speak at, on the platform's own scale.
     *
     * Takes effect at once if the device is talking, and applies to everything
     * said afterwards. The engine does not remember it; the screen does.
     */
    fun setVolume(level: Int)

    /** How long the call has lasted, for the log. */
    val seconds: Int
}
