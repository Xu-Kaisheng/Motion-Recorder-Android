package dev.slimevr.serial

import java.util.Base64

object TrackerSerial {
	// 普通凭据兼容旧固件。引号、换行及多字节字符交给支持 BWIFI 的固件解码。
	fun wifiCommand(ssid: String, password: String): String? {
		val network = ssid.toByteArray()
		val secret = password.toByteArray()
		if (network.size !in 1..32 || secret.size > 64 || '\u0000' in ssid || '\u0000' in password) return null

		if ((ssid + password).all { it in ' '..'~' && it != '"' && it != '\\' }) {
			return "SET WIFI \"$ssid\" \"$password\""
		}
		val encoder = Base64.getEncoder()
		val encodedPassword = if (password.isEmpty()) "" else " " + encoder.encodeToString(secret)
		return "SET BWIFI " + encoder.encodeToString(network) + encodedPassword
	}

	private val credentials = Regex("""(?i)\bSET\s+B?WIFI\s+(?!(?:OK|ERROR):).*""")

	fun redactEcho(line: String): String = credentials.replace(line, "SET WIFI ***")
}

// USB 接收块可能横跨多行或拆开 UTF-8 字符。每个连接持有独立的行缓冲。
class SerialLines {
	private val bytes = ByteArray(2048)
	private var size = 0

	fun receive(data: ByteArray, consume: (String) -> Unit) {
		for (byte in data) {
			if (size < bytes.size) bytes[size++] = byte
			if (byte == '\n'.code.toByte()) {
				val text = String(bytes, 0, size, Charsets.UTF_8)
				size = 0
				consume(TrackerSerial.redactEcho(text))
			}
		}
	}
}
