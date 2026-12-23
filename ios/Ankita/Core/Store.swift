import Foundation
import Security

/// The sign-in tokens, kept in the phone's Keychain: only on this phone, never in a backup, never in a log.
protocol SessionStore: AnyObject {
    var session: Session? { get set }
    var workerId: String? { get set }
}

final class KeychainStore: SessionStore {
    private let service: String
    private var cached: [String: Data?] = [:]
    private let lock = NSLock()

    init(service: String = "support.ankita.session") {
        self.service = service
        // The Keychain outlives a deleted app. On a shared or second-hand phone the next person must not open the last person's record.
        let key = "installed." + service
        if !UserDefaults.standard.bool(forKey: key) {
            write("session", nil)
            write("worker", nil)
            UserDefaults.standard.set(true, forKey: key)
        }
    }

    var session: Session? {
        get { read("session").flatMap { try? JSONDecoder().decode(Session.self, from: $0) } }
        set { write("session", newValue.flatMap { try? JSONEncoder().encode($0) }) }
    }

    var workerId: String? {
        get { read("worker").flatMap { String(data: $0, encoding: .utf8) } }
        set { write("worker", newValue.map { Data($0.utf8) }) }
    }

    private func query(_ name: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name]
    }

    private func read(_ name: String) -> Data? {
        lock.lock(); defer { lock.unlock() }
        if let known = cached[name] { return known }
        var q = query(name)
        q[kSecReturnData as String] = true
        var out: CFTypeRef?
        let data = SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess ? out as? Data : nil
        cached[name] = .some(data)
        return data
    }

    private func write(_ name: String, _ data: Data?) {
        lock.lock(); defer { lock.unlock() }
        cached[name] = .some(data)
        SecItemDelete(query(name) as CFDictionary)
        guard let data else { return }
        var q = query(name)
        q[kSecValueData as String] = data
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(q as CFDictionary, nil)
    }
}

final class MemoryStore: SessionStore {
    var session: Session?
    var workerId: String?
}

/// The last good answer to each question, so the app opens without signal. Files the phone keeps locked while it is locked, left out of backups.
final class AnswerCache {
    struct Entry: Codable {
        var etag: String?
        var body: Data
    }

    private let folder: URL
    private let lock = NSLock()

    init(folder: URL? = nil) {
        self.folder = folder ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("answers", isDirectory: true)
    }

    private func file(_ key: String) -> URL {
        folder.appendingPathComponent(key.map { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-") ? String($0) : "_" }.joined() + ".json")
    }

    func get(_ key: String) -> Entry? {
        lock.lock(); defer { lock.unlock() }
        return (try? Data(contentsOf: file(key))).flatMap { try? JSONDecoder().decode(Entry.self, from: $0) }
    }

    func put(_ key: String, _ entry: Entry) {
        lock.lock(); defer { lock.unlock() }
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var place = folder
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? place.setResourceValues(values)
        try? JSONEncoder().encode(entry).write(to: file(key), options: [.atomic, .completeFileProtection])
    }

    func clear() {
        lock.lock(); defer { lock.unlock() }
        try? FileManager.default.removeItem(at: folder)
    }
}
