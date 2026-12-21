package dev.drivesync.app.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

class MdnsAdvertiser(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.RegistrationListener? = null

    fun start(port: Int, deviceUuid: String, deviceName: String) {
        stop()
        val info = NsdServiceInfo().apply {
            serviceName = "DriveSync-${deviceName.take(24)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("id", deviceUuid)
            setAttribute("name", deviceName)
            setAttribute("ver", "1")
        }
        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        listener = regListener
        runCatching {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)
        }
    }

    fun stop() {
        val current = listener ?: return
        listener = null
        runCatching { nsdManager.unregisterService(current) }
    }

    companion object {
        const val SERVICE_TYPE = "_drivesync._tcp."
    }
}
