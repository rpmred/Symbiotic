package com.sun.net.httpserver

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.concurrent.thread

/**
 * The part of the JDK's small web server that the shared tests use. Android does not include it.
 * Every response closes its connection, so a body without a length ends where the connection does.
 */
class HttpServer private constructor(private val socket: ServerSocket) {
  var executor: Executor = Executor { it.run() }
  val address get() = InetSocketAddress(socket.inetAddress, socket.localPort)
  private val handlers = ConcurrentHashMap<String, HttpHandler>()

  fun createContext(path: String, handler: HttpHandler) {
    handlers[path] = handler
  }

  fun start() {
    thread(isDaemon = true) {
      while (true) {
        val client = try {
          socket.accept()
        } catch (_: IOException) {
          return@thread
        }
        executor.execute { serve(client) }
      }
    }
  }

  fun stop(@Suppress("unused") delaySeconds: Int) = socket.close()

  private fun serve(client: Socket) {
    try {
      val input = BufferedInputStream(client.getInputStream())
      val path = input.readLine().split(' ').getOrNull(1)?.substringBefore('?') ?: return client.close()
      val headers = Headers()
      while (true) {
        val line = input.readLine().ifEmpty { break }
        headers.add(line.substringBefore(':'), line.substringAfter(':').trim())
      }
      val body = ByteArray(headers.getFirst("Content-Length")?.toInt() ?: 0)
      var read = 0
      while (read < body.size) read += input.read(body, read, body.size - read).also { if (it < 0) throw IOException("Cut off") }
      val exchange = HttpExchange(client, headers, ByteArrayInputStream(body))
      handlers[path]?.handle(exchange) ?: exchange.run {
        sendResponseHeaders(404, -1)
        close()
      }
    } catch (_: IOException) {
      client.close()
    }
  }

  private fun InputStream.readLine(): String = buildString {
    while (true) {
      val byte = read()
      if (byte < 0 || byte == '\n'.code) break
      if (byte != '\r'.code) append(byte.toChar())
    }
  }

  companion object {
    fun create(address: InetSocketAddress, backlog: Int) = HttpServer(ServerSocket(address.port, backlog, address.address))
  }
}

fun interface HttpHandler {
  fun handle(exchange: HttpExchange)
}

class Headers {
  internal val lines = mutableListOf<Pair<String, String>>()

  fun add(name: String, value: String) {
    lines += name to value
  }

  fun getFirst(name: String): String? = lines.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
}

class HttpExchange internal constructor(private val client: Socket, val requestHeaders: Headers, val requestBody: InputStream) {
  val responseHeaders = Headers()
  val responseBody: OutputStream = client.getOutputStream()

  /** As in the JDK, 0 means a body of unknown length and -1 means none. */
  fun sendResponseHeaders(status: Int, length: Long) {
    val head = StringBuilder("HTTP/1.1 $status Test\r\nConnection: close\r\n")
    responseHeaders.lines.forEach { (name, value) -> head.append("$name: $value\r\n") }
    if (length != 0L) head.append("Content-Length: ${length.coerceAtLeast(0)}\r\n")
    responseBody.write(head.append("\r\n").toString().encodeToByteArray())
    responseBody.flush()
  }

  fun close() = client.close()
}
