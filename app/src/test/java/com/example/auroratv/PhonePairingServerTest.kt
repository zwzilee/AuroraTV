package com.example.auroratv

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetAddress
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePairingServerTest {
    @Test fun privateIpv4_acceptsRfc1918Ranges() {
        assertTrue(PhonePairingServer.isPrivateLanIpv4(InetAddress.getByName("10.0.0.8")))
        assertTrue(PhonePairingServer.isPrivateLanIpv4(InetAddress.getByName("172.20.0.8")))
        assertTrue(PhonePairingServer.isPrivateLanIpv4(InetAddress.getByName("192.168.1.8")))
    }

    @Test fun privateIpv4_rejectsPublicAndIpv6() {
        assertFalse(PhonePairingServer.isPrivateLanIpv4(InetAddress.getByName("8.8.8.8")))
        assertFalse(PhonePairingServer.isPrivateLanIpv4(InetAddress.getByName("2001:db8::1")))
    }

    @Test fun loopbackHttp_servesPageAndAllowsFetchCsp() {
        val server = PhonePairingServer.forTestLoopback(
            PhonePairingServer.PairingHandler { _, respond -> respond(PhonePairingServer.PairingDecision.Cancelled) }
        )
        try {
            val info = server.start()
            val response = request(info.port, "GET /pair HTTP/1.1", info.port, "")
            assertEquals(200, status(response))
            assertTrue(response.contains("Content-Security-Policy: default-src 'none';"))
            assertTrue(response.contains("connect-src 'self'"))
        } finally {
            server.stop()
        }
    }

    @Test fun invalidForm_doesNotConsumePairingToken() {
        val server = PhonePairingServer.forTestLoopback(
            PhonePairingServer.PairingHandler { request, respond ->
                respond(PhonePairingServer.PairingDecision.Accepted(
                    Profile("id", request.username, request.serverUrl, request.username)
                ))
            }
        )
        try {
            val info = server.start()
            val token = info.url.substringAfter('#')
            val invalidBody = "server_url=not-a-url&username=alice"
            assertEquals(400, status(request(info.port, "POST /pair HTTP/1.1", info.port, invalidBody, token)))
            val validBody = form("https://emby.example.com", "alice")
            assertEquals(200, status(request(info.port, "POST /pair HTTP/1.1", info.port, validBody, token)))
        } finally {
            server.stop()
        }
    }

    private fun form(url: String, username: String): String =
        "server_url=${encode(url)}&username=${encode(username)}"

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun request(port: Int, requestLine: String, hostPort: Int, body: String, token: String? = null): String {
        Socket("127.0.0.1", port).use { socket ->
            val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.ISO_8859_1), false)
            writer.print("$requestLine\r\n")
            writer.print("Host: 127.0.0.1:$hostPort\r\n")
            if (requestLine.startsWith("POST")) {
                writer.print("Content-Type: application/x-www-form-urlencoded\r\n")
                writer.print("Content-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n")
                writer.print("X-Pairing-Token: ${token.orEmpty()}\r\n")
            }
            writer.print("Connection: close\r\n\r\n")
            writer.print(body)
            writer.flush()
            return BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readText()
        }
    }

    private fun status(response: String): Int = response.lineSequence().first().split(' ')[1].toInt()
}
