package com.bigsend.app.extras

/** Plain-language help when a Wi-Fi Direct / hotspot connection fails. Phones differ a lot; each step says what to do and why. */
object WifiDirectGuide {
    enum class Problem { NOT_FOUND, TIMEOUT, REFUSED, PERMISSION, UNSUPPORTED, DROPPED }

    class Help(val headline: String, val steps: List<String>, val fallback: String)

    private const val FALLBACK = "If it still won't connect: join the same Wi-Fi on both devices, or switch on one device's hotspot and join it from the other. Both always work."

    fun help(p: Problem): Help = when (p) {
        Problem.NOT_FOUND -> Help("The other device wasn't found.", listOf(
            "Keep both screens on and close together (within 2 metres).",
            "Check Wi-Fi is switched on on both devices. Airplane mode must be off.",
            "On the receiving device, open Receive first, then start Send on the other."), FALLBACK)
        Problem.TIMEOUT -> Help("It took too long to connect.", listOf(
            "Move the devices closer and try once more.",
            "Turn Wi-Fi off and on again on both devices.",
            "Close other apps that use Wi-Fi Direct or Hotspot (screen mirroring, other sharing apps)."), FALLBACK)
        Problem.REFUSED -> Help("The connection request was declined.", listOf(
            "Look for a pop-up asking to accept the connection, on either device, and tap Accept.",
            "Check the 4-digit check code is the same on both screens before you accept."), FALLBACK)
        Problem.PERMISSION -> Help("BigSend needs a permission to find nearby devices.", listOf(
            "Open the phone's Settings, then Apps, then BigSend, then Permissions.",
            "Allow Nearby devices (or Location on older Android). BigSend does not collect or send your location."), FALLBACK)
        Problem.UNSUPPORTED -> Help("This phone can't use a direct connection.", listOf(
            "That is normal on some phones. Use the same Wi-Fi, or a hotspot, instead."), FALLBACK)
        Problem.DROPPED -> Help("The connection was lost part-way.", listOf(
            "Nothing is lost. Tap Retry and the transfer continues where it stopped.",
            "Keep both devices awake and close together until it finishes."), FALLBACK)
    }
}
