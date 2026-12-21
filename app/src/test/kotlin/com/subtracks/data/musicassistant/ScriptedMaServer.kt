package com.subtracks.data.musicassistant

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.fail
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The server side of a MockWebServer WebSocket that plays Music Assistant: tests read what the client sent and answer. */
class ScriptedMaServer(
    private val serverInfo: String? = serverInfo(),
) : WebSocketListener() {
    private val received = LinkedBlockingQueue<JSONObject>()
    private val opened = CountDownLatch(1)

    @Volatile
    private var socket: WebSocket? = null

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        socket = webSocket
        serverInfo?.let(webSocket::send)
        opened.countDown()
    }

    override fun onMessage(
        webSocket: WebSocket,
        text: String,
    ) {
        received.put(JSONObject(text))
    }

    override fun onClosing(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        webSocket.close(code, null)
    }

    fun awaitOpen() {
        if (!opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) fail("the client never opened the socket")
    }

    /** The next command the client sent. */
    fun next(): JSONObject = received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS) ?: error("the client sent nothing")

    /** Null if the client sends nothing for [millis]. */
    fun nothingFor(millis: Long): JSONObject? = received.poll(millis, TimeUnit.MILLISECONDS)

    fun send(text: String) {
        checkNotNull(socket).send(text)
    }

    fun reply(
        command: JSONObject,
        result: String,
    ) = send("""{"message_id": "${command.getString("message_id")}", "result": $result}""")

    fun close() {
        checkNotNull(socket).close(1000, "bye")
    }

    companion object {
        private const val TIMEOUT_SECONDS = 5L

        fun serverInfo(schemaVersion: Int = 65) =
            """
            {"server_id": "0123abcd", "server_version": "2.10.16", "schema_version": $schemaVersion,
             "min_supported_schema_version": 28, "onboard_done": true, "name": "Music Assistant (test)",
             "status": "running", "base_url": "https://nas.example.ts.net:8095", "has_remote_access": false}
            """.trimIndent()

        const val AUTHENTICATED =
            """{"authenticated": true, "user": {"user_id": "u1", "username": "maekster", "role": "user", "enabled": true}}"""
    }
}
