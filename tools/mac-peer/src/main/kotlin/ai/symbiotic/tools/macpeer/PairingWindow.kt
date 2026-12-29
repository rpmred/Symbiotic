package ai.symbiotic.tools.macpeer

import ai.symbiotic.core.peer.PeerDiscovery
import ai.symbiotic.core.peer.PeerServer
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/** Runs on the command-line thread. Swing only paints and handles the panel's actions. */
internal fun showPairing(
  server: PeerServer, name: String, port: Int, address: String?, console: Boolean, target: InetAddress?,
) {
  // macOS may reject 255.255.255.255 on a dual-stack socket. Send to each LAN's broadcast address.
  val interfaces = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
    .flatMap { it.interfaceAddresses }
    .filter { it.address is Inet4Address && it.broadcast != null }
  // Point-to-point VPNs can route a datagram to the phone but have no broadcast address.
  val destinations = if (target == null) interfaces.map { it.broadcast } else listOf(target)
  val ip = address ?: if (target == null) {
    interfaces.firstOrNull { it.address.isSiteLocalAddress }?.address?.hostAddress
  } else {
    try {
      DatagramSocket().use { socket ->
        socket.connect(InetSocketAddress(target, PeerDiscovery.PORT))
        socket.localAddress.hostAddress
      }
    } catch (_: IOException) {
      null
    }
  }
  val endpoint = "${ip ?: name}:$port"
  val running = AtomicBoolean(true)
  val headless = console || GraphicsEnvironment.isHeadless()
  var panel: PairingPanel? = null
  if (!headless) {
    SwingUtilities.invokeAndWait {
      panel = PairingPanel(name, endpoint, server)
      JFrame("Symbiotic · Devices").apply {
        defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
        addWindowListener(object : WindowAdapter() {
          override fun windowClosed(event: WindowEvent) {
            running.set(false)
            server.closePairing()
          }
        })
        contentPane = panel
        pack()
        minimumSize = size
        setLocationByPlatform(true)
        isVisible = true
      }
    }
  }

  var lastPin: PeerServer.Pin? = null
  server.openPairing()
  val socket = try {
    DatagramSocket().apply { broadcast = target == null }
  } catch (_: IOException) {
    null
  }
  try {
    while (running.get()) {
      val pin = server.refreshPin()
      var visible = false
      if (pin != null && socket != null) {
        for (destination in destinations) {
          try {
            PeerDiscovery.advertise(socket, name, port, destination)
            visible = true
          } catch (_: IOException) {
            // Other interfaces and manual IP entry can still work.
          }
        }
      }
      if (headless) {
        if (pin == null) {
          val device = server.pairedDevice()
          println(if (device != null) "Paired with ${device.name}" else "Pairing locked. Restart with --pair to try again.")
          return
        }
        if (pin !== lastPin) println("Pair $name ($endpoint) · Code: ${pin.digits}")
        if (pin !== lastPin && !visible) println("Discovery unavailable. Enter the address manually.")
      } else {
        val devices = server.pairedDevices()
        SwingUtilities.invokeLater { panel?.render(pin, devices, visible) }
      }
      lastPin = pin
      Thread.sleep(1000)
    }
  } finally {
    socket?.close()
    server.closePairing()
  }
}

internal class PairingPanel(private val host: String, private val address: String, private val server: PeerServer) : JPanel() {
  private val secondary = Color(0xb0b3b8)
  private val timer = label("", 13, secondary)
  private var previous: PeerServer.Pin? = null
  private var paired = emptyList<PeerServer.PairedDevice>()
  private var advertising: Boolean? = null

  init {
    background = Color(0x242526)
    border = BorderFactory.createEmptyBorder(24, 28, 24, 28)
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    preferredSize = Dimension(410, 360)
  }

  fun render(pin: PeerServer.Pin?, devices: List<PeerServer.PairedDevice>, visible: Boolean) {
    if (pin != null) {
      val seconds = ((pin.expiresAtMs - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)
      timer.text = "New code in %d:%02d".format(seconds / 60, seconds % 60)
    }
    if (pin === previous && devices == paired && advertising == visible) return
    previous = pin
    paired = devices
    advertising = visible
    removeAll()
    add(label(if (pin != null) "Pair a phone" else "Devices", 20, bold = true))
    add(Box.createVerticalGlue())
    if (pin != null) {
      add(label(host, 17, bold = true))
      add(label(address, 14, secondary))
      gap(18)
      add(label("Enter this code in Symbiotic on your phone", 15))
      gap(12)
      add(JPanel(GridLayout(1, 4, 12, 0)).apply {
        isOpaque = false
        maximumSize = Dimension(320, 86)
        preferredSize = maximumSize
        pin.digits.forEach { add(Digit(it)) }
      })
      gap(12)
      add(timer)
      gap(16)
      add(label(if (visible) "On the same Wi-Fi, select this Mac in Hosts." else "Use the IP address above to connect manually.", 13, secondary))
      gap(12)
      add(action("Devices") { server.closePairing() })
    } else {
      if (devices.isEmpty()) {
        add(label("Pairing closed", 17))
      } else {
        val list = JPanel().apply {
          layout = BoxLayout(this, BoxLayout.Y_AXIS)
          isOpaque = false
        }
        devices.forEach { device ->
          list.add(JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            maximumSize = Dimension(340, 68)
            add(JPanel().apply {
              layout = BoxLayout(this, BoxLayout.Y_AXIS)
              isOpaque = false
              add(label(device.name, 16, bold = true))
              add(label("●  Paired · ${device.fingerprint.short}", 13, Color(0x68d89b)))
            })
            add(Box.createHorizontalGlue())
            add(action("Forget") {
              try {
                server.unpair(device.fingerprint)
              } catch (e: IOException) {
                JOptionPane.showMessageDialog(this, e.message)
              }
            })
          })
        }
        add(JScrollPane(list).apply {
          border = null
          isOpaque = false
          viewport.isOpaque = false
          preferredSize = Dimension(350, 190)
          horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        })
      }
      gap(12)
      add(action("Pair a phone") { server.openPairing() })
    }
    add(Box.createVerticalGlue())
    revalidate()
    repaint()
  }

  private fun gap(height: Int) = add(Box.createVerticalStrut(height))

  private fun label(value: String, size: Int, color: Color = Color(0xe4e6eb), bold: Boolean = false) =
    JLabel().apply {
      putClientProperty("html.disable", true)
      text = value
      alignmentX = Component.CENTER_ALIGNMENT
      font = Font(Font.SANS_SERIF, if (bold) Font.BOLD else Font.PLAIN, size)
      foreground = color
    }

  private fun action(title: String, perform: () -> Unit) = JButton(title).apply {
    alignmentX = Component.CENTER_ALIGNMENT
    addActionListener { perform() }
  }

  private class Digit(value: Char) : JLabel(value.toString(), CENTER) {
    init {
      foreground = Color(0xe4e6eb)
      font = Font(Font.SANS_SERIF, Font.PLAIN, 60)
    }

    override fun paintComponent(g: Graphics) {
      (g as Graphics2D).setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g.color = Color(0x18191a)
      g.fillRoundRect(0, 0, width, height, 16, 16)
      super.paintComponent(g)
    }
  }
}
