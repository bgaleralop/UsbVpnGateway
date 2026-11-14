package es.bgaleralop.usbgateway.network

import android.os.ParcelFileDescriptor
import android.util.Log
import es.bgaleralop.usbgateway.usb.UsbSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Realiza la conversión bidireccional entre paquetes IP (Capa 3 leídos de la interfaz TUN)
 * y tramas Ethernet (Capa 2 inyectadas por USB hacia el medio externo), aplicando el cálculo de
 * MACs Multicast según RFC 1112 y optimizando memoria mediante búferes estáticos (Zero-Allocation).
 */
@OptIn(ExperimentalAtomicApi::class)
class UsbEthernetBridge(
    private val tunParcelFileDescriptor: ParcelFileDescriptor
) {
    private val TAG = "USBGATEWAY-BRIDGE"
    private val isRunning = AtomicBoolean(false)
    private val inputStream = FileInputStream(tunParcelFileDescriptor.fileDescriptor)
    private val outputStream = FileOutputStream(tunParcelFileDescriptor.fileDescriptor)

    companion object {
        /** Tamaño de la cabecera Ethernet (14 bytes) */
        private const val ETHERNET_HEAD_SIZE = 14

        /** Tamaño del búfer de lectura/escritura (2048 bytes) */
        private const val MTU_BUFFER_SIZE = 2048
        // Dirección MAC origen simulada para el nodo táctico (Ej: E7:EE:03:01:02:03)
        /** Dirección MAC origen simulada para el nodo táctico */
        private val SOURCE_MAC = byteArrayOf(
            0xE7.toByte(),
            0xEE.toByte(),
            0x03.toByte(),
            0x01.toByte(),
            0x02.toByte(),
            0x03.toByte()
        )
        // Dirección MAC Broadcast Ethernet por defecto
        /** Dirección MAC Broadcast Ethernet por defecto */
        private val BROADCAST_MAC = byteArrayOf(
            0xFF.toByte(),
            0xFF.toByte(),
            0xFF.toByte(),
            0xFF.toByte(),
            0xFF.toByte(),
            0xFF.toByte()
        )
    }

    /**
     * Inicia el puente USB(Ethernet)-TUN
     */
    suspend fun startBridge() {
        isRunning.store(true)
        // Lanzamos hilos concurrentes para lectura/escritura bidireccional en Dispatchers.IO
        coroutineScope {
            Log.i(TAG, "Bridge Started")
            launchTunnelToUsb()
            launchUsbToTunnel()
        }
    }

    /**
     * Detiene el puente USB(Ethernet)-TUN
     */
    fun stopBridge() {
        isRunning.store(false)
        try {
            tunParcelFileDescriptor.close()
            Log.i(TAG, "Bridge Stopped")
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "Problem Stopping Bridge: ${e.message}")
        }
    }

    /**
     * Envía paquetes IP desde la interfaz TUN hacia el dispositivo USB.
     */
    private fun CoroutineScope.launchTunnelToUsb() = launch(Dispatchers.IO) {
        Log.i(TAG, "Launching Tunnel to Usb")
        val buffer = ByteArray(MTU_BUFFER_SIZE)
        val connection = UsbSessionManager.usbConnection
        val outEndpoint = UsbSessionManager.bulkOutEndPoint

        if (connection == null || outEndpoint == null) {
            Log.w(
                TAG,
                "Cannot establish connection Tun-Usb: connection = $connection and outEndpoint = $outEndpoint"
            )
            return@launch
        }

        while (isRunning.load() && isActive) {
            try {
                val length = inputStream.read(buffer)
                if (length > 0) {
                    //Procesamiento de Capa 3 a Capa 2 (Encapsulación Ethernet)
                    val ethernetFrame = encapsulateIpPacketToEthernet(buffer, length)
                    // Transferencia masiva física por USB hacia el dispositivo externo
                    connection.bulkTransfer(outEndpoint, ethernetFrame, ethernetFrame.size, 1000)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error processing outcoming data: ${e.printStackTrace()}")
                if (!isRunning.load()) break
                e.printStackTrace()
            }
        }
    }

    /**
     * Envía paquetes IP desde el dispositivo USB hacia la interfaz TUN.
     */
    private fun CoroutineScope.launchUsbToTunnel() = launch(Dispatchers.IO) {
        Log.i(TAG, "Launching Usb to Tunnel")
        val buffer = ByteArray(MTU_BUFFER_SIZE)
        val connection = UsbSessionManager.usbConnection
        val inEndpoint = UsbSessionManager.bulkInEndpoint

        if (connection == null || inEndpoint == null) {
            Log.w(
                TAG,
                "Cannot establish connection Usb-Tun: connection = $connection and inEndpoint = $inEndpoint"
            )
            return@launch
        }

        while (isRunning.load() && isActive) {
            try {
                val transferLength = connection.bulkTransfer(inEndpoint, buffer, buffer.size, 1000)
                if (transferLength > 14) {
                    //Desencapsulación: Omitimos la cabecera ethernet (14b) y enviamos el paquete Ip puro por el tunel
                    val ipPacketLength = transferLength - ETHERNET_HEAD_SIZE
                    outputStream.write(buffer, ETHERNET_HEAD_SIZE, ipPacketLength)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error processing incoming data: ${e.printStackTrace()}")
                if (!isRunning.load()) break
                e.printStackTrace()
            }
        }
    }

    /**
     * Encapsula un paquete IP en una trama Ethernet.
     *
     * @param ipPacket el paquete IP a encapsular.
     * @param length la longitud del paquete IP.
     *
     * @return la trama Ethernet encapsulada.
     */
    private fun encapsulateIpPacketToEthernet(ipPacket: ByteArray, length: Int): ByteArray {
        /*
        * Estructura de Trama Ethernet II:
        * [Destination MAC] -> 6 bytes
        * [Source MAC] -> 6 bytes
        * [EtherType] -> 2 bytes
        * [Payload] -> N bytes
        */
        val frameSize = ETHERNET_HEAD_SIZE + length
        val frame = ByteArray(frameSize)
        val destMac = resolveDestinationMac(ipPacket, length)

        Log.i(TAG, "Encapsulated packet to destMac: ${destMac.contentToString()}")

        // Copiar MAC Destino
        System.arraycopy(destMac, 0, frame, 0, 6)
        // Copiar MAC Origen
        System.arraycopy(SOURCE_MAC, 0, frame, 6, 6)

        // EtherType para IPv4 (0x0800)
        frame[12] = 0x08
        frame[13] = 0x00

        // Copiar Paquete IP (Payload)
        System.arraycopy(ipPacket, 0, frame, 14, length)

        return frame
    }

    /**
     * Resuelve la dirección MAC de destino desde el paquete IP.
     *
     * @param packet la trama del paquete.
     * @param length la longitud del paquete
     *
     * @return la dirección MAC de destino.
     */
    private fun resolveDestinationMac(packet: ByteArray, length: Int): ByteArray {
        if (length < 20) return BROADCAST_MAC
        //Version IP y longitud de cabecera en el primer byte (IHL)
        val versionAndIhl = packet[0].toInt()
        val ihl = (versionAndIhl and 0x0F) * 4
        if (length < ihl + 16) return BROADCAST_MAC

        //Extraer Dirección IP Destino (Bytes 16 al 19 en cabecera IPv4)
        // Los extraemos por cada uno de los 4 octetos de la ip
        val destIP1 = packet[ihl + 12].toInt() and 0xFF
        val destIp2 = packet[ihl + 13].toInt() and 0xFF
        val destIp3 = packet[ihl + 14].toInt() and 0xFF
        val destIp4 = packet[ihl + 15].toInt() and 0xFF

        // Comprobar si es tráfico Multicast IPv4 Clase D (224.0.0.0 a 239.255.255.255)
        if (destIP1 in 224..239) {
            // Mapeo Multicast MAC según RFC 1112:
            // 01:00:5E [23 bits inferiores de la IP Multicast]
            return byteArrayOf(
                0x01.toByte(), 0x00.toByte(), 0x5E.toByte(),
                (destIp2 and 0x7F).toByte(), // Se descarta el bit mas significativo del segundo octeto
                destIp3.toByte(),
                destIp4.toByte()
            )
        }

        // Para tráfico unicast/braodcast general de red
        return BROADCAST_MAC
    }
}