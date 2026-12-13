package com.cid0980.connectwin

import org.junit.Assert.*
import org.junit.Test

class ChatInboxTest {
    @Test fun normalMessagesAreNotLostOrSilentlyRead() {
        val c=ChatInbox()
        val one=c.append(" Hi ",false)
        val two=c.append("hello",false)
        assertFalse(c.held)
        assertEquals("Hi",one.text)
        assertThrows(IllegalArgumentException::class.java) { c.ack(setOf(one.id)) }
        assertEquals(2,c.deliver().size)
        assertTrue(one.delivered && !one.read)
        c.ack(setOf(one.id)); c.ack(setOf(one.id))
        assertEquals(listOf(two),c.deliver())
    }
    @Test fun urgentNeedsBothAckAndLocalResume() {
        val c=ChatInbox()
        val a=c.append("Hold it",false,true)
        assertTrue(c.held); assertFalse(c.resume());c.deliver()
        c.append("I will wait",true)
        assertFalse(c.resume());c.ack(setOf(a.id));assertTrue(c.held)
        assertTrue(c.resume());assertFalse(c.held)
    }
    @Test fun stopCannotBeDowngradedByAnotherMessage() {
        val c=ChatInbox();c.hold(true);c.hold(false);c.append("wait",false,true)
        assertEquals("stopped",c.state);c.rows.clear();assertTrue(c.held)
    }
    @Test fun noPartialAckOrAcknowledgingAnAgentReply() {
        val c=ChatInbox();val a=c.append("one",false);val b=c.append("two",true);c.deliver()
        assertThrows(IllegalArgumentException::class.java) { c.ack(setOf(a.id,b.id)) }
        assertFalse(a.read);assertFalse(b.read)
    }
    @Test fun fullInboxDoesNotOverwritePendingMessages() {
        val c=ChatInbox();repeat(200){ c.append("message",false) }
        assertThrows(IllegalArgumentException::class.java) { c.append("text",false) }
        c.deliver();c.ack(setOf(2L));c.append("next",false)
        assertEquals(1L,c.rows.first().id);assertEquals(201L,c.rows.last().id)
    }
    @Test fun invalidTextRejected() {
        val c=ChatInbox()
        for (s in listOf("   ","x".repeat(2001))) assertThrows(IllegalArgumentException::class.java) { c.append(s,false) }
    }
}
