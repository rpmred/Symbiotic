package ai.symbiotic.tools.macpeer

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.storage.SqlDatabase
import ai.symbiotic.core.contracts.storage.SqlRow
import ai.symbiotic.core.host.DeviceProfiles
import ai.symbiotic.core.host.FileArtifactStore
import ai.symbiotic.core.host.InferenceHost
import ai.symbiotic.core.host.SqlJobJournal
import ai.symbiotic.core.peer.MacEndpoint
import ai.symbiotic.core.peer.PeerDiscovery
import ai.symbiotic.core.peer.PeerIdentity
import ai.symbiotic.core.peer.PeerModel
import ai.symbiotic.core.peer.PeerServer
import java.io.File
import java.net.InetAddress
import java.sql.DriverManager
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val USAGE = """Usage: symbiotic-mac-peer --model-file <path> [options]

Runs single inference stages for a paired phone, using a model server on this Mac.
Start the server first, for example: llama-server -m <path> --port 8080

  --model-file <path>   The weights the server uses. Hashed to identify the model.
  --model-id <id>       Select a specific locally served model ID, e.g. an installed Ollama tag
  --server <url>        The model server. Must be on this Mac. Default http://127.0.0.1:8080
  --port <number>       Port to listen on. Default 8790
  --host <address>      Override the address shown for manual entry or included in a token
  --data <directory>    Keys and pairings. Default ~/.symbiotic-peer
  --pair                Open the pairing panel and advertise on the local network
  --advertise-to <ip>   With --pair, send discovery only to this phone IPv4 address (e.g. over a VPN)
  --console             Show the four digits in the terminal instead of a window
  --pair-token          Print a one-time full invitation for device gates
"""

fun main(args: Array<String>) {
  val options = mutableMapOf<String, String>()
  var pair = false
  var console = false
  var token = false
  var i = 0
  while (i < args.size) {
    val name = args[i]
    when {
      name == "--pair" -> pair = true
      name == "--console" -> console = true
      name == "--pair-token" -> token = true
      name in setOf("--model-file", "--model-id", "--server", "--port", "--host", "--data", "--advertise-to") &&
        i + 1 < args.size -> options[name] = args[++i]
      else -> {
        System.err.println(USAGE)
        exitProcess(2)
      }
    }
    i++
  }
  val modelFile = options["--model-file"]?.let(::File)
  if (modelFile == null || !modelFile.isFile || (token && pair) || (console && !pair)) {
    System.err.println(USAGE)
    exitProcess(2)
  }
  val target = options["--advertise-to"]?.let { ip ->
    if (!pair || MacEndpoint.manual(ip, PeerDiscovery.PORT.toString()) == null) {
      System.err.println("--advertise-to requires --pair and a phone IPv4 address")
      exitProcess(2)
    }
    InetAddress.getByName(ip.trim())
  }
  val data = File(options["--data"] ?: "${System.getProperty("user.home")}/.symbiotic-peer").apply { mkdirs() }
  println("Hashing ${modelFile.name}...")
  val plugin = LocalServerPlugin(
    (options["--server"] ?: "http://127.0.0.1:8080").toHttpUrl(), modelFile.name, modelFile.inputStream().use { Digest.of(it) },
    servedModelId = options["--model-id"],
  )
  val hostname = InetAddress.getLocalHost().hostName
  val name = hostname.substringBefore('.')
  val store = FileArtifactStore(data.resolve("artifacts"))
  // Jobs from a phone are never kept past the process, so the journal lives in memory.
  val host = InferenceHost(
    store, SqlJobJournal(JdbcMemoryDatabase()), listOf(plugin), listOf(plugin), DeviceProfiles(data.resolve("profiles.json"), name),
  )
  val server = PeerServer(
    name, PeerIdentity.loadOrCreate(data.resolve("identity.pem"), name), host, store,
    models = { plugin.bundles().map { PeerModel(it.digest, plugin.pluginId, it.displayName, it.operations) } },
    pairedFile = data.resolve("paired.txt"),
  )
  Runtime.getRuntime().addShutdownHook(
    Thread {
      server.close()
      runBlocking { host.stop() }
    },
  )
  val port = server.start(options["--port"]?.toInt() ?: MacEndpoint.DEFAULT_PORT)
  println("Listening on port $port with ${modelFile.name} (${plugin.bundle.digest.short})")
  if (pair) showPairing(server, name, port, options["--host"], console, target)
  if (token) println("Pairing code, valid once for 10 minutes:\n${server.invite(options["--host"] ?: hostname)}")
  Thread.currentThread().join()
}

private class JdbcMemoryDatabase : SqlDatabase {
  private val connection = DriverManager.getConnection("jdbc:sqlite::memory:")

  override fun execute(sql: String, vararg args: Any?) {
    connection.prepareStatement(sql).use { statement ->
      args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
      statement.execute()
    }
  }

  override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
    connection.prepareStatement(sql).use { statement ->
      args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
      val results = statement.executeQuery()
      val row = object : SqlRow {
        override fun string(column: Int): String? = results.getString(column + 1)

        override fun long(column: Int): Long = results.getLong(column + 1)
      }
      buildList { while (results.next()) add(map(row)) }
    }

  override fun <T> transaction(block: () -> T): T {
    connection.autoCommit = false
    try {
      return block().also { connection.commit() }
    } catch (e: Throwable) {
      connection.rollback()
      throw e
    } finally {
      connection.autoCommit = true
    }
  }
}
