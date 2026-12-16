import Foundation

/// A response is allowed to reach the views only if its session and request are still current.
struct Session {
    private(set) var report: Report?
    private(set) var receivedAt: Date?
    private(set) var error: DesktopError?
    private(set) var ticket: UUID?

    mutating func start() -> UUID {
        let value = UUID()
        ticket = value
        return value
    }

    mutating func stop() { ticket = nil }

    @discardableResult
    mutating func finish(_ id: UUID, _ value: Result<Report, DesktopError>, at date: Date) -> Bool {
        guard ticket == id else { return false }
        ticket = nil
        switch value {
        case .success(let report):
            self.report = report
            receivedAt = date
            error = nil
        case .failure(let issue):
            error = issue
            if issue == .unauthorized {
                report = nil
                receivedAt = nil
            }
        }
        return true
    }

    func isRecent(at now: Date, interval: Int) -> Bool {
        guard error == nil, let receivedAt, let report else { return false }
        let age = max(90, TimeInterval(interval) * 1.5)
        return (-90...age).contains(now.timeIntervalSince(receivedAt))
            && (-90...age).contains(now.timeIntervalSince(report.generatedAt))
    }
}
