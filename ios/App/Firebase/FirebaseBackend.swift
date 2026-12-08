import Core
import DesignSystem
import FirebaseAuth
import FirebaseFirestore
import FirebaseFunctions
import FirebaseMessaging
import FirebaseStorage
import Foundation

/// Production backend on Firebase. Mirrors Android's Firebase repositories and
/// relies on the security rules in backend/firestore.rules (claims on your own
/// wishes are never queried; the rules would deny it anyway).
@MainActor
final class FirebaseBackend: Backend {
    let isDemo = false
    private let db = Firestore.firestore()
    private let functions = Functions.functions(region: "europe-west1")

    var currentUser: SessionUser? { Auth.auth().currentUser.map(Self.sessionUser) }
    private var uid: String? { Auth.auth().currentUser?.uid }

    private static func sessionUser(_ user: User) -> SessionUser {
        SessionUser(id: user.uid, displayName: user.displayName ?? "", email: user.email)
    }

    enum BackendError: Error { case notSignedIn, ownWish, badResponse }

    private func requireUid() throws -> String {
        guard let uid else { throw BackendError.notSignedIn }
        return uid
    }

    /// Waits for the server to confirm a write, but at most 5 seconds. Offline, Firestore applies
    /// the write to its local cache at once (every screen shows it) and sends it when the
    /// connection is back, so a save mustn't spin until then. An error the server returns in time
    /// is thrown as before; a later one is reported. Reservations, and writes a server call depends
    /// on right after (a new circle's invite), still wait for the server. Same as Android.
    private func committed(
        _ action: String, within seconds: TimeInterval = 5, _ write: (@escaping @Sendable (Error?) -> Void) -> Void
    ) async throws {
        let gate = OnceGate()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            write { error in
                if gate.claim() {
                    if let error { continuation.resume(throwing: error) } else { continuation.resume() }
                } else if let error {
                    report(error, "\(action) (sent later)")
                }
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + seconds) {
                if gate.claim() { continuation.resume() }
            }
        }
    }

    // MARK: Streams

    /// Turns a Firestore query or document listener into an AsyncStream.
    private func listen<T: Sendable>(_ query: Query, map: @escaping @Sendable ([QueryDocumentSnapshot]) -> T) -> AsyncStream<T> {
        let (stream, continuation) = AsyncStream<T>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let registration = query.addSnapshotListener { snapshot, _ in
            guard let snapshot else { return }
            continuation.yield(map(snapshot.documents))
        }
        continuation.onTermination = { _ in registration.remove() }
        return stream
    }

    private func listen<T: Sendable>(_ ref: DocumentReference, map: @escaping @Sendable (DocumentSnapshot) -> T) -> AsyncStream<T> {
        let (stream, continuation) = AsyncStream<T>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let registration = ref.addSnapshotListener { snapshot, _ in
            guard let snapshot else { return }
            continuation.yield(map(snapshot))
        }
        continuation.onTermination = { _ in registration.remove() }
        return stream
    }

    private func empty<T: Sendable>(_ value: T) -> AsyncStream<T> {
        AsyncStream { $0.yield(value) }
    }

    // MARK: Account

    func session() -> AsyncStream<SessionUser?> {
        let (stream, continuation) = AsyncStream<SessionUser?>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let handle = Auth.auth().addStateDidChangeListener { _, user in
            continuation.yield(user.map(Self.sessionUser))
        }
        continuation.onTermination = { _ in
            Task { @MainActor in Auth.auth().removeStateDidChangeListener(handle) }
        }
        return stream
    }

    func signInWithGoogle(idToken: String, accessToken: String) async throws {
        let result = try await Auth.auth().signIn(with: GoogleAuthProvider.credential(withIDToken: idToken, accessToken: accessToken))
        Telemetry.event(result.additionalUserInfo?.isNewUser == true ? "sign_up" : "login", ["method": "google"])
    }

    func signInWithApple(idToken: String, rawNonce: String, fullName: PersonNameComponents?) async throws {
        let credential = OAuthProvider.appleCredential(withIDToken: idToken, rawNonce: rawNonce, fullName: fullName)
        let result = try await Auth.auth().signIn(with: credential)
        Telemetry.event(result.additionalUserInfo?.isNewUser == true ? "sign_up" : "login", ["method": "apple"])
        // Apple only shares the name on first sign-in; keep it for onboarding.
        if let fullName, result.user.displayName == nil {
            let change = result.user.createProfileChangeRequest()
            change.displayName = PersonNameComponentsFormatter().string(from: fullName)
            try? await change.commitChanges()
        }
    }

    func signInWithDemoData() async throws {}

    /// The phone stops getting the account's notifications: its push registration leaves the
    /// account before signing out (the next sign-in adds it to whoever signs in). On a shared
    /// phone the next person would otherwise see the last one's reminders and gift updates.
    /// Offline, sign-out goes ahead after a short wait. Same as Android.
    func signOut() async throws {
        if let uid, let token = Messaging.messaging().fcmToken {
            let device = db.collection("users").document(uid).collection("devices").document(String(token.suffix(40)))
            try? await committed("signOut", within: 3) { device.delete(completion: $0) }
        }
        try Auth.auth().signOut()
    }

    func deleteAccount() async throws {
        _ = try await functions.httpsCallable("deleteAccount").call()
        Telemetry.event("account_delete")
        try? Auth.auth().signOut()
    }

    // MARK: Mapping

    nonisolated static func person(_ doc: DocumentSnapshot) -> Person {
        let about = doc.get("aboutMe") as? [String: Any] ?? [:]
        return Person(
            id: doc.documentID,
            displayName: doc.get("displayName") as? String ?? "",
            photoURL: (doc.get("photoUrl") as? String).flatMap(URL.init(string:)),
            hueIndex: doc.get("hue") as? Int ?? 0,
            aboutMe: AboutMe(
                clothingSize: about["clothingSize"] as? String, shoeSize: about["shoeSize"] as? String,
                ringSize: about["ringSize"] as? String, favoriteColors: about["favoriteColors"] as? String,
                allergies: about["allergies"] as? String, dontBuy: about["dontBuy"] as? String
            )
        )
    }

    nonisolated static func circle(_ doc: DocumentSnapshot) -> GiftCircle {
        GiftCircle(
            id: doc.documentID,
            name: doc.get("name") as? String ?? "",
            kind: CircleKind(rawValue: doc.get("kind") as? String ?? "") ?? .group,
            ownerId: doc.get("ownerId") as? String ?? "",
            memberIds: doc.get("memberIds") as? [String] ?? [],
            adminIds: doc.get("adminIds") as? [String] ?? []
        )
    }

    nonisolated static func wish(_ doc: DocumentSnapshot) -> Wish {
        let price = doc.get("price") as? [String: Any]
        return Wish(
            id: doc.documentID,
            ownerId: doc.get("ownerId") as? String ?? "",
            title: doc.get("title") as? String ?? "",
            note: doc.get("note") as? String,
            urls: (doc.get("urls") as? [String] ?? []).compactMap(URL.init(string:)),
            imageURLs: (doc.get("imageUrls") as? [String] ?? []).compactMap(URL.init(string:)),
            price: price.flatMap { p in
                guard let amount = (p["amount"] as? NSNumber)?.doubleValue, let currency = p["currency"] as? String else { return nil }
                return Money(amount: amount, currency: currency)
            },
            store: doc.get("store") as? String,
            kind: WishKind(rawValue: doc.get("kind") as? String ?? "") ?? .product,
            priority: Priority(rawValue: doc.get("priority") as? Int ?? 2) ?? .love,
            quantity: doc.get("quantity") as? Int ?? 1,
            status: WishStatus(rawValue: doc.get("status") as? String ?? "") ?? .active,
            visibleCircleIds: doc.get("visibleCircleIds") as? [String] ?? [],
            createdAt: (doc.get("createdAt") as? Timestamp)?.dateValue() ?? .now
        )
    }

    nonisolated static func claim(_ doc: DocumentSnapshot) -> Claim {
        Claim(
            wishId: doc.get("wishId") as? String ?? "",
            wishOwnerId: doc.get("wishOwnerId") as? String ?? "",
            claimerId: doc.get("claimerId") as? String ?? "",
            claimerName: doc.get("claimerName") as? String ?? "",
            status: ClaimStatus(rawValue: doc.get("status") as? String ?? "") ?? .reserved
        )
    }

    nonisolated static func occasion(_ doc: DocumentSnapshot) -> Occasion {
        Occasion(
            id: doc.documentID,
            ownerId: doc.get("ownerId") as? String ?? "",
            personId: doc.get("personId") as? String,
            kind: OccasionKind(rawValue: doc.get("kind") as? String ?? "") ?? .custom,
            title: doc.get("title") as? String ?? "",
            month: doc.get("month") as? Int ?? 1,
            day: doc.get("day") as? Int ?? 1,
            year: doc.get("year") as? Int,
            yearly: (doc.get("recurrence") as? String) != "once",
            visibleCircleIds: doc.get("visibleCircleIds") as? [String] ?? []
        )
    }

    // MARK: Profiles

    func me() -> AsyncStream<Person?> {
        guard let uid else { return empty(nil) }
        return listen(db.collection("users").document(uid)) { $0.exists ? Self.person($0) : nil }
    }

    func people() -> AsyncStream<[String: Person]> {
        guard let uid else { return empty([:]) }
        let (stream, continuation) = AsyncStream<[String: Person]>.makeStream(bufferingPolicy: .bufferingNewest(1))
        var profileListeners: [ListenerRegistration] = []
        var results: [Int: [String: Person]] = [:]
        // Follow the server-maintained connection list, then the profiles of those people (in chunks of 30).
        let connections = db.collection("connections").document(uid).addSnapshotListener { [db] snapshot, _ in
            profileListeners.forEach { $0.remove() }
            profileListeners = []
            results = [:]
            let ids = Array(Set((snapshot?.get("userIds") as? [String] ?? []) + [uid]))
            let chunks = stride(from: 0, to: ids.count, by: 30).map { Array(ids[$0..<min($0 + 30, ids.count)]) }
            for (index, chunk) in chunks.enumerated() {
                let listener = db.collection("users").whereField(FieldPath.documentID(), in: chunk).addSnapshotListener { snap, _ in
                    guard let snap else { return }
                    results[index] = Dictionary(uniqueKeysWithValues: snap.documents.map { ($0.documentID, Self.person($0)) })
                    let people: [String: Person] = results.values.reduce(into: [:]) { $0.merge($1) { a, _ in a } }
                    Telemetry.count("people_count", people.keys.filter { $0 != uid }.count)
                    continuation.yield(people)
                }
                profileListeners.append(listener)
            }
        }
        continuation.onTermination = { _ in
            connections.remove()
            Task { @MainActor in profileListeners.forEach { $0.remove() } }
        }
        return stream
    }

    func saveProfile(displayName: String, aboutMe: AboutMe) async throws {
        let uid = try requireUid()
        let about: [String: String] = [
            "clothingSize": aboutMe.clothingSize, "shoeSize": aboutMe.shoeSize, "ringSize": aboutMe.ringSize,
            "favoriteColors": aboutMe.favoriteColors, "allergies": aboutMe.allergies, "dontBuy": aboutMe.dontBuy,
        ].compactMapValues { value in value.flatMap { $0.isEmpty ? nil : $0 } }
        let ref = db.collection("users").document(uid)
        var data: [String: Any] = ["displayName": displayName, "aboutMe": about, "updatedAt": FieldValue.serverTimestamp()]
        let exists = try await ref.getDocument().exists
        if exists {
            try await committed("saveProfile") { ref.updateData(data, completion: $0) }
        } else {
            data["createdAt"] = FieldValue.serverTimestamp()
            data["hue"] = PersonHue.index(for: uid)
            try await committed("saveProfile") { ref.setData(data, completion: $0) }
        }
        Telemetry.event("profile_save", ["first": !exists])
    }

    func holidayChoices() -> AsyncStream<Set<String>?> {
        guard let uid else { return empty(nil) }
        return listen(db.collection("users").document(uid).collection("private").document("settings")) { snapshot in
            (snapshot.get("holidays") as? [String]).map(Set.init)
        }
    }

    func setHolidays(_ ids: Set<String>) async throws {
        let uid = try requireUid()
        let ref = db.collection("users").document(uid).collection("private").document("settings")
        try await committed("setHolidays") { ref.setData(["holidays": ids.sorted()], merge: true, completion: $0) }
    }

    func remindersEnabled() -> AsyncStream<Bool> {
        guard let uid else { return empty(true) }
        return listen(db.collection("users").document(uid).collection("private").document("settings")) { snapshot in
            ((snapshot.get("notifications") as? [String: Any])?["reminders"] as? Bool) ?? true
        }
    }

    func setRemindersEnabled(_ enabled: Bool) async throws {
        let uid = try requireUid()
        let ref = db.collection("users").document(uid).collection("private").document("settings")
        try await committed("setReminders") { ref.setData(["notifications": ["reminders": enabled]], merge: true, completion: $0) }
        Telemetry.event("reminders_set", ["enabled": enabled])
    }

    func saveDevice(timeZone: String, locale: String, pushToken: String?) async throws {
        guard let uid else { return }
        let user = db.collection("users").document(uid)
        let settings = user.collection("private").document("settings")
        try await committed("saveDevice") { settings.setData(["timeZone": timeZone, "locale": locale], merge: true, completion: $0) }
        if let pushToken {
            let device = user.collection("devices").document(String(pushToken.suffix(40)))
            try await committed("saveDevice") {
                device.setData(["token": pushToken, "platform": "ios", "locale": locale, "updatedAt": FieldValue.serverTimestamp()], completion: $0)
            }
        }
    }

    // MARK: Circles

    func circles() -> AsyncStream<[GiftCircle]> {
        guard let uid else { return empty([]) }
        return listen(db.collection("circles").whereField("memberIds", arrayContains: uid)) { docs in
            docs.map(Self.circle).sorted { $0.name < $1.name }
        }
    }

    func createCircle(name: String, kind: CircleKind) async throws -> String {
        let uid = try requireUid()
        let ref = db.collection("circles").document()
        try await ref.setData([
            "name": name, "kind": kind.rawValue, "ownerId": uid, "memberIds": [uid], "adminIds": [uid],
            "createdAt": FieldValue.serverTimestamp(), "updatedAt": FieldValue.serverTimestamp(),
        ])
        Telemetry.event("circle_create", ["kind": kind.rawValue])
        return ref.documentID
    }

    private func call(_ name: String, _ data: [String: Any]) async throws -> [String: Any] {
        let result = try await functions.httpsCallable(name).call(data)
        return result.data as? [String: Any] ?? [:]
    }

    func createInvite(circleId: String) async throws -> Invite {
        let result = try await call("createInvite", ["circleId": circleId])
        Telemetry.event("invite_create")
        guard let code = result["code"] as? String, let url = (result["url"] as? String).flatMap(URL.init(string:)) else {
            throw BackendError.badResponse
        }
        let expires = (result["expiresAt"] as? NSNumber)?.doubleValue ?? 0
        return Invite(code: code, url: url, expiresAt: Date(timeIntervalSince1970: expires / 1000))
    }

    func previewInvite(code: String) async throws -> InvitePreview {
        let result = try await call("previewInvite", ["code": code])
        return InvitePreview(
            circleName: result["circleName"] as? String ?? "",
            kind: CircleKind(rawValue: result["kind"] as? String ?? "") ?? .group,
            inviterName: result["inviterName"] as? String ?? "",
            memberCount: (result["memberCount"] as? NSNumber)?.intValue ?? 0
        )
    }

    func joinWithInvite(code: String) async throws -> String {
        guard let id = try await call("redeemInvite", ["code": code])["circleId"] as? String else { throw BackendError.badResponse }
        Telemetry.event("invite_accept")
        return id
    }

    func leaveCircle(_ circleId: String) async throws {
        _ = try await call("leaveCircle", ["circleId": circleId])
        Telemetry.event("circle_leave")
    }

    func renameCircle(_ circleId: String, name: String) async throws {
        let ref = db.collection("circles").document(circleId)
        try await committed("renameCircle") {
            ref.updateData(["name": name.trimmingCharacters(in: .whitespacesAndNewlines), "updatedAt": FieldValue.serverTimestamp()], completion: $0)
        }
    }

    func removeMember(_ userId: String, from circleId: String) async throws {
        _ = try await call("removeMember", ["circleId": circleId, "userId": userId])
    }

    // MARK: Wishes

    func myWishes() -> AsyncStream<[Wish]> {
        guard let uid else { return empty([]) }
        return listen(db.collection("wishes").whereField("ownerId", isEqualTo: uid).order(by: "sortKey", descending: true)) { docs in
            let wishes = docs.map(Self.wish)
            Telemetry.count("wishes_count", wishes.filter { $0.status == .active }.count)
            return wishes
        }
    }

    func visibleWishes() -> AsyncStream<[Wish]> {
        guard let uid else { return empty([]) }
        return listen(db.collection("wishes").whereField("viewerIds", arrayContains: uid).order(by: "updatedAt", descending: true).limit(to: 300)) {
            $0.map(Self.wish)
        }
    }

    func wishes(of personId: String) -> AsyncStream<[Wish]> {
        guard let uid else { return empty([]) }
        if personId == uid { return myWishes() }
        return listen(
            db.collection("wishes").whereField("viewerIds", arrayContains: uid).whereField("ownerId", isEqualTo: personId)
                .order(by: "sortKey", descending: true)
        ) { $0.map(Self.wish) }
    }

    func wish(_ id: String) -> AsyncStream<Wish?> {
        listen(db.collection("wishes").document(id)) { $0.exists ? Self.wish($0) : nil }
    }

    func newWishId() -> String { db.collection("wishes").document().documentID }

    func uploadPhoto(_ jpeg: Data, wishId: String) async throws -> URL {
        let uid = try requireUid()
        let ref = Storage.storage().reference(withPath: "users/\(uid)/wishes/\(wishId)/\(UUID().uuidString).jpg")
        let metadata = StorageMetadata()
        metadata.contentType = "image/jpeg"
        _ = try await ref.putDataAsync(jpeg, metadata: metadata)
        let url = try await ref.downloadURL()
        Telemetry.event("photo_add")
        return url
    }

    func saveWish(id: String, isNew: Bool, draft: WishDraft) async throws -> String {
        let uid = try requireUid()
        let ref = db.collection("wishes").document(id)
        var data: [String: Any] = [
            "ownerId": uid,
            "title": draft.title.trimmingCharacters(in: .whitespacesAndNewlines),
            "note": draft.note.isEmpty ? NSNull() : draft.note,
            "urls": draft.url.isEmpty ? [] : [draft.url],
            "imageUrls": draft.imageURLs.prefix(8).map(\.absoluteString),
            "price": draft.price.map { ["amount": $0.amount, "currency": $0.currency] as [String: Any] } ?? NSNull(),
            "store": draft.store.isEmpty ? NSNull() : draft.store,
            "kind": draft.kind.rawValue,
            "priority": draft.priority.rawValue,
            "quantity": 1,
            "visibleCircleIds": draft.visibleCircleIds,
            "updatedAt": FieldValue.serverTimestamp(),
        ]
        if isNew {
            data["status"] = "active"
            data["viewerIds"] = [String]()
            data["sortKey"] = Int(Date.now.timeIntervalSince1970 * 1000)
            data["createdAt"] = FieldValue.serverTimestamp()
            try await committed("saveWish") { ref.setData(data, completion: $0) }
        } else {
            try await committed("saveWish") { ref.updateData(data, completion: $0) }
        }
        Telemetry.event(isNew ? "wish_add" : "wish_edit", [
            "kind": draft.kind.rawValue,
            "priority": "\(draft.priority)",
            "has_link": !draft.url.isEmpty,
            "has_photo": !draft.imageURLs.isEmpty,
            "has_price": draft.price != nil,
            "has_note": !draft.note.isEmpty,
            "shared": !draft.visibleCircleIds.isEmpty,
        ])
        return ref.documentID
    }

    func markReceived(_ wishId: String) async throws {
        let ref = db.collection("wishes").document(wishId)
        try await committed("markReceived") { ref.updateData(["status": "received", "updatedAt": FieldValue.serverTimestamp()], completion: $0) }
        Telemetry.event("wish_received")
    }

    func deleteWish(_ wishId: String) async throws {
        let ref = db.collection("wishes").document(wishId)
        try await committed("deleteWish") { ref.delete(completion: $0) }
        Telemetry.event("wish_delete")
    }

    func analyzePhoto(_ jpeg: Data, locale: String) async throws -> PhotoDetails {
        let data: [String: Any]
        do {
            data = try await call("analyzePhoto", ["image": jpeg.base64EncodedString(), "locale": locale])
        } catch {
            Telemetry.event("photo_read", ["success": false])
            throw error
        }
        Telemetry.event("photo_read", ["success": true, "is_product": data["isProduct"] as? Bool ?? false, "has_price": data["priceAmount"] is NSNumber])
        func text(_ key: String) -> String? { (data[key] as? String).flatMap { $0.isEmpty ? nil : $0 } }
        let price: Money? = {
            guard let amount = (data["priceAmount"] as? NSNumber)?.doubleValue, let currency = text("priceCurrency") else { return nil }
            return Money(amount: amount, currency: currency)
        }()
        return PhotoDetails(
            isProduct: data["isProduct"] as? Bool ?? false,
            title: text("title"), brand: text("brand"), model: text("model"), store: text("store"),
            price: price, url: text("url").flatMap(URL.init(string:)), note: text("note"), searchQuery: text("searchQuery")
        )
    }

    func unfurl(_ url: URL, wishId: String?) async throws -> LinkPreview {
        var args: [String: Any] = ["url": url.absoluteString, "locale": Locale.current.identifier]
        if let wishId { args["wishId"] = wishId }
        let data: [String: Any]
        do {
            data = try await call("unfurlLink", args)
        } catch {
            Telemetry.event("link_read", ["success": false])
            throw error
        }
        let price = data["price"] as? [String: Any]
        Telemetry.event("link_read", ["success": true, "has_title": data["title"] is String, "has_price": price != nil])
        return LinkPreview(
            url: (data["url"] as? String).flatMap(URL.init(string:)) ?? url,
            title: data["title"] as? String,
            imageURLs: (data["imageUrls"] as? [String] ?? []).compactMap(URL.init(string:)),
            siteName: data["siteName"] as? String,
            price: price.flatMap { p in
                guard let amount = (p["amount"] as? NSNumber)?.doubleValue, let currency = p["currency"] as? String else { return nil }
                return Money(amount: amount, currency: currency)
            },
            note: (data["note"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        )
    }

    // MARK: Claims

    func claims(onWishesOf personId: String) -> AsyncStream<[String: [Claim]]> {
        // Never query claims on your own wishes.
        guard let uid, personId != uid else { return empty([:]) }
        return listen(db.collection("claims").whereField("viewerIds", arrayContains: uid).whereField("wishOwnerId", isEqualTo: personId)) { docs in
            Dictionary(grouping: docs.map(Self.claim), by: \.wishId)
        }
    }

    func myClaims() -> AsyncStream<[Claim]> {
        guard let uid else { return empty([]) }
        return listen(db.collection("claims").whereField("claimerId", isEqualTo: uid)) { $0.map(Self.claim) }
    }

    func claim(_ wish: Wish) async throws {
        let uid = try requireUid()
        guard wish.ownerId != uid else { throw BackendError.ownWish }
        let wishDoc = try await db.collection("wishes").document(wish.id).getDocument()
        let viewers = wishDoc.get("viewerIds") as? [String] ?? []
        let myName = try await db.collection("users").document(uid).getDocument().get("displayName") as? String ?? ""
        try await db.collection("claims").document("\(wish.id)_\(uid)").setData([
            "wishId": wish.id, "wishOwnerId": wish.ownerId, "claimerId": uid, "claimerName": myName,
            "viewerIds": viewers, "status": "reserved", "quantity": 1,
            "createdAt": FieldValue.serverTimestamp(), "updatedAt": FieldValue.serverTimestamp(),
        ])
        Telemetry.event("gift_claim")
    }

    func release(_ wishId: String) async throws {
        let uid = try requireUid()
        try await db.collection("claims").document("\(wishId)_\(uid)").delete()
        Telemetry.event("gift_unclaim")
    }

    func setPurchased(_ wishId: String, purchased: Bool) async throws {
        let uid = try requireUid()
        try await db.collection("claims").document("\(wishId)_\(uid)").updateData([
            "status": purchased ? ClaimStatus.purchased.rawValue : ClaimStatus.reserved.rawValue,
            "updatedAt": FieldValue.serverTimestamp(),
        ])
        Telemetry.event("gift_bought", ["bought": purchased])
    }

    // MARK: Occasions

    func occasions() -> AsyncStream<[Occasion]> {
        guard let uid else { return empty([]) }
        let mine = listen(db.collection("occasions").whereField("ownerId", isEqualTo: uid)) { $0.map(Self.occasion) }
        let shared = listen(db.collection("occasions").whereField("viewerIds", arrayContains: uid)) { $0.map(Self.occasion) }
        let (stream, continuation) = AsyncStream<[Occasion]>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let task = Task { @MainActor in
            var latest: (mine: [Occasion], shared: [Occasion]) = ([], [])
            func emit() {
                var seen = Set<String>()
                continuation.yield((latest.mine + latest.shared).filter { seen.insert($0.id).inserted })
            }
            await withTaskGroup(of: Void.self) { group in
                group.addTask { @MainActor in for await value in mine { latest.mine = value; emit() } }
                group.addTask { @MainActor in for await value in shared { latest.shared = value; emit() } }
            }
        }
        continuation.onTermination = { _ in task.cancel() }
        return stream
    }

    func saveOccasion(_ occasion: Occasion) async throws -> String {
        let uid = try requireUid()
        let ref = occasion.id.isEmpty ? db.collection("occasions").document() : db.collection("occasions").document(occasion.id)
        var data: [String: Any] = [
            "ownerId": uid,
            "personId": occasion.personId ?? uid,
            "kind": occasion.kind.rawValue,
            "title": occasion.title,
            "month": occasion.month,
            "day": occasion.day,
            "year": occasion.year.map { $0 as Any } ?? NSNull(),
            "recurrence": occasion.yearly ? "yearly" : "once",
            "visibleCircleIds": occasion.visibleCircleIds,
        ]
        if occasion.id.isEmpty {
            data["viewerIds"] = [String]()
            try await committed("saveOccasion") { ref.setData(data, completion: $0) }
        } else {
            try await committed("saveOccasion") { ref.updateData(data, completion: $0) }
        }
        Telemetry.event(occasion.id.isEmpty ? "date_add" : "date_edit", ["kind": occasion.kind.rawValue])
        return ref.documentID
    }

    func deleteOccasion(_ id: String) async throws {
        let ref = db.collection("occasions").document(id)
        try await committed("deleteOccasion") { ref.delete(completion: $0) }
        Telemetry.event("date_delete")
    }
}

/// Lets exactly one of several callbacks through (the server's answer or the time limit).
private final class OnceGate: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false

    func claim() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if done { return false }
        done = true
        return true
    }
}
