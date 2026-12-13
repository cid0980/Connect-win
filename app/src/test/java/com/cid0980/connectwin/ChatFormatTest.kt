package com.cid0980.connectwin

import org.junit.Assert.*
import org.junit.Test

class ChatFormatTest {
    @Test fun codeAndTextKeepOrder() {
        val parts=ChatFormat.blocks("Hi\n```kt\nval n = 3\n```\nDone")
        assertEquals(listOf("Hi","val n = 3","Done"),parts.map {it.text})
        assertEquals("kt",parts[1].language)
        assertEquals("Code",ChatFormat.blocks("```\nhello").single().language)
    }
    @Test fun searchAndQuote() {
        assertTrue(ChatFormat.matches("Hello Cid", "  CID "))
        assertFalse(ChatFormat.matches("hey", "no"))
        assertEquals("> one two\n",ChatFormat.quote("one\ntwo"))
        assertTrue(ChatFormat.quote("a".repeat(2000)).length<=143)
    }
    @Test fun noFakeProgress() {
        assertThrows(IllegalArgumentException::class.java) { TaskSteps(listOf("Check"),2) }
        assertThrows(IllegalArgumentException::class.java) { TaskSteps(listOf(""),0) }
        val steps=TaskSteps(listOf("Check","Build"),1)
        AgentActivity.setAgent("working","Build",100,steps=steps)
        AgentActivity.setAgent("working","",110)
        assertEquals(steps,AgentActivity.taskSnapshot(110).second)
        assertNull(AgentActivity.taskSnapshot(400000).second)
        AgentActivity.setAgent("working","Build",400010,steps=steps)
        AgentActivity.setAgent("working","Another task",400020)
        assertNull(AgentActivity.taskSnapshot(400020).second)
        AgentActivity.setAgent("idle","",400030)
    }
    @Test fun clearDoesNotBypassUrgentAck() {
        val inbox=ChatInbox()
        inbox.append("normal",false)
        val urgent=inbox.append("wait",false,true)
        inbox.clearHistory()
        assertFalse(inbox.resume())
        assertEquals(urgent,inbox.deliver().single())
        inbox.ack(setOf(urgent.id))
        inbox.clearHistory()
        assertTrue(inbox.rows.isEmpty())
        assertTrue(inbox.held)
        assertTrue(inbox.resume())
    }
}
