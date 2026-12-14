package com.termfold.app.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbControllerTest {

    @Test
    fun `parses devices with models and states`() {
        val output = """
            * daemon not running; starting now at tcp:5037
            * daemon started successfully
            List of devices attached
            192.168.1.50:41234     device product:panther model:Pixel_7 device:panther transport_id:2
            localhost:37123        device product:raven model:Pixel_6_Pro device:raven transport_id:3
            emulator-5554          offline transport_id:1
            R58M12345              unauthorized usb:1-1 transport_id:4
        """.trimIndent()

        val devices = AdbController.parseDevices(output)

        assertEquals(4, devices.size)
        assertEquals("192.168.1.50:41234", devices[0].serial)
        assertTrue(devices[0].ready)
        assertEquals("Pixel 7", devices[0].model)
        assertEquals("Pixel 6 Pro", devices[1].model)
        assertEquals("offline", devices[2].state)
        assertEquals("unauthorized", devices[3].state)
    }

    @Test
    fun `ignores adb server chatter and malformed lines`() {
        val output = """
            adb server version (41) doesn't match this client (39); killing...
            * daemon not running; starting now at tcp:5037
            List of devices attached
            no-device-here
            192.168.1.50:41234     device model:Phone
        """.trimIndent()

        val devices = AdbController.parseDevices(output)

        assertEquals(1, devices.size)
        assertEquals("Phone", devices.single().model)
    }

    @Test
    fun `recognises a localhost device`() {
        assertTrue(AdbDevice("localhost:41234", "device").isLocal)
        assertTrue(AdbDevice("127.0.0.1:41234", "device").isLocal)
        assertTrue(!AdbDevice("192.168.1.50:41234", "device").isLocal)
    }

    @Test
    fun `normalises addresses and bare localhost ports`() {
        assertEquals("192.168.1.50:37123", AdbController.normalizeAddress("192.168.1.50:37123"))
        assertEquals("localhost:37123", AdbController.normalizeAddress("37123"))
        assertEquals("[::1]:37123", AdbController.normalizeAddress("[::1]:37123"))
        assertNull(AdbController.normalizeAddress("192.168.1.50"))
        assertNull(AdbController.normalizeAddress("192.168.1.50:0"))
        assertNull(AdbController.normalizeAddress("192.168.1.50:99999"))
        assertNull(AdbController.normalizeAddress("host name:1234"))
    }

    @Test
    fun `quotes guest shell arguments`() {
        assertEquals("'plain'", AdbController.quote("plain"))
        assertEquals("'it'\\''s'", AdbController.quote("it's"))
    }

    @Test
    fun `tidy drops daemon noise but keeps the adb error`() {
        val text = AdbController.tidy(
            "* daemon not running; starting now at tcp:5037\n" +
                "adb server version (41) doesn't match this client (39)\n" +
                "failed to connect to '192.168.1.50:1': Connection refused\n",
        )
        assertEquals("failed to connect to '192.168.1.50:1': Connection refused", text)
    }
}
