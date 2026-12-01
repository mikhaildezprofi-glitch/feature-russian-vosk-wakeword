package com.openclaw.assistant.chat

import android.util.Log
import com.openclaw.assistant.gateway.GatewaySession
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

data class ChatRunCompletion(val requestId: String, val error: String? = null)

class ChatController(
  private val scope: CoroutineScope,
  private val session: GatewaySession,
  private val json: Json,
  private val supportsChatSubscribe: Boolean,
) {
  private val _sessionKey = MutableStateFlow("main")
  val sessionKey: StateFlow<String> = _sessionKey.asStateFlow()

  private val _sessionId = MutableStateFlow<String?>(null)
  val sessionId: StateFlow<String?> = _sessionId.asStateFlow()

  private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
  val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

  private val _errorText = MutableStateFlow<String?>(null)
  val errorText: StateFlow<String?> = _errorText.asStateFlow()

  private val _healthOk = MutableStateFlow(false)
  val healthOk: StateFlow<Boolean> = _healthOk.asStateFlow()

  private val _thinkingLevel = MutableStateFlow("off")
  val thinkingLevel: StateFlow<String> = _thinkingLevel.asStateFlow()

  private val _pendingRunCount = MutableStateFlow(0)
  private val _runCompletions = MutableSharedFlow<ChatRunCompletion>(replay = 16, extraBufferCapacity = 16)
  val runCompletions: SharedFlow<ChatRunCompletion> = _runCompletions
  val pendingRunCount: StateFlow<Int> = _pendingRunCount.asStateFlow()

  private val _streamingAssistantText = MutableStateFlow<String?>(null)
  val streamingAssistantText: StateFlow<String?> = _streamingAssistantText.asStateFlow()

  private val pendingToolCallsById = ConcurrentHashMap<String, ChatPendingToolCall>()
  private val _pendingToolCalls = MutableStateFlow<List<ChatPendingToolCall>>(emptyList())
  val pendingToolCalls: StateFlow<List<ChatPendingToolCall>> = _pendingToolCalls.asStateFlow()

  private val _sessions = MutableStateFlow<List<ChatSessionEntry>>(emptyList())
  val sessions: StateFlow<List<ChatSessionEntry>> = _sessions.asStateFlow()

  private val pendingRuns = mutableSetOf<String>()
  // A terminal event can race ahead of the chat.send acknowledgement. While exactly
  // one send is awaiting its acknowledgement, retain an unmatched terminal event
  // and reconcile it once the server's actual runId is known.
  private val awaitingRunAck = mutableSetOf<String>()
  private val earlyTerminalEventsByRunId = ConcurrentHashMap<String, String>()
  private val completedBeforeSendAck = ConcurrentHashMap.newKeySet<String>()
  private val requestIdByGatewayRunId = ConcurrentHashMap<String, String>()
  // Monotonic revision prevents an older history RPC from overwriting state after
  // another request starts and finishes while that RPC is still in flight.
  private var pendingRunRevision = 0L
  private val pendingRunTimeoutJobs = ConcurrentHashMap<String, Job>()
  private val pendingRunTimeoutMs = 300_000L

  private var bootstrapJob: Job? = null

  private var lastHealthPollAtMs: Long? = null

  fun onDisconnected(message: String) {
    _healthOk.value = false
    val disconnectedRuns = synchronized(pendingRuns) { pendingRuns.toList() }
    disconnectedRuns.forEach { gatewayRunId ->
      val requestId = requestIdByGatewayRunId.remove(gatewayRunId) ?: gatewayRunId
      _runCompletions.tryEmit(ChatRunCompletion(requestId, message.ifBlank { "Gateway disconnected" }))
    }
    // Not an error; keep connection status in the UI pill.
    _errorText.value = null
    failPendingRuns("Chat session reloaded")
    pendingToolCallsById.clear()
    publishPendingToolCalls()
    _streamingAssistantText.value = null
    _sessionId.value = null
  }

  fun load(sessionKey: String) {
    val key = sessionKey.trim().ifEmpty { "main" }
    // If the key hasn't changed and bootstrap is still running, do nothing.
    // This prevents a second call from clearing in-flight pendingRuns.
    if (_sessionKey.value == key && bootstrapJob?.isActive == true) return
    _sessionKey.value = key
    bootstrapJob?.cancel()
    bootstrapJob = scope.launch { bootstrap(forceHealth = true, clearMessages = false) }
  }

  fun applyMainSessionKey(mainSessionKey: String) {
    val trimmed = mainSessionKey.trim()
    Log.d("AgentDbg", "ChatController.applyMainSessionKey: current=${_sessionKey.value} candidate=$trimmed")
    if (trimmed.isEmpty()) return
    if (_sessionKey.value == trimmed) return
    if (_sessionKey.value != "main") return
    Log.d("AgentDbg", "ChatController.applyMainSessionKey: applying $trimmed (was 'main')")
    _sessionKey.value = trimmed
    bootstrapJob?.cancel()
    bootstrapJob = scope.launch { bootstrap(forceHealth = true, clearMessages = true) }
  }

  fun refresh() {
    bootstrapJob?.cancel()
    bootstrapJob = scope.launch { bootstrap(forceHealth = true, clearMessages = false) }
  }

  fun refreshSessions(limit: Int? = null) {
    scope.launch { fetchSessions(limit = limit) }
  }

  fun setThinkingLevel(thinkingLevel: String) {
    val normalized = normalizeThinking(thinkingLevel)
    if (normalized == _thinkingLevel.value) return
    _thinkingLevel.value = normalized
  }

  fun switchSession(sessionKey: String) {
    val key = sessionKey.trim()
    Log.d("AgentDbg", "ChatController.switchSession: from=${_sessionKey.value} to=$key")
    if (key.isEmpty()) return
    if (key == _sessionKey.value) return
    _sessionKey.value = key
    bootstrapJob?.cancel()
    bootstrapJob = scope.launch { bootstrap(forceHealth = true, clearMessages = true) }
  }

  fun sendMessage(
    message: String,
    thinkingLevel: String,
    attachments: List<OutgoingAttachment>,
    modelName: String? = null,
  ): String? {
    val trimmed = message.trim()
    if (trimmed.isEmpty() && attachments.isEmpty()) return null
    if (!_healthOk.value) {
      _errorText.value = "Gateway health not OK; cannot send"
      return null
    }

    val runId = UUID.randomUUID().toString()
    val text = if (trimmed.isEmpty() && attachments.isNotEmpty()) "See attached." else trimmed
    val sessionKey = _sessionKey.value
    val thinking = normalizeThinking(thinkingLevel)

    // Optimistic user message.
    val userContent =
      buildList {
        add(ChatMessageContent(type = "text", text = text))
        for (att in attachments) {
          add(
            ChatMessageContent(
              type = att.type,
              mimeType = att.mimeType,
              fileName = att.fileName,
              base64 = att.base64,
            ),
          )
        }
      }
    _messages.value =
      _messages.value +
        ChatMessage(
          id = UUID.randomUUID().toString(),
          role = "user",
          content = userContent,
          timestampMs = System.currentTimeMillis(),
        )

    requestIdByGatewayRunId[runId] = runId
    armPendingRunTimeout(runId)
    synchronized(pendingRuns) {
      pendingRuns.add(runId)
      awaitingRunAck.add(runId)
      pendingRunRevision++
      _pendingRunCount.value = pendingRuns.size
    }

    _errorText.value = null
    _streamingAssistantText.value = null
    pendingToolCallsById.clear()
    publishPendingToolCalls()

    scope.launch {
      try {
        val params =
          buildJsonObject {
            put("sessionKey", JsonPrimitive(sessionKey))
            put("message", JsonPrimitive(text))
            put("thinking", JsonPrimitive(thinking))
            modelName?.takeIf { it.isNotBlank() }?.let { put("model", JsonPrimitive(it)) }
            put("timeoutMs", JsonPrimitive(30_000))
            put("idempotencyKey", JsonPrimitive(runId))
            if (attachments.isNotEmpty()) {
              put(
                "attachments",
                JsonArray(
                  attachments.map { att ->
                    buildJsonObject {
                      put("type", JsonPrimitive(att.type))
                      put("mimeType", JsonPrimitive(att.mimeType))
                      put("fileName", JsonPrimitive(att.fileName))
                      put("content", JsonPrimitive(att.base64))
                    }
                  },
                ),
              )
            }
          }
        Log.d("ChatDbg", "chat.send start idempotencyKey=$runId sessionKey=$sessionKey")
        Log.d("ChatDbg", "chat.send payload: ${params.toString().take(1000)}")
        val res = session.request("chat.send", params.toString(), timeoutMs = 35_000)
        val actualRunId = parseRunId(res) ?: runId
        Log.d("ChatDbg", "chat.send response: actualRunId=$actualRunId (same=${actualRunId == runId}) res=$res")
        val requestStillPending = synchronized(pendingRuns) {
          awaitingRunAck.remove(runId)
          if (!pendingRuns.contains(runId)) {
            false
          } else {
            if (actualRunId != runId) {
              // Publish the actual ID and its request mapping atomically with removing
              // the provisional ID, so a terminal event cannot fall into the gap.
              pendingRuns.remove(runId)
              pendingRunRevision++
              requestIdByGatewayRunId.remove(runId)
              requestIdByGatewayRunId[actualRunId] = runId
              pendingRuns.add(actualRunId)
              pendingRunRevision++
              _pendingRunCount.value = pendingRuns.size
            }
            true
          }
        }
        if (!requestStillPending) {
          // A terminal event may have completed this request before the acknowledgement.
          // In that case the server run is already finished and must not be aborted.
          if (completedBeforeSendAck.remove(runId)) return@launch
          // Cancellation may race with the chat.send acknowledgement. If the gateway
          // assigned a different runId, abort that server-side run as well.
          try {
            val abortParams = buildJsonObject {
              put("sessionKey", JsonPrimitive(sessionKey))
              put("runId", JsonPrimitive(actualRunId))
            }
            session.request("chat.abort", abortParams.toString())
          } catch (_: Throwable) {
            // best-effort; the cancelled request must not be reattached locally
          }
          return@launch
        }
        if (actualRunId != runId) {
          pendingRunTimeoutJobs.remove(runId)?.cancel()
          armPendingRunTimeout(actualRunId)
        }
        // Replay a terminal event that arrived before chat.send told us the actual ID.
        earlyTerminalEventsByRunId.remove(actualRunId)?.let(::handleChatEvent)
      } catch (err: Throwable) {
        if (err is CancellationException) throw err
        Log.e("ChatDbg", "chat.send error: ${err.message}")
        clearPendingRun(runId)
        requestIdByGatewayRunId.remove(runId)
        _errorText.value = err.message
        _runCompletions.tryEmit(ChatRunCompletion(runId, err.message ?: "Gateway request failed"))
      }
    }
    return runId
  }

  fun abort() {
    val runIds =
      synchronized(pendingRuns) {
        pendingRuns.toList()
      }
    if (runIds.isEmpty()) return
    // Detach cancelled runs locally before sending best-effort abort RPCs. Their late
    // terminal events must no longer be able to complete a newer voice request.
    runIds.forEach { gatewayRunId ->
      clearPendingRun(gatewayRunId)
      val requestId = requestIdByGatewayRunId.remove(gatewayRunId) ?: gatewayRunId
      _runCompletions.tryEmit(ChatRunCompletion(requestId, "Request cancelled"))
    }
    scope.launch {
      for (runId in runIds) {
        try {
          val params =
            buildJsonObject {
              put("sessionKey", JsonPrimitive(_sessionKey.value))
              put("runId", JsonPrimitive(runId))
            }
          session.request("chat.abort", params.toString())
        } catch (_: Throwable) {
          // best-effort
        }
      }
    }
  }

  fun handleGatewayEvent(event: String, payloadJson: String?) {
    when (event) {
      "tick" -> {
        scope.launch { pollHealthIfNeeded(force = false) }
      }
      "health" -> {
        // If we receive a health snapshot, the gateway is reachable.
        _healthOk.value = true
      }
      "seqGap" -> {
        val reason = "Gateway event stream interrupted"
        val interruptedRuns = synchronized(pendingRuns) { pendingRuns.toList() }
        interruptedRuns.forEach { gatewayRunId ->
          val requestId = requestIdByGatewayRunId.remove(gatewayRunId) ?: gatewayRunId
          _runCompletions.tryEmit(ChatRunCompletion(requestId, reason))
        }
        _errorText.value = "Event stream interrupted; try refreshing."
        clearPendingRuns()
      }
      "chat" -> {
        if (payloadJson.isNullOrBlank()) return
        handleChatEvent(payloadJson)
      }
      "agent" -> {
        if (payloadJson.isNullOrBlank()) return
        handleAgentEvent(payloadJson)
      }
    }
  }

  private suspend fun bootstrap(forceHealth: Boolean, clearMessages: Boolean = false) {
    _errorText.value = null
    failPendingRuns("Chat session reloaded")
    pendingToolCallsById.clear()
    publishPendingToolCalls()
    _streamingAssistantText.value = null
    _sessionId.value = null
    if (clearMessages) {
      _messages.value = emptyList() // clear stale messages while loading
    }

    val key = _sessionKey.value
    try {
      if (supportsChatSubscribe) {
        try {
          session.sendNodeEvent("chat.subscribe", """{"sessionKey":"$key"}""")
        } catch (_: Throwable) {
          // best-effort
        }
      }

      val historyJson = session.request("chat.history", """{"sessionKey":"$key"}""")
      val history = parseHistory(historyJson, sessionKey = key, previousMessages = _messages.value)
      // Only update if sessionKey hasn't changed while we were waiting
      if (_sessionKey.value == key) {
        _messages.value = history.messages
        _sessionId.value = history.sessionId
        history.thinkingLevel?.trim()?.takeIf { it.isNotEmpty() }?.let { _thinkingLevel.value = it }
      }

      pollHealthIfNeeded(force = forceHealth)
      fetchSessions(limit = 50)
    } catch (err: Throwable) {
      if (err is CancellationException) throw err
      _errorText.value = err.message
    }
  }

  private suspend fun fetchSessions(limit: Int?) {
    try {
      val params =
        buildJsonObject {
          put("includeGlobal", JsonPrimitive(true))
          put("includeUnknown", JsonPrimitive(false))
          if (limit != null && limit > 0) put("limit", JsonPrimitive(limit))
        }
      val res = session.request("sessions.list", params.toString())
      _sessions.value = parseSessions(res)
    } catch (_: Throwable) {
      // best-effort
    }
  }

  private suspend fun pollHealthIfNeeded(force: Boolean) {
    val now = System.currentTimeMillis()
    val last = lastHealthPollAtMs
    if (!force && last != null && now - last < 10_000) return
    lastHealthPollAtMs = now
    try {
      session.request("health", null)
      _healthOk.value = true
    } catch (_: Throwable) {
      _healthOk.value = false
    }
  }

  private fun handleChatEvent(payloadJson: String) {
    val payload = json.parseToJsonElement(payloadJson).asObjectOrNull() ?: return
    val sessionKey = payload["sessionKey"].asStringOrNull()?.trim()
    if (!sessionKey.isNullOrEmpty() && sessionKey != _sessionKey.value) {
      // Gateway may return a canonical "agent:<id>:<name>" key even if we sent a bare "<name>" key.
      // Accept the event if the gateway key ends with our key (e.g. "agent:x:chat-ts" ends with "chat-ts")
      // and update _sessionKey to the canonical form so future events match.
      if (_sessionKey.value.isNotEmpty() && sessionKey.endsWith(":${_sessionKey.value}")) {
        Log.d("ChatDbg", "handleChatEvent: upgrading sessionKey ${_sessionKey.value} -> $sessionKey")
        _sessionKey.value = sessionKey
      } else {
        Log.d("ChatDbg", "handleChatEvent: sessionKey mismatch event=$sessionKey current=${_sessionKey.value}, skipping")
        return
      }
    }

    val runId = payload["runId"].asStringOrNull()
    val state = payload["state"].asStringOrNull()
    Log.d("ChatDbg", "handleChatEvent: state=$state runId=$runId sessionKey=$sessionKey pendingRuns=${synchronized(pendingRuns){pendingRuns.toList()}}")
    val isTerminalState = state == "final" || state == "aborted" || state == "error"
    val bufferedForRequest = if (runId != null) {
      synchronized(pendingRuns) {
        val shouldBuffer = shouldBufferEarlyTerminalEvent(
          isTerminalState = isTerminalState,
          isPendingRun = pendingRuns.contains(runId),
          pendingRunCount = pendingRuns.size,
          awaitingAckCount = awaitingRunAck.size,
        )
        if (shouldBuffer) {
          val awaitingRequestId = awaitingRunAck.firstOrNull()
          if (awaitingRequestId != null) earlyTerminalEventsByRunId[runId] = payloadJson
          awaitingRequestId
        } else {
          null
        }
      }
    } else {
      null
    }
    if (bufferedForRequest != null) {
      Log.d("ChatDbg", "handleChatEvent: buffered early terminal event runId=$runId awaiting=$bufferedForRequest")
      return
    }
    // Re-read after the acknowledgement/buffering critical section so event matching
    // sees whichever run ID is currently published.
    val pendingRunSnapshot = synchronized(pendingRuns) { pendingRuns.toSet() }
    val isPendingRun = runId != null && pendingRunSnapshot.contains(runId)
    // An untracked terminal event can belong to an older request. Never let it reload history
    // while a newer run is pending, because that stale history could satisfy a voice waiter.
    // Unknown terminal events remain acceptable when no request is active (e.g. reconnect replay).
    if (!shouldAcceptChatTerminalEvent(isPendingRun, pendingRunSnapshot.isNotEmpty(), isTerminalState)) return
    if (runId != null && !isPendingRun && !isTerminalState) return

    when (state) {
      "final", "aborted", "error" -> {
        if (state == "error") {
          _errorText.value = payload["errorMessage"].asStringOrNull() ?: "Chat failed"
        } else {
          // Clear any intermediate stream errors (e.g. from agent "stream=error" events)
          // that fired before the final chat result arrived.
          _errorText.value = null
        }
        // Clear the specific pending run if known, otherwise clear all pending runs.
        val knownPending = runId != null && synchronized(pendingRuns) { pendingRuns.contains(runId) }
        val completedRequestId = runId?.let { requestIdByGatewayRunId.remove(it) ?: it }
        if (knownPending && runId != null) {
          synchronized(pendingRuns) {
            if (awaitingRunAck.remove(runId)) completedBeforeSendAck.add(runId)
          }
          clearPendingRun(runId)
        } else {
          clearPendingRuns()
        }
        pendingToolCallsById.clear()
        publishPendingToolCalls()
        _streamingAssistantText.value = null
        val historySessionKey = _sessionKey.value
        val historyRevision = synchronized(pendingRuns) { pendingRunRevision }
        scope.launch {
          try {
            val historyJson =
              session.request("chat.history", """{"sessionKey":"$historySessionKey"}""")
            val history = parseHistory(historyJson, sessionKey = historySessionKey, previousMessages = _messages.value)
            // A newer request may have started and even completed while chat.history
            // was in flight. Compare the monotonic revision, not just pendingRunCount:
            // a count can return to zero and hide that intervening request.
            val stillCurrent = synchronized(pendingRuns) {
              pendingRunRevision == historyRevision && pendingRuns.isEmpty()
            }
            if (!stillCurrent || _sessionKey.value != historySessionKey) {
              Log.d("ChatDbg", "handleChatEvent: discarding stale history response")
            } else {
              val lastMsg = history.messages.lastOrNull()
              Log.d("ChatDbg", "handleChatEvent: history reloaded msgCount=${history.messages.size} state=$state lastRole=${lastMsg?.role} lastText=${lastMsg?.content?.firstOrNull()?.text?.take(50)}")
              _messages.value = history.messages
              _sessionId.value = history.sessionId
              history.thinkingLevel?.trim()?.takeIf { it.isNotEmpty() }?.let { _thinkingLevel.value = it }
            }
            // The run has reached a terminal state even if this history snapshot was
            // stale. Never leave the voice waiter hanging because UI refresh was skipped.
            if (completedRequestId != null) {
              _runCompletions.emit(ChatRunCompletion(completedRequestId, if (state == "error") _errorText.value else null))
            }
          } catch (err: Throwable) {
            if (err is CancellationException) throw err
            Log.w("ChatDbg", "chat.history reload failed after terminal event: ${err.message}")
            if (completedRequestId != null) {
              _runCompletions.emit(ChatRunCompletion(completedRequestId, err.message ?: "Reply completed but history refresh failed"))
            }
          }
        }
      }
    }
  }

  private fun handleAgentEvent(payloadJson: String) {
    val payload = json.parseToJsonElement(payloadJson).asObjectOrNull() ?: return
    val runId = payload["runId"].asStringOrNull()
    val sessionId = _sessionId.value
    if (sessionId != null && runId != sessionId) return

    val stream = payload["stream"].asStringOrNull()
    val data = payload["data"].asObjectOrNull()

    when (stream) {
      "assistant" -> {
        val text = data?.get("text")?.asStringOrNull()
        if (!text.isNullOrEmpty()) {
          _streamingAssistantText.value = text
        }
      }
      "tool" -> {
        val phase = data?.get("phase")?.asStringOrNull()
        val name = data?.get("name")?.asStringOrNull()
        val toolCallId = data?.get("toolCallId")?.asStringOrNull()
        if (phase.isNullOrEmpty() || name.isNullOrEmpty() || toolCallId.isNullOrEmpty()) return

        val ts = payload["ts"].asLongOrNull() ?: System.currentTimeMillis()
        if (phase == "start") {
          val args = data?.get("args").asObjectOrNull()
          pendingToolCallsById[toolCallId] =
            ChatPendingToolCall(
              toolCallId = toolCallId,
              name = name,
              args = args,
              startedAtMs = ts,
              isError = null,
            )
          publishPendingToolCalls()
        } else if (phase == "result") {
          pendingToolCallsById.remove(toolCallId)
          publishPendingToolCalls()
        }
      }
      "error" -> {
        _errorText.value = "Event stream interrupted; try refreshing."
        failPendingRuns("Gateway event stream interrupted")
        pendingToolCallsById.clear()
        publishPendingToolCalls()
        _streamingAssistantText.value = null
      }
    }
  }

  private fun publishPendingToolCalls() {
    _pendingToolCalls.value =
      pendingToolCallsById.values.sortedBy { it.startedAtMs }
  }

  private fun armPendingRunTimeout(runId: String) {
    pendingRunTimeoutJobs[runId]?.cancel()
    pendingRunTimeoutJobs[runId] =
      scope.launch {
        delay(pendingRunTimeoutMs)
        val stillPending =
          synchronized(pendingRuns) {
            pendingRuns.contains(runId)
          }
        if (!stillPending) return@launch
        clearPendingRun(runId)
        val requestId = requestIdByGatewayRunId.remove(runId) ?: runId
        _runCompletions.tryEmit(ChatRunCompletion(requestId, "Timed out waiting for a reply"))
        _errorText.value = "Timed out waiting for a reply; try again or refresh."
      }
  }

  private fun clearPendingRun(runId: String) {
    pendingRunTimeoutJobs.remove(runId)?.cancel()
    synchronized(pendingRuns) {
      awaitingRunAck.remove(runId)
      if (pendingRuns.remove(runId)) pendingRunRevision++
      _pendingRunCount.value = pendingRuns.size
    }
  }

  private fun failPendingRuns(reason: String) {
    val runIds = synchronized(pendingRuns) { pendingRuns.toList() }
    runIds.forEach { gatewayRunId ->
      val requestId = requestIdByGatewayRunId.remove(gatewayRunId) ?: gatewayRunId
      _runCompletions.tryEmit(ChatRunCompletion(requestId, reason))
    }
    clearPendingRuns()
  }

  private fun clearPendingRuns() {
    for ((_, job) in pendingRunTimeoutJobs) {
      job.cancel()
    }
    pendingRunTimeoutJobs.clear()
    synchronized(pendingRuns) {
      awaitingRunAck.clear()
      if (pendingRuns.isNotEmpty()) {
        pendingRuns.clear()
        pendingRunRevision++
      }
      _pendingRunCount.value = 0
    }
    earlyTerminalEventsByRunId.clear()
    completedBeforeSendAck.clear()
    requestIdByGatewayRunId.clear()
  }

  private fun parseHistory(
    historyJson: String,
    sessionKey: String,
    previousMessages: List<ChatMessage>,
  ): ChatHistory {
    val root = json.parseToJsonElement(historyJson).asObjectOrNull() ?: return ChatHistory(sessionKey, null, null, emptyList())
    val sid = root["sessionId"].asStringOrNull()
    val thinkingLevel = root["thinkingLevel"].asStringOrNull()
    val array = root["messages"].asArrayOrNull() ?: JsonArray(emptyList())

    val messages =
      array.mapNotNull { item ->
        val obj = item.asObjectOrNull() ?: return@mapNotNull null
        val role = obj["role"].asStringOrNull() ?: return@mapNotNull null
        val content = obj["content"].asArrayOrNull()?.mapNotNull(::parseMessageContent) ?: emptyList()
        val ts = obj["timestamp"].asLongOrNull()
        ChatMessage(
          id = UUID.randomUUID().toString(),
          role = role,
          content = content,
          timestampMs = ts,
        )
      }

    return ChatHistory(
      sessionKey = sessionKey,
      sessionId = sid,
      thinkingLevel = thinkingLevel,
      messages = reconcileMessageIds(previous = previousMessages, incoming = messages),
    )
  }

  private fun parseMessageContent(el: JsonElement): ChatMessageContent? {
    val obj = el.asObjectOrNull() ?: return null
    val type = obj["type"].asStringOrNull() ?: "text"
    return if (type == "text") {
      ChatMessageContent(type = "text", text = obj["text"].asStringOrNull())
    } else {
      ChatMessageContent(
        type = type,
        mimeType = obj["mimeType"].asStringOrNull(),
        fileName = obj["fileName"].asStringOrNull(),
        base64 = obj["content"].asStringOrNull(),
      )
    }
  }

  private fun parseSessions(jsonString: String): List<ChatSessionEntry> {
    val root = json.parseToJsonElement(jsonString).asObjectOrNull() ?: return emptyList()
    val sessions = root["sessions"].asArrayOrNull() ?: return emptyList()
    return sessions.mapNotNull { item ->
      val obj = item.asObjectOrNull() ?: return@mapNotNull null
      val key = obj["key"].asStringOrNull()?.trim().orEmpty()
      if (key.isEmpty()) return@mapNotNull null
      val updatedAt = obj["updatedAt"].asLongOrNull()
      val displayName = obj["displayName"].asStringOrNull()?.trim()
      ChatSessionEntry(key = key, updatedAtMs = updatedAt, displayName = displayName)
    }
  }

  private fun parseRunId(resJson: String): String? {
    return try {
      json.parseToJsonElement(resJson).asObjectOrNull()?.get("runId").asStringOrNull()
    } catch (_: Throwable) {
      null
    }
  }

  private fun normalizeThinking(raw: String): String {
    return when (raw.trim().lowercase()) {
      "low" -> "low"
      "medium" -> "medium"
      "high" -> "high"
      else -> "off"
    }
  }
}

internal fun reconcileMessageIds(previous: List<ChatMessage>, incoming: List<ChatMessage>): List<ChatMessage> {
  if (previous.isEmpty() || incoming.isEmpty()) return incoming

  val idsByKey = LinkedHashMap<String, ArrayDeque<String>>()
  for (message in previous) {
    val key = messageIdentityKey(message) ?: continue
    idsByKey.getOrPut(key) { ArrayDeque() }.addLast(message.id)
  }

  return incoming.map { message ->
    val key = messageIdentityKey(message) ?: return@map message
    val ids = idsByKey[key] ?: return@map message
    val reusedId = ids.removeFirstOrNull() ?: return@map message
    if (ids.isEmpty()) {
      idsByKey.remove(key)
    }
    if (reusedId == message.id) return@map message
    message.copy(id = reusedId)
  }
}

internal fun messageIdentityKey(message: ChatMessage): String? {
  val role = message.role.trim().lowercase()
  if (role.isEmpty()) return null

  val timestamp = message.timestampMs?.toString().orEmpty()
  // ⚡ Bolt Optimization: Replaced joinToString with manual StringBuilder logic to avoid string intermediate object creation and collection allocation pressure
  val fingerprintBuilder = StringBuilder()
  for (i in message.content.indices) {
    if (i > 0) fingerprintBuilder.append("\u001E")
    val part = message.content[i]
    val type = part.type.trim().lowercase()
    val text = part.text?.trim().orEmpty()
    val mime = part.mimeType?.trim()?.lowercase().orEmpty()
    val name = part.fileName?.trim().orEmpty()
    val base64Hash = part.base64?.hashCode()?.toString().orEmpty()

    fingerprintBuilder.append(type).append("\u001F")
                      .append(text).append("\u001F")
                      .append(mime).append("\u001F")
                      .append(name).append("\u001F")
                      .append(base64Hash)
  }
  val contentFingerprint = fingerprintBuilder.toString()

  if (timestamp.isEmpty() && contentFingerprint.isEmpty()) return null
  return "$role|$timestamp|$contentFingerprint"
}

private fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

private fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

private fun JsonElement?.asStringOrNull(): String? =
  when (this) {
    is JsonNull -> null
    is JsonPrimitive -> content
    else -> null
  }

private fun JsonElement?.asLongOrNull(): Long? =
  when (this) {
    is JsonPrimitive -> content.toLongOrNull()
    else -> null
  }


internal fun shouldBufferEarlyTerminalEvent(
  isTerminalState: Boolean,
  isPendingRun: Boolean,
  pendingRunCount: Int,
  awaitingAckCount: Int,
): Boolean {
  return isTerminalState && !isPendingRun && pendingRunCount == 1 && awaitingAckCount == 1
}

internal fun shouldAcceptChatTerminalEvent(
  isPendingRun: Boolean,
  hasPendingRuns: Boolean,
  isTerminalState: Boolean,
): Boolean {
  if (!isTerminalState) return isPendingRun
  return isPendingRun || !hasPendingRuns
}
