package org.zooway.protocol.realtime

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.delegation.RealtimeFrameError
import org.zooway.protocol.billing.ProtocolFundsControl
import java.util.Base64
import org.springframework.web.reactive.socket.CloseStatus
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Both directions enter through one concatMap. A supplier event cannot consume a half-authorized turn. */
internal class FundedRealtime(mapper: ObjectMapper, private val session: RealtimeFunding,
                              private val funds: ProtocolFundsControl, private val events: RealtimeEvents,
                              private val limits: RealtimeFunding.Limits, private val defaultVadSilenceMs: Int) {
    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val waiting = ArrayDeque<Int>()
    private val active = mutableSetOf<String>()
    private val seen = mutableSetOf<String>()
    private var lastRound = 0
    private var silenceMs = defaultVadSilenceMs
    private var confirmed = false
    private var configured = false
    private var requestedManualMode = false
    private var submittedAudio = 0L
    private var accountedAudio = 0L
    private var sinceReply = 0L
    private val stopped = ArrayDeque<Long>()
    private var history = 256L

    private fun reject(reason: String): Nothing = throw RealtimeFrameError(CloseStatus.POLICY_VIOLATION.withReason(reason))

    fun inspect(raw: String, client: Boolean): Mono<Void> {
        val node = try { reader.readValue<ObjectNode>(raw) } catch (_: tools.jackson.core.JacksonException) {
            throw RealtimeFrameError(if (client) CloseStatus.BAD_DATA else CloseStatus.SERVER_ERROR)
        }
        val type = node.path("type").asString("")
        if (!client) return vendor(type,node)
        if (type=="session.update") return configure(node.path("session"),raw)
        if (!confirmed) reject("Wait for session.updated before sending input")
        when (type) {
            "input_audio_buffer.append" -> return audio(node.path("audio"))
            "input_audio_buffer.clear","input_audio_buffer.commit" -> if (silenceMs!=0) reject("Manual audio event in VAD mode")
            "conversation.item.create" -> {
                val item = node.path("item")
                if (item.path("type").asString("")!="message" || item.propertyNames().any { it !in itemFields } ||
                    item.path("role").asString("") !in setOf("system","user","assistant") || !item.path("content").isArray ||
                    item.path("content").any { it.path("type").asString("") !in setOf("input_text","text") || !it.path("text").isString ||
                        it.propertyNames().any { name -> name !in setOf("text","type") } }) reject("Prepaid history accepts text messages")
                text(raw)
            }
            "response.create" -> {
                if (silenceMs!=0 || waiting.isNotEmpty() || active.isNotEmpty()) reject("A manual turn is already active or VAD is enabled")
                val response = node.get("response")
                if (response!=null && (!response.isObject || response.propertyNames().any { it !in responseFields })) reject("Unsupported prepaid response option")
                text(raw)
                return cover(1)
            }
            "response.cancel" -> Unit
            else -> reject("Unsupported prepaid Realtime event")
        }
        return Mono.empty()
    }

    private fun configure(config: JsonNode, raw: String): Mono<Void> {
        if (configured || submittedAudio>0 || lastRound>0 || !config.isObject || config.propertyNames().any { it !in sessionFields } ||
            config.path("enable_search").asBoolean(false) || config.has("enable_search") && !config.path("enable_search").isBoolean ||
            config.path("input_audio_format").asString("pcm")!="pcm") reject("Unsupported prepaid session configuration")
        val turn = config.get("turn_detection")
        requestedManualMode = turn?.isNull == true
        if (turn != null) silenceMs = if (requestedManualMode) 0 else vadSilence(turn)
        configured = true
        confirmed = false
        if (config.has("max_history_turns") && (!config.path("max_history_turns").isIntegralNumber ||
                config.path("max_history_turns").asInt(0) !in 1..20)) reject("Session history exceeds 20 turns")
        text(raw)
        return Mono.empty()
    }

    private fun vadSilence(turn: JsonNode, client: Boolean = true): Int {
        if (!turn.isObject || turn.path("type").asString("")!="server_vad" ||
            client && turn.propertyNames().any { it !in setOf("type","threshold","silence_duration_ms") }) reject("Unsupported prepaid VAD mode")
        val ms = turn.get("silence_duration_ms") ?: return defaultVadSilenceMs
        if (!ms.isIntegralNumber || !ms.canConvertToInt() || ms.intValue() !in 200..6000) reject("Invalid VAD silence duration")
        return ms.intValue()
    }

    private fun text(raw: String) {
        history += raw.toByteArray(Charsets.UTF_8).size + 128L
        bound(waiting.size)
    }

    private fun bound(slots: Int) {
        // Include previously generated text, not just the last user frame. Missing output counts consume the full model limit.
        val audioTokens = ((submittedAudio+31999)/32000 + seen.size + slots) * 13
        if (history + audioTokens + (active.size+slots)*RealtimeFunding.MAX_OUTPUT > RealtimeFunding.MAX_INPUT)
            reject("Session history limit reached")
    }

    private fun audio(value: JsonNode): Mono<Void> {
        val pendingBytes = limits.pendingAudioSeconds()*32000L
        if (!value.isString || value.stringValue().length > ((pendingBytes+2)/3)*4) reject("Audio frame exceeds pending input limit")
        val bytes = try { Base64.getDecoder().decode(value.stringValue()).size } catch (_: IllegalArgumentException) { reject("Invalid PCM audio") }
        if (bytes==0 || bytes%2!=0 || sinceReply+bytes>pendingBytes || submittedAudio+bytes>limits.sessionAudioSeconds()*32000L)
            reject("Session or pending audio duration limit reached")
        sinceReply += bytes
        submittedAudio += bytes
        // One automatic reply requires at least one configured silence interval. Allow a leading partial interval.
        val slots = if (silenceMs==0) 0 else remainingVadSlots()
        return cover(slots)
    }

    private fun remainingVadSlots(): Int {
        val stride = silenceMs * 32L
        return ((submittedAudio-accountedAudio+stride-1)/stride).toInt()
    }

    private fun cover(slots: Int): Mono<Void> {
        bound(slots)
        val extra = slots-waiting.size
        if (extra<=0) return Mono.empty()
        val first = lastRound+1
        val last = lastRound+extra
        if (extra > limits.maxRounds()-lastRound) reject("Session turn limit reached")
        return funds.arm(session,first,last).then(Mono.fromRunnable {
            waiting.addAll(first..last)
            lastRound = last
        })
    }

    private fun vendor(type: String, node: JsonNode): Mono<Void> {
        if (type=="session.created" || type=="session.updated") {
            val config = node.path("session")
            if (config.path("enable_search").asBoolean(false) || config.path("input_audio_format").asString("pcm")!="pcm")
                reject("Provider enabled an unsupported metered feature")
            val turn = config.get("turn_detection")
            val actual = when {
                turn == null && type == "session.created" -> defaultVadSilenceMs
                // A missing turn_detection can acknowledge an explicitly requested manual mode.
                turn == null && requestedManualMode && config.isObject -> 0
                turn == null -> reject("Provider did not confirm the turn mode")
                turn.isNull -> 0
                else -> vadSilence(turn,client=false)
            }
            if (type == "session.created") {
                // An immediate client update may already be in flight. Its session.updated confirms the new mode.
                if (configured) return Mono.empty()
                silenceMs = actual
            }
            if (actual != silenceMs) reject("Provider changed the turn mode")
            confirmed = true
        }
        if (type=="input_audio_buffer.speech_stopped" && silenceMs>0) {
            val time = node.path("audio_end_ms")
            if (stopped.size>=limits.maxRounds()) reject("Unexpected VAD stop sequence")
            val previous = stopped.lastOrNull() ?: accountedAudio
            stopped.add(if (time.isIntegralNumber && time.canConvertToLong() && time.longValue() in (previous/32)..(submittedAudio/32))
                time.longValue()*32 else previous)
        }
        if (type!="response.created" && type!="response.done") return Mono.empty()
        val response=node.path("response")
        val id=response.path("id").asString("")
        if (id.isBlank() || id.length>256 || id.any(Char::isISOControl)) reject("Missing provider response ID")
        var unused: List<Int> = emptyList()
        if (seen.add(id)) {
            val round=waiting.removeFirstOrNull() ?: reject("Provider started an unauthorized turn")
            active.add(id)
            events.fundedRound(id,round)
            if (silenceMs>0 && stopped.isNotEmpty()) {
                accountedAudio=stopped.removeFirst()
                // Ordered supplier events account for every response up to this audio position.
                unused=List((waiting.size-remainingVadSlots()).coerceAtLeast(0)) { waiting.removeLast() }
            }
            sinceReply=if (silenceMs==0) 0 else submittedAudio-accountedAudio
        }
        if (type=="response.done" && active.remove(id)) {
            val output=response.path("usage").path("output_tokens")
            history+=if (output.isIntegralNumber && output.canConvertToLong() && output.longValue() in 0..RealtimeFunding.MAX_OUTPUT)
                output.longValue() else RealtimeFunding.MAX_OUTPUT
        }
        return Flux.fromIterable(unused).concatMap { funds.unused(session,it) }.then()
    }

    private companion object {
        val itemFields=setOf("id","type","role","content")
        val responseFields=setOf("modalities","voice","model","instructions")
        val sessionFields=responseFields+setOf("turn_detection","input_audio_format","output_audio_format","max_history_turns","enable_search","speech_rate")
    }
}
