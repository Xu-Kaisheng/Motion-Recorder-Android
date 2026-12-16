package dev.slimevr.serial

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Base64

class TrackerSerialTest {
	@Test
	fun preservesLegacyWifiSyntax() {
		assertEquals("SET WIFI \"Hot spot\" \"test1234\"", TrackerSerial.wifiCommand("Hot spot", "test1234"))
		assertEquals("SET WIFI \"Open\" \"\"", TrackerSerial.wifiCommand("Open", ""))
	}

	@Test
	fun protectsQuotedAndMultibyteCredentials() {
		val ssid = "测试热点"
		val pass = "a\"b\nREBOOT"
		val tokens = TrackerSerial.wifiCommand(ssid, pass)!!.split(' ')
		assertEquals(4, tokens.size)
		assertEquals("BWIFI", tokens[1])
		assertEquals(ssid, String(Base64.getDecoder().decode(tokens[2])))
		assertEquals(pass, String(Base64.getDecoder().decode(tokens[3])))
		assertEquals(3, TrackerSerial.wifiCommand(ssid, "")!!.split(' ').size)
	}

	@Test
	fun rejectsCredentialsOutsideFirmwareLimits() {
		assertNull(TrackerSerial.wifiCommand("网".repeat(11), ""))
		assertNull(TrackerSerial.wifiCommand("", ""))
		assertNull(TrackerSerial.wifiCommand("Hotspot", "a".repeat(65)))
		assertNull(TrackerSerial.wifiCommand("Hotspot", "a\u0000b"))
	}

	@Test
	fun splitsUsbReadsAndRedactsEchoWithoutMaskingResponse() {
		val ack = "CMD SET BWIFI OK: New wifi credentials set, reconnecting\r\n"
		val input = "测试\nSET WIFI \"ssid\" \"secret\"\n-> SET BWIFI c3NpZA== cGFzcw==\n$ack"
		val bytes = input.toByteArray()
		for (cut in 0..bytes.size) {
			val lines = SerialLines()
			val output = mutableListOf<String>()
			lines.receive(bytes.copyOfRange(0, cut), output::add)
			lines.receive(bytes.copyOfRange(cut, bytes.size), output::add)
			assertEquals(listOf("测试\n", "SET WIFI ***\n", "-> SET WIFI ***\n", ack), output)
		}
	}
}
