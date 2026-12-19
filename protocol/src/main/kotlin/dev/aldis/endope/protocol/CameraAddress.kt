package dev.aldis.endope.protocol

/**
 * Where the scope listens. The defaults are the real camera; tests point [host] and the ports at a loopback fake.
 *
 * @property host IPv4 address of the camera, hard-coded to 192.168.1.1 in the Suear app.
 * @property infoPort UDP port for the info commands (devinfo, LED).
 * @property videoPort UDP port for the video commands (open video).
 * @property statusPort UDP port on the client that the camera pushes status to.
 */
public data class CameraAddress(
    val host: String = "192.168.1.1",
    val infoPort: Int = PORT_INFO,
    val videoPort: Int = PORT_VIDEO,
    val statusPort: Int = PORT_STATUS,
)
