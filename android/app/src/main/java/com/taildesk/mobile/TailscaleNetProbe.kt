package com.taildesk.mobile

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

object TailscaleNetProbe {
    data class ProbeReport(
        val vpnTailscaleIp: String?,
        val rustIfaddrsJson: String,
        val maxHardwareHevcLevelId: Int // 0 = 無硬體 HEVC, 153 = Level 5.1, 156 = Level 5.2
    )

    /** 透過 Android ConnectivityManager 讀取 Tailscale VPN tun 介面上的 100.64.0.0/10 IPv4 */
    fun findTailscaleVpnIpv4(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(network) ?: continue
            for (la in lp.linkAddresses) {
                val addr = la.address
                if (addr is Inet4Address) {
                    val b = addr.address
                    val b0 = b[0].toInt() and 0xFF
                    val b1 = b[1].toInt() and 0xFF
                    if (b0 == 100 && (b1 and 0xC0) == 64) {
                        return addr.hostAddress
                    }
                }
            }
        }
        return null
    }

    /** 掃描硬體 HEVC 解碼器（排除 c2.android.* 軟解）並對照 TailRemote 合法 level_id */
    fun queryHardwareHevcLevelId(): Int {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        var bestLevel = 0
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val name = info.name.lowercase()
            if (name.startsWith("c2.android.") || name.startsWith("omx.google.")) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }) continue

            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            for (pl in caps.profileLevels) {
                val mapped = when {
                    pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52 -> 156
                    pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51 -> 153
                    pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5 -> 150
                    pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41 -> 123
                    pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4 -> 120
                    else -> 93
                }
                if (mapped > bestLevel) bestLevel = mapped
            }
        }
        return bestLevel
    }

    fun runFullProbe(context: Context): ProbeReport = ProbeReport(
        vpnTailscaleIp = findTailscaleVpnIpv4(context),
        rustIfaddrsJson = NativeBridge.probeInterfacesJson(),
        maxHardwareHevcLevelId = queryHardwareHevcLevelId()
    )
}
