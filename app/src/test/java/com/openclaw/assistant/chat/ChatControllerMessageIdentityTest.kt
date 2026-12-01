package com.openclaw.assistant.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import kotlinx.serialization.json.Json
import org.junit.Test

class ChatControllerMessageIdentityTest {
  @Test
  fun reconcileMessageIdsReusesMatchingIdsAcrossHistoryReload() {
    val previous =
      listOf(
        ChatMessage(
          id = "msg-1",
          role = "assistant",
          content = listOf(ChatMessageContent(type = "text", text = "hello")),
          timestampMs = 1000L,
        ),
        ChatMessage(
          id = "msg-2",
          role = "user",
          content = listOf(ChatMessageContent(type = "text", text = "hi")),
          timestampMs = 2000L,
        ),
      )

    val incoming =
      listOf(
        ChatMessage(
          id = "new-1",
          role = "assistant",
          content = listOf(ChatMessageContent(type = "text", text = "hello")),
          timestampMs = 1000L,
        ),
        ChatMessage(
          id = "new-2",
          role = "user",
          content = listOf(ChatMessageContent(type = "text", text = "hi")),
          timestampMs = 2000L,
        ),
      )

    val reconciled = reconcileMessageIds(previous = previous, incoming = incoming)

    assertEquals(listOf("msg-1", "msg-2"), reconciled.map { it.id })
  }

  @Test
  fun reconcileMessageIdsLeavesNewMessagesUntouched() {
    val previous =
      listOf(
        ChatMessage(
          id = "msg-1",
          role = "assistant",
          content = listOf(ChatMessageContent(type = "text", text = "hello")),
          timestampMs = 1000L,
        ),
      )

    val incoming =
      listOf(
        ChatMessage(
          id = "new-1",
          role = "assistant",
          content = listOf(ChatMessageContent(type = "text", text = "hello")),
          timestampMs = 1000L,
        ),
        ChatMessage(
          id = "new-2",
          role = "assistant",
          content = listOf(ChatMessageContent(type = "text", text = "new reply")),
          timestampMs = 3000L,
        ),
      )

    val reconciled = reconcileMessageIds(previous = previous, incoming = incoming)

    assertEquals("msg-1", reconciled[0].id)
    assertEquals("new-2", reconciled[1].id)
    assertNotEquals(reconciled[0].id, reconciled[1].id)
  }

  @Test
  fun staleTerminalEventIsIgnoredWhileAnotherRunIsPending() {
    assertEquals(false, shouldAcceptChatTerminalEvent(
      isPendingRun = false,
      hasPendingRuns = true,
      isTerminalState = true,
    ))
  }

  @Test
  fun matchingTerminalEventIsAcceptedWhileRunIsPending() {
    assertEquals(true, shouldAcceptChatTerminalEvent(
      isPendingRun = true,
      hasPendingRuns = true,
      isTerminalState = true,
    ))
  }

  @Test
  fun replayedTerminalEventIsAcceptedWhenNoRunIsPending() {
    assertEquals(true, shouldAcceptChatTerminalEvent(
      isPendingRun = false,
      hasPendingRuns = false,
      isTerminalState = true,
    ))
  }

  @Test
  fun untrackedStreamingEventIsIgnored() {
    assertEquals(false, shouldAcceptChatTerminalEvent(
      isPendingRun = false,
      hasPendingRuns = true,
      isTerminalState = false,
    ))
  }

  @Test
  fun terminalEventExtractsTextFromItsOwnAssistantMessage() {
    val message = Json.parseToJsonElement(
      """{"role":"assistant","content":[{"type":"text","text":"exact "},{"type":"image"},{"type":"text","text":"reply"}]}""",
    )

    assertEquals("exact reply", extractTerminalAssistantText(message))
  }

  @Test
  fun terminalEventSupportsStringContent() {
    val message = Json.parseToJsonElement(
      """{"role":"assistant","content":"direct response"}""",
    )

    assertEquals("direct response", extractTerminalAssistantText(message))
  }

  @Test
  fun terminalEventRejectsUserOrContentlessMessages() {
    val userMessage = Json.parseToJsonElement(
      """{"role":"user","content":[{"type":"text","text":"not a reply"}]}""",
    )
    val contentlessMessage = Json.parseToJsonElement(
      """{"role":"assistant","content":[]}""",
    )

    assertEquals(null, extractTerminalAssistantText(userMessage))
    assertEquals(null, extractTerminalAssistantText(contentlessMessage))
    assertEquals(null, extractTerminalAssistantText(null))
  }

}
