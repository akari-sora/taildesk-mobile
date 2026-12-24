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

    /**
     * Wi-Fi 或有線網路上的 IPv4 位址，Direct 模式連區網主機時補給原生那邊當候選位址。
     * 沒有這樣的網路就回 null。只讀系統已經知道的位址，不對外送任何東西。
     */
    fun findLanIpv4(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val lp = cm.getLinkProperties(network) ?: continue
            for (la in lp.linkAddresses) {
                val addr = la.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    return addr.hostAddress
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

    /**
     * 這種編碼的解碼器最大能接多寬多高。看的是 `AMediaCodec_createDecoderByType` 會挑到的那一個：
     * 清單裡第一個支援這種編碼的。
     */
    fun queryDecoderLimit(hevc: Boolean): PixelSize? {
        val type = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { info -> !info.isEncoder && info.supportedTypes.any { it.equals(type, true) } }
        val video = decoder?.getCapabilitiesForType(type)?.videoCapabilities ?: return null
        return PixelSize(video.supportedWidths.upper, video.supportedHeights.upper)
    }

    fun runFullProbe(context: Context): ProbeReport = ProbeReport(
        vpnTailscaleIp = findTailscaleVpnIpv4(context),
        // 原生那邊配置字串失敗時會回 null
        rustIfaddrsJson = NativeBridge.probeInterfacesJson() ?: "[]",
        maxHardwareHevcLevelId = queryHardwareHevcLevelId()
    )
}
