import Foundation
import CryptoKit
import Network
import Security

/// The pairing pin is SHA-256 of the exact leaf DER, not its public key or a CA.
/// The system SSL server policy must also accept the literal target IP.
enum PCTrust {
    static func accepts(_ trust: SecTrust, for link: PCLink) -> Bool {
        let policy = SecPolicyCreateSSL(true, link.host as CFString)
        guard SecTrustSetNetworkFetchAllowed(trust, false) == errSecSuccess,
              SecTrustSetPolicies(trust, policy) == errSecSuccess,
              let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              let leaf = chain.first else { return false }
        let hash = SHA256.hash(data: SecCertificateCopyData(leaf) as Data)
            .map { String(format: "%02x", $0) }.joined()
        guard hash == link.fingerprint,
              SecTrustSetAnchorCertificates(trust, [leaf] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess else { return false }
        return SecTrustEvaluateWithError(trust, nil)
    }
}

/// One fresh connection per operation. All mutable fields, including cancellation,
/// are confined to queue. The only send site is guarded by verified TLS and sent.
final class PCChannel: @unchecked Sendable {
    private let queue = DispatchQueue(label: "site.litzs.mac.pc1")
    private let link: PCLink
    private let command: PCCommand
    private var connection: NWConnection?
    private var completion: CheckedContinuation<PCStatus, Error>?
    private var timer: DispatchWorkItem?
    private var response = PCResponse()
    private var verified = false
    private var cancelled = false
    private var sent = false

    private init(_ link: PCLink, _ command: PCCommand) {
        self.link = link
        self.command = command
    }

    static func request(_ link: PCLink, _ command: PCCommand) async throws -> PCStatus {
        try await PCChannel(link, command).execute()
    }

    private func execute() async throws -> PCStatus {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { waiter in
                queue.async { self.begin(waiter) }
            }
        } onCancel: {
            self.queue.async {
                self.cancelled = true
                self.finish(.failure(CancellationError()))
            }
        }
    }

    private func begin(_ waiter: CheckedContinuation<PCStatus, Error>) {
        guard !cancelled else { waiter.resume(throwing: CancellationError()); return }
        guard let ip = IPv4Address(link.host), let port = NWEndpoint.Port(String(PCLink.port)) else {
            waiter.resume(throwing: PCProblem.invalidLink)
            return
        }
        completion = waiter
        let tls = NWProtocolTLS.Options()
        let security = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(security, .TLSv12)
        sec_protocol_options_set_tls_resumption_enabled(security, false)
        sec_protocol_options_set_verify_block(security, { [weak self] _, peer, accept in
            guard let self, self.completion != nil else { accept(false); return }
            let trust = sec_trust_copy_ref(peer).takeRetainedValue()
            self.verified = PCTrust.accepts(trust, for: self.link)
            accept(self.verified)
            if !self.verified { self.finish(.failure(PCProblem.certificate)) }
        }, queue)
        let parameters = NWParameters(tls: tls, tcp: NWProtocolTCP.Options())
        parameters.preferNoProxies = true
        let channel = NWConnection(host: .ipv4(ip), port: port, using: parameters)
        connection = channel
        channel.stateUpdateHandler = { state in
            guard self.completion != nil else { return }
            switch state {
            case .ready:
                guard self.verified else { self.finish(.failure(PCProblem.certificate)); return }
                guard !self.sent else { return }
                self.sent = true
                channel.send(content: self.link.request(self.command), completion: .contentProcessed { error in
                    if error != nil { self.finish(.failure(PCProblem.offline)) }
                    else { self.receive() }
                })
            case .waiting, .failed, .cancelled: self.finish(.failure(PCProblem.offline))
            default: break
            }
        }
        let deadline = DispatchWorkItem { [weak self] in self?.finish(.failure(PCProblem.timeout)) }
        timer = deadline
        queue.asyncAfter(deadline: .now() + .seconds(command.timeout), execute: deadline)
        channel.start(queue: queue)
    }

    private func receive() {
        guard completion != nil else { return }
        connection?.receive(minimumIncompleteLength: 1, maximumLength: 4096) { bytes, _, end, error in
            guard self.completion != nil else { return }
            do {
                if let bytes, let status = try self.response.append(bytes, for: self.command) {
                    self.finish(.success(status))
                } else if end || error != nil {
                    self.finish(.failure(PCProblem.offline))
                } else { self.receive() }
            } catch { self.finish(.failure(error)) }
        }
    }

    /// Transport errors after dispatch cannot prove that the computer did nothing.
    static func report(_ issue: PCProblem, for command: PCCommand, sent: Bool) -> PCProblem {
        // Only a 409 rolled_back confirms the previous mode. A 502 failed after
        // a Bettbox write leaves both the change and its rollback uncertain.
        if sent, issue == .failed, command == .system || command == .tun {
            return .modeUnconfirmed
        }
        if sent, command != .status, [PCProblem.timeout, .offline, .invalidReply].contains(issue) {
            return .unconfirmed
        }
        return issue
    }

    private func finish(_ result: Result<PCStatus, Error>) {
        guard let waiter = completion else { return }
        completion = nil
        timer?.cancel()
        timer = nil
        connection?.stateUpdateHandler = nil
        connection?.cancel()
        connection = nil
        if case .failure(let error) = result, let issue = error as? PCProblem {
            waiter.resume(throwing: Self.report(issue, for: command, sent: sent))
        } else {
            waiter.resume(with: result)
        }
    }
}
