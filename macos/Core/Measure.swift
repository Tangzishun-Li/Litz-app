import Darwin
import Foundation

struct MacSample: Equatable, Codable {
    var cpu: Double?
    var memory: Double?
    var incoming: Double?
    var outgoing: Double?
}

struct ByteCounts: Equatable {
    let received: UInt32
    let sent: UInt32
}

struct Counters {
    let time: TimeInterval
    let ticks: [UInt32]
    let links: [String: ByteCounts]
    let memoryPercent: Double?

    func measured(since prior: Counters?) -> MacSample {
        var sample = MacSample(memory: memoryPercent)
        guard let prior else { return sample }
        let interval = time - prior.time
        guard interval >= 0.2, interval <= 65 else { return sample }
        if ticks.count == 4 && prior.ticks.count == 4 {
            let change = zip(ticks, prior.ticks).map { Double($0.0 &- $0.1) }
            let total = change.reduce(0, +)
            if total > 0 { sample.cpu = 100 * (1 - change[2] / total) }
        }
        var down = 0.0, up = 0.0, count = 0
        for (name, current) in links {
            guard let prev = prior.links[name] else { continue }
            down += Double(current.received &- prev.received)
            up += Double(current.sent &- prev.sent)
            count += 1
        }
        if count > 0 {
            sample.incoming = down / interval
            sample.outgoing = up / interval
        }
        return sample
    }

    static func read() -> Counters {
        let host = mach_host_self()
        defer { mach_port_deallocate(mach_task_self_, host) }
        var cpu = host_cpu_load_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout.size(ofValue: cpu) / MemoryLayout<integer_t>.size)
        let capacity = Int(count)
        let ok = withUnsafeMutablePointer(to: &cpu) { info in
            info.withMemoryRebound(to: integer_t.self, capacity: capacity) {
                host_statistics(host, HOST_CPU_LOAD_INFO, $0, &count)
            }
        }
        var vm = vm_statistics64_data_t()
        var vmCount = mach_msg_type_number_t(MemoryLayout.size(ofValue: vm) / MemoryLayout<integer_t>.size)
        let vmCapacity = Int(vmCount)
        let vmOK = withUnsafeMutablePointer(to: &vm) { info in
            info.withMemoryRebound(to: integer_t.self, capacity: vmCapacity) {
                host_statistics64(host, HOST_VM_INFO64, $0, &vmCount)
            }
        }
        let physical = Double(ProcessInfo.processInfo.physicalMemory)
        let pages = Double(vm.active_count) + Double(vm.wire_count) + Double(vm.compressor_page_count)
        let memory: Double? = vmOK == KERN_SUCCESS && physical > 0
            ? min(100, 100 * pages * Double(getpagesize()) / physical) : nil
        let ticks = cpu.cpu_ticks
        return Counters(time: ProcessInfo.processInfo.systemUptime,
                        ticks: ok == KERN_SUCCESS ? [ticks.0, ticks.1, ticks.2, ticks.3] : [],
                        links: activeLinks(), memoryPercent: memory)
    }

    // Physical Ethernet/Wi-Fi counters avoid including the same packets on en* and utun*.
    private static func activeLinks() -> [String: ByteCounts] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0 else { return [:] }
        defer { freeifaddrs(head) }
        var links: [String: ByteCounts] = [:]
        var next = head
        while let item = next?.pointee {
            next = item.ifa_next
            guard let address = item.ifa_addr, Int32(address.pointee.sa_family) == AF_LINK,
                  (item.ifa_flags & UInt32(IFF_UP)) != 0, let data = item.ifa_data else { continue }
            let name = String(cString: item.ifa_name)
            guard name.hasPrefix("en") else { continue }
            let info = data.assumingMemoryBound(to: if_data.self).pointee
            links[name] = ByteCounts(received: UInt32(truncatingIfNeeded: info.ifi_ibytes),
                                     sent: UInt32(truncatingIfNeeded: info.ifi_obytes))
        }
        return links
    }
}

struct Trace {
    private(set) var samples: [Double?] = []
    private(set) var last: Date?

    mutating func add(_ value: Double?, at time: Date, maxGap: TimeInterval = 30) {
        if let last {
            guard time > last else { return }
            if time.timeIntervalSince(last) > maxGap { samples.append(nil) }
        }
        last = time
        samples.append(value)
        if samples.count > 50 { samples.removeFirst(samples.count - 50) }
    }
}
