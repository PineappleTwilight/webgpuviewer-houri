package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageEntryQueueTest {

    @Test
    fun pagesWaitInAdmissionOrder() {
        val queue = PageEntryQueue<String>()
        assertTrue(queue.enqueue("a"))
        assertTrue(queue.enqueue("b"))
        assertTrue(queue.enqueue("c"))
        assertEquals("a", queue.poll())
        assertEquals("b", queue.poll())
        assertEquals("c", queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun theCurrentPageJumpsTheQueue() {
        val queue = PageEntryQueue<String>()
        queue.enqueue("a")
        queue.enqueue("b")
        queue.enqueueFirst("now")
        assertEquals("now", queue.poll())
        assertEquals("a", queue.poll())
        assertEquals("b", queue.poll())
    }

    @Test
    fun duplicateAdmissionsAreRejected() {
        val queue = PageEntryQueue<String>()
        assertTrue(queue.enqueue("a"))
        assertFalse(queue.enqueue("a"))
        assertFalse(queue.enqueueFirst("a"))
        assertEquals("a", queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun theQueueIsBounded() {
        val queue = PageEntryQueue<String>(limit = 2)
        assertTrue(queue.enqueue("a"))
        assertTrue(queue.enqueue("b"))
        assertFalse("no room to wait", queue.enqueue("c"))
        assertEquals("a", queue.poll())
        assertTrue("room again", queue.enqueue("c"))
    }

    @Test
    fun retainDropsPagesThatLeftTheWalk() {
        val queue = PageEntryQueue<String>()
        queue.enqueue("a")
        queue.enqueue("b")
        queue.enqueue("c")
        val walked = setOf("a", "c")
        queue.retain { it in walked }
        assertEquals("a", queue.poll())
        assertEquals("c", queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun clearDropsEverything() {
        val queue = PageEntryQueue<String>()
        queue.enqueue("a")
        queue.clear()
        assertTrue(queue.isEmpty)
        assertNull(queue.poll())
    }
}
