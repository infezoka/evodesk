package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Общий клиент демона климата: один экземпляр на процесс, права файлов, запуск без SELinux. */
class HvacDaemonSharedTest {

    @Test
    fun `shared instance is created once`() {
        val holder = SharedInstance<Any>()
        val created = ArrayList<Any>()

        val a = holder.get { Any().also(created::add) }
        val b = holder.get { Any().also(created::add) }

        assertSame("второй вызов обязан вернуть тот же экземпляр", a, b)
        assertEquals(1, created.size)
        assertSame(a, holder.peek())
    }

    @Test
    fun `close releases the instance exactly once and the next use recreates it`() {
        val holder = SharedInstance<Any>()
        val a = holder.get { Any() }
        val closed = ArrayList<Any>()

        holder.close { closed += it }
        holder.close { closed += it }

        assertEquals("close должен освободить ADB ровно один раз", listOf(a), closed)
        assertNull(holder.peek())

        val b = holder.get { Any() }
        assertTrue("после close создаётся новый клиент", a !== b)
    }

    @Test
    fun `daemon files are not world writable`() {
        val launch = HvacDaemon.launchCommand("setsid")
        assertTrue(launch, launch.contains("umask 077"))
        assertFalse("FIFO/лог не должны быть world-writable: $launch", launch.contains("666"))
        assertFalse("каталог не должен быть world-writable: $launch", launch.contains("777"))

        val harden = HvacDaemon.hardenCommand()
        assertTrue(harden, harden.contains("chmod 600"))
        assertTrue(harden, harden.contains(CarPropTransport.FIFO))
        assertTrue(harden, harden.contains(CarPropTransport.STATE))
        assertTrue(harden, harden.contains(HvacDaemon.LOG))
        assertFalse("0600/0660, не 0666: $harden", harden.contains("666"))
    }

    @Test
    fun `starting the daemon does not relax selinux`() {
        assertFalse(
            "setenforce не должен быть в обычном запуске",
            HvacDaemon.launchCommand("nohup").contains("setenforce")
        )
    }

    @Test
    fun `launch command detaches with the requested tool`() {
        assertTrue(HvacDaemon.launchCommand("setsid").startsWith("umask 077"))
        assertTrue(HvacDaemon.launchCommand("setsid").contains("setsid app_process /system/bin EvoHvacDaemon"))
        assertTrue(HvacDaemon.launchCommand("nohup").contains("nohup app_process /system/bin EvoHvacDaemon"))
        assertTrue(HvacDaemon.launchCommand("setsid").contains(HvacDaemon.DEX))
    }
}
