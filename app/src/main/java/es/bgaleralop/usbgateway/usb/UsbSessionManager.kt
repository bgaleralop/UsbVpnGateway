package es.bgaleralop.usbgateway.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Singleton encargado de retener la sesión de hardware activa, validar los endpoints de
 * transferencia masiva (bulk endpoints) y gestionar los permisos de USB Host.
 */
object UsbSessionManager {
    private val TAG = "USBGATEWAY-USBMANAGER"
    private val _connectionState = MutableStateFlow<String>("Desconectado")
    val connectionState = _connectionState.asStateFlow()

    var activeDevice: UsbDevice? = null
        private set
    var usbConnection: UsbDeviceConnection? = null
        private set
    var bulkInEndpoint: UsbEndpoint? = null
        private set
    var bulkOutEndPoint: UsbEndpoint? = null
        private set

    private var usbInterface: UsbInterface? = null

    /**
     * Conecta con el dispositivo USB especificado.
     *
     * @param usbManager Objeto UsbManager de Android.
     * @param device Dispositivo USB a conectar.
     *
     * @return True si la conexión fue exitosa, false en caso contrario.
     */
    fun bindDevice(usbManager: UsbManager, device: UsbDevice): Boolean {
        Log.i(TAG, "Launching USB Connection in ${device.deviceName}")

        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            //Buscamos interfaz de comunicación de red o CDC/Vendor specifica
            var tempIn: UsbEndpoint? = null
            var tempOut: UsbEndpoint? = null

            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) {
                        tempIn = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        tempOut = ep
                    }
                }
            }

            if (tempIn != null && tempOut != null) {
                val connection = usbManager.openDevice(device)
                if (connection != null && connection.claimInterface(intf, true)) {
                    activeDevice = device
                    usbConnection = connection
                    usbInterface = intf
                    bulkInEndpoint = tempIn
                    bulkOutEndPoint = tempOut
                    _connectionState.value =
                        "Conectado a ${device.deviceName} (${device.vendorId}:${device.productId})"
                    Log.i(TAG, "USB Connection Established")
                    return true
                }
            }
        }
        _connectionState.value = "Error: Endpoints USB no compatibles"

        Log.w(TAG, "Cannot establish USB Connection")
        return false
    }

    /**
     * Cierra la sesión actual de USB.
     */
    fun closeSession() {

        try {
            usbInterface?.let { intf ->
                usbConnection?.releaseInterface(intf)
            }
            usbConnection?.close()
            Log.i(TAG, "Connection Closed")
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "Error Closing Connection: ${e.printStackTrace()}")
        } finally {
            activeDevice = null
            usbConnection = null
            bulkInEndpoint = null
            bulkOutEndPoint = null
            usbInterface = null
            _connectionState.value = "Desconectado"
            Log.i(TAG, "USB Connection Closed")
        }
    }
}