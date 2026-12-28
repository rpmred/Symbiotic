package ai.symbiotic.core.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient

object SymbioticJson {
  val instance: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
  }
}

object SymbioticTransport {
  fun createOkHttpClient(
    connectTimeoutSeconds: Long = 10,
    readTimeoutSeconds: Long = 120,
    writeTimeoutSeconds: Long = 120,
  ): OkHttpClient =
    OkHttpClient.Builder()
      // Voicebox closes idle HTTP connections after five seconds, often during dictation.
    .connectionPool(ConnectionPool(5, 4, TimeUnit.SECONDS))
    .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
      .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
      .writeTimeout(writeTimeoutSeconds, TimeUnit.SECONDS)
      .pingInterval(20, TimeUnit.SECONDS)
      .build()

  fun createHttpClient(
    engine: HttpClientEngine? = null,
    json: Json = SymbioticJson.instance,
  ): HttpClient {
    val configBlock: io.ktor.client.HttpClientConfig<*>.() -> Unit = {
      install(ContentNegotiation) {
        json(json)
      }
      install(WebSockets)
      install(SSE)
      install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        requestTimeoutMillis = 120_000
        socketTimeoutMillis = 120_000
      }
      expectSuccess = false
    }
    return if (engine != null) {
      HttpClient(engine, configBlock)
    } else {
      HttpClient(OkHttp) {
        configBlock()
        engine {
          preconfigured = createOkHttpClient()
        }
      }
    }
  }
}

object EndpointUrls {
  fun normalizeBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return ""
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://") ||
      trimmed.startsWith("ws://") || trimmed.startsWith("wss://")
    ) {
      trimmed
    } else {
      "http://$trimmed"
    }
  }

  fun joinPath(baseUrl: String, path: String): String {
    val base = normalizeBaseUrl(baseUrl)
    val cleanPath = if (path.startsWith("/")) path else "/$path"
    return "$base$cleanPath"
  }

  fun toWebSocketUrl(baseUrl: String, path: String): String {
    val httpUrl = joinPath(baseUrl, path)
    return when {
      httpUrl.startsWith("https://") -> "wss://" + httpUrl.removePrefix("https://")
      httpUrl.startsWith("http://") -> "ws://" + httpUrl.removePrefix("http://")
      else -> httpUrl
    }
  }

  fun bearerHeaderOrNull(token: String): Pair<String, String>? {
    val clean = token.trim()
    return if (clean.isEmpty()) null else HttpHeaders.Authorization to "Bearer $clean"
  }
}

suspend inline fun <T> measureLatencyMs(block: suspend () -> T): Pair<Long, T> {
  val startNs = System.nanoTime()
  val value = block()
  val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
  return elapsedMs to value
}
