import Foundation

struct TailscaleNetProbe {
    static func probeInterfacesJson() -> String {
        guard let ptr = tr_probe_interfaces_json() else { return "[]" }
        defer { tr_free_string(ptr) }
        return String(cString: ptr)
    }

    static func firstTailscaleIpv4() -> String? {
        guard let data = probeInterfacesJson().data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return nil
        }
        for item in arr where (item["is_tailscale"] as? Bool) == true {
            if let ip = item["ip"] as? String, ip.contains(".") {
                return ip
            }
        }
        return nil
    }
}
