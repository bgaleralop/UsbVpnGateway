package es.bgaleralop.usbgateway.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import es.bgaleralop.usbgateway.MainActivity
import es.bgaleralop.usbgateway.R
import es.bgaleralop.usbgateway.network.UsbEthernetBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Configura la interfaz virtual TUN de red y coordina el ciclo de vida del puente USB.
 */
class GatewayVpnService : VpnService() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var vpnInterface: ParcelFileDescriptor? = null
    private var ethernetBridge: UsbEthernetBridge? = null

    private val TAG = "USBGATEWAY-VPNSERVICE"

    companion object {
        const val ACTION_START_GATEWAY = "es.bgaleralop.usbgateway.START_GATEWAY"
        const val ACTION_STOP_GATEWAY = "es.bgaleralop.usbgateway.STOP_GATEWAY"
        const val EXTRA_STATIC_IP = "extra_static_ip"
        private const val NOTIFICATION_CHANNEL_ID = "usb_gateway_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DEFAULT_IP = "192.168.1.2"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_GATEWAY -> {
                Log.i(TAG, "ACTION_START_GATEWAY")
                val staticIp = intent.getStringExtra(EXTRA_STATIC_IP) ?: DEFAULT_IP
                startForeground(NOTIFICATION_ID, createNotification())
                startVpnTunnel(staticIp)
            }

            ACTION_STOP_GATEWAY -> {
                Log.i(TAG, "ACTION_STOP_GATEWAY")
                stopGateway()
            }
        }

        return START_STICKY
    }

    /**
     * Inicia el Tunel VPN.
     *
     * @param staticIp Dirección IP estática del dispositivo.
     */
    private fun startVpnTunnel(staticIp: String) {
        try {
            val builder = Builder().apply {
                setSession("Usb Gateway")
                addAddress(staticIp, 24) // Máscara de subred /24
                addRoute("224.0.0.0", 4) // Enrutar tod el tráfico Multicast hacia el tunel
                addRoute("0.0.0.0", 0) // Enrutar tráfico general de la pasarela
                setMtu(1500)
            }

            vpnInterface = builder.establish()

            vpnInterface?.let { pfd ->
                ethernetBridge = UsbEthernetBridge(pfd)
                serviceScope.launch {
                    ethernetBridge?.startBridge()
                }
            }
            Log.i(TAG, "VPN Tunnel Started")
        } catch (e: Exception) {
            e.printStackTrace()
            stopSelf()
            Log.e(TAG, "Error al iniciar el VPN Tunnel: ${e.message}")
        }
    }

    /**
     * Detiene el Tunel VPN.
     */
    private fun stopGateway() {
        serviceScope.launch {
            ethernetBridge?.stopBridge()
            vpnInterface?.close()
        }

        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.i(TAG, "VPN Tunnel Stopped")
    }

    /**
     * Crea la notificación del servicio.
     */
    private fun createNotification(): Notification {
        Log.i(TAG, "createNotification")
        val channelName = "Usb Gateway Service"
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            channelName,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Canal activo para pasarela de red"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)

        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Usb Gateway Activo")
            .setContentText("Pasarela Usb Ethernet Enlazada")
            .setSmallIcon(R.drawable.ic_launcher_foreground) // Icono del sistema representativo
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopGateway()
        super.onDestroy()
    }
}