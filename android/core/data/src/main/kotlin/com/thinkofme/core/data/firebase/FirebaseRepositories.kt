package com.thinkofme.core.data.firebase

import com.google.android.gms.tasks.Task
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.firestore
import com.google.firebase.firestore.snapshots
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.functions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.storage.storage
import com.thinkofme.core.data.AuthRepository
import com.thinkofme.core.data.CircleRepository
import com.thinkofme.core.data.ClaimRepository
import com.thinkofme.core.data.Invite
import com.thinkofme.core.data.InvitePreview
import com.thinkofme.core.data.LinkPreview
import com.thinkofme.core.data.PhotoDetails
import com.thinkofme.core.data.OccasionRepository
import com.thinkofme.core.data.ProfileRepository
import com.thinkofme.core.data.Telemetry
import com.thinkofme.core.data.WishRepository
import com.thinkofme.core.model.AboutMe
import com.thinkofme.core.model.Circle
import com.thinkofme.core.model.CircleKind
import com.thinkofme.core.model.Claim
import com.thinkofme.core.model.ClaimStatus
import com.thinkofme.core.model.Money
import com.thinkofme.core.model.Occasion
import com.thinkofme.core.model.OccasionKind
import com.thinkofme.core.model.Person
import com.thinkofme.core.model.Priority
import com.thinkofme.core.model.SessionUser
import com.thinkofme.core.model.Wish
import com.thinkofme.core.model.WishDraft
import com.thinkofme.core.model.WishKind
import com.thinkofme.core.model.WishStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val REGION = "europe-west1"

internal fun firestore(): FirebaseFirestore = Firebase.firestore
internal fun functions(): FirebaseFunctions = Firebase.functions(REGION)

/** Emits the current uid (or null) and follows sign-in / sign-out. */
@Singleton
class FirebaseSession @Inject constructor() {
    private val scope = CoroutineScope(SupervisorJob())
    private val auth: FirebaseAuth get() = Firebase.auth

    val user: StateFlow<SessionUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            trySend(firebaseAuth.currentUser?.let { SessionUser(it.uid, it.displayName.orEmpty(), it.email, it.photoUrl?.toString()) })
        }
        auth.addAuthStateListener(listener)
        awaitClose { auth.removeAuthStateListener(listener) }
    }.stateIn(scope, SharingStarted.Eagerly, auth.currentUser?.let { SessionUser(it.uid, it.displayName.orEmpty(), it.email, it.photoUrl?.toString()) })

    val uid: String? get() = auth.currentUser?.uid

    fun requireUid(): String = uid ?: error("Not signed in")

    /** Re-runs [block] for each signed-in user; emits [empty] while signed out. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T> whenSignedIn(empty: T, block: (String) -> Flow<T>): Flow<T> =
        user.map { it?.id }.flatMapLatest { uid -> if (uid == null) flowOf(empty) else block(uid) }
}

// ---------- mapping ----------

private fun DocumentSnapshot.strings(field: String): List<String> =
    (get(field) as? List<*>)?.filterIsInstance<String>() ?: emptyList()

// Tolerant getters: Firestore's getString/getLong throw on a field of another type, which would
// crash everyone who can see a malformed document. A wrong type reads as missing instead.
private fun DocumentSnapshot.str(field: String): String? = get(field) as? String
private fun DocumentSnapshot.long(field: String): Long? = (get(field) as? Number)?.toLong()
private fun DocumentSnapshot.timestamp(field: String): Timestamp? = get(field) as? Timestamp

internal fun DocumentSnapshot.toPerson(): Person {
    @Suppress("UNCHECKED_CAST")
    val about = get("aboutMe") as? Map<String, Any?> ?: emptyMap()
    return Person(
        id = id,
        displayName = str("displayName").orEmpty(),
        photoUrl = str("photoUrl"),
        hueIndex = long("hue")?.toInt() ?: Math.floorMod(id.hashCode(), 8),
        aboutMe = AboutMe(
            clothingSize = about["clothingSize"] as? String,
            shoeSize = about["shoeSize"] as? String,
            ringSize = about["ringSize"] as? String,
            favoriteColors = about["favoriteColors"] as? String,
            allergies = about["allergies"] as? String,
            dontBuy = about["dontBuy"] as? String,
        ),
    )
}

internal fun DocumentSnapshot.toCircle() = Circle(
    id = id,
    name = str("name").orEmpty(),
    kind = if (str("kind") == "pair") CircleKind.PAIR else CircleKind.GROUP,
    ownerId = str("ownerId").orEmpty(),
    memberIds = strings("memberIds"),
    adminIds = strings("adminIds"),
)

internal fun DocumentSnapshot.toWish(): Wish {
    @Suppress("UNCHECKED_CAST")
    val price = get("price") as? Map<String, Any?>
    return Wish(
        id = id,
        ownerId = str("ownerId").orEmpty(),
        title = str("title").orEmpty(),
        note = str("note"),
        urls = strings("urls"),
        imageUrls = strings("imageUrls"),
        price = price?.let { p ->
            val amount = (p["amount"] as? Number)?.toDouble()
            val currency = p["currency"] as? String
            if (amount != null && currency != null) Money(amount, currency) else null
        },
        store = str("store"),
        kind = if (str("kind") == "idea") WishKind.IDEA else WishKind.PRODUCT,
        priority = Priority.of(long("priority")?.toInt() ?: 2),
        quantity = long("quantity")?.toInt() ?: 1,
        status = when (str("status")) {
            "received" -> WishStatus.RECEIVED
            "archived" -> WishStatus.ARCHIVED
            else -> WishStatus.ACTIVE
        },
        visibleCircleIds = strings("visibleCircleIds"),
        createdAtMillis = timestamp("createdAt")?.toDate()?.time ?: 0L,
    )
}

internal fun DocumentSnapshot.toClaim() = Claim(
    wishId = str("wishId").orEmpty(),
    wishOwnerId = str("wishOwnerId").orEmpty(),
    claimerId = str("claimerId").orEmpty(),
    claimerName = str("claimerName").orEmpty(),
    status = if (str("status") == "purchased") ClaimStatus.PURCHASED else ClaimStatus.RESERVED,
    quantity = long("quantity")?.toInt() ?: 1,
)

internal fun DocumentSnapshot.toOccasion() = Occasion(
    id = id,
    ownerId = str("ownerId").orEmpty(),
    personId = str("personId"),
    kind = when (str("kind")) {
        "birthday" -> OccasionKind.BIRTHDAY
        "anniversary" -> OccasionKind.ANNIVERSARY
        "holiday" -> OccasionKind.HOLIDAY
        else -> OccasionKind.CUSTOM
    },
    title = str("title").orEmpty(),
    month = long("month")?.toInt() ?: 1,
    day = long("day")?.toInt() ?: 1,
    year = long("year")?.toInt(),
    yearly = str("recurrence") != "once",
    visibleCircleIds = strings("visibleCircleIds"),
)

/**
 * Live query / document. A listener the server refuses (e.g. a wish that was just deleted or
 * unshared, or a person who just left the circle) ends with an error; without this the error
 * would reach the screen's coroutine and crash the app. It's reported to Crashlytics and the
 * listener ends with an empty result instead.
 */
private fun Query.liveList(): Flow<List<DocumentSnapshot>> =
    snapshots().map { it.documents }.catch { error -> Telemetry.nonFatal(error, "query"); emit(emptyList()) }

private fun DocumentReference.liveDoc(): Flow<DocumentSnapshot?> =
    snapshots().map<DocumentSnapshot, DocumentSnapshot?> { it }
        .catch { error -> Telemetry.nonFatal(error, "document ${parent.id}"); emit(null) }

/**
 * Waits for the server to confirm a write, but no longer than [WRITE_CONFIRM_MS]. Offline,
 * Firestore applies the write to its local cache at once (every screen shows it) and sends it
 * when the connection is back, so a save mustn't spin until then. An error the server returns
 * in time is thrown as before; a later one is reported to Crashlytics. Reservations and writes
 * a server call depends on right after (a new circle's invite) still wait for the server.
 */
private suspend fun Task<Void>.committed() {
    val confirmed = withTimeoutOrNull(WRITE_CONFIRM_MS) { await(); true }
    if (confirmed == null) addOnFailureListener { error -> Telemetry.nonFatal(error, "queued write") }
}

private const val WRITE_CONFIRM_MS = 5_000L
private const val SIGN_OUT_CLEANUP_MS = 3_000L

// ---------- repositories ----------

class FirebaseAuthRepository @Inject constructor(firebaseSession: FirebaseSession) : AuthRepository {
    override val session: StateFlow<SessionUser?> = firebaseSession.user
    override val isDemo = false

    override suspend fun signInWithGoogleIdToken(idToken: String) {
        val result = Firebase.auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
        val isNew = result.additionalUserInfo?.isNewUser == true
        Telemetry.event(if (isNew) "sign_up" else "login", "method" to "google")
    }

    override suspend fun signInWithDemoData() = error("Demo data is only available in demo builds.")

    /**
     * The phone stops getting the account's notifications: its push registration leaves the
     * account before signing out (the next sign-in adds it to whoever signs in). On a shared
     * phone the next person would otherwise see the last one's reminders and gift updates.
     * Offline (or without Google Play services) sign-out goes ahead after a short wait.
     */
    override suspend fun signOut() {
        val uid = Firebase.auth.currentUser?.uid
        if (uid != null) {
            runCatching {
                withTimeoutOrNull(SIGN_OUT_CLEANUP_MS) {
                    val token = FirebaseMessaging.getInstance().token.await()
                    firestore().collection("users").document(uid).collection("devices")
                        .document(token.takeLast(40).replace('/', '_')).delete().await()
                }
            }
        }
        Firebase.auth.signOut()
    }

    override suspend fun deleteAccount() {
        functions().getHttpsCallable("deleteAccount").call().await()
        Telemetry.event("account_delete")
        Firebase.auth.signOut()
    }
}

class FirebaseProfileRepository @Inject constructor(private val session: FirebaseSession) : ProfileRepository {
    private val users get() = firestore().collection("users")

    override fun me(): Flow<Person?> = session.whenSignedIn(null) { uid ->
        users.document(uid).liveDoc().map { if (it?.exists() == true) it.toPerson() else null }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun people(): Flow<Map<String, Person>> = session.whenSignedIn(emptyMap()) { uid ->
        firestore().collection("connections").document(uid).liveDoc()
            .map { (it?.get("userIds") as? List<*>)?.filterIsInstance<String>().orEmpty() + uid }
            .flatMapLatest { ids ->
                // Firestore `in` queries take up to 30 ids; chunk and merge.
                val chunks = ids.distinct().chunked(30)
                combine(chunks.map { chunk -> users.whereIn(FieldPath.documentId(), chunk).liveList() }) { lists ->
                    lists.flatMap { it.toList() }.associate { it.id to it.toPerson() }
                        .also { people -> Telemetry.count("people_count", people.keys.count { it != uid }) }
                }
            }
    }

    override suspend fun saveProfile(displayName: String, aboutMe: AboutMe) {
        val uid = session.requireUid()
        val about = mapOf(
            "clothingSize" to aboutMe.clothingSize, "shoeSize" to aboutMe.shoeSize, "ringSize" to aboutMe.ringSize,
            "favoriteColors" to aboutMe.favoriteColors, "allergies" to aboutMe.allergies, "dontBuy" to aboutMe.dontBuy,
        ).filterValues { !it.isNullOrBlank() }
        val ref = users.document(uid)
        val exists = ref.get().await().exists()
        val data = mutableMapOf<String, Any>("displayName" to displayName.trim(), "aboutMe" to about, "updatedAt" to FieldValue.serverTimestamp())
        if (!exists) {
            data["createdAt"] = FieldValue.serverTimestamp()
            data["hue"] = Math.floorMod(uid.hashCode(), 8)
            ref.set(data).committed()
        } else {
            ref.update(data).committed()
        }
        Telemetry.event("profile_save", "first" to !exists)
    }

    override fun holidayChoices(): Flow<Set<String>?> = session.whenSignedIn(null) { uid ->
        users.document(uid).collection("private").document("settings").liveDoc()
            .map { doc -> (doc?.get("holidays") as? List<*>)?.filterIsInstance<String>()?.toSet() }
    }

    override suspend fun setHolidays(ids: Set<String>) {
        val uid = session.requireUid()
        users.document(uid).collection("private").document("settings")
            .set(mapOf("holidays" to ids.sorted()), SetOptions.merge()).committed()
    }

    override fun remindersEnabled(): Flow<Boolean> = session.whenSignedIn(true) { uid ->
        users.document(uid).collection("private").document("settings").liveDoc().map { it?.get("notifications.reminders") != false }
    }

    override suspend fun setRemindersEnabled(enabled: Boolean) {
        val uid = session.requireUid()
        users.document(uid).collection("private").document("settings")
            .set(mapOf("notifications" to mapOf("reminders" to enabled)), SetOptions.merge()).committed()
        Telemetry.event("reminders_set", "enabled" to enabled)
    }

    override suspend fun saveDeviceSettings(timeZone: String, locale: String, pushToken: String?) {
        val uid = session.uid ?: return
        users.document(uid).collection("private").document("settings")
            .set(mapOf("timeZone" to timeZone, "locale" to locale), SetOptions.merge()).committed()
        if (pushToken != null) {
            users.document(uid).collection("devices").document(pushToken.takeLast(40).replace('/', '_'))
                .set(mapOf("token" to pushToken, "platform" to "android", "locale" to locale, "updatedAt" to FieldValue.serverTimestamp())).committed()
        }
    }
}

class FirebaseCircleRepository @Inject constructor(private val session: FirebaseSession) : CircleRepository {
    private val circles get() = firestore().collection("circles")

    override fun circles(): Flow<List<Circle>> = session.whenSignedIn(emptyList()) { uid ->
        circles.whereArrayContains("memberIds", uid).liveList().map { docs -> docs.map { it.toCircle() }.sortedBy { it.name } }
    }

    override suspend fun create(name: String, kind: CircleKind): String {
        val uid = session.requireUid()
        val ref = circles.document()
        ref.set(
            mapOf(
                "name" to name.trim(), "kind" to if (kind == CircleKind.PAIR) "pair" else "group", "ownerId" to uid,
                "memberIds" to listOf(uid), "adminIds" to listOf(uid),
                "createdAt" to FieldValue.serverTimestamp(), "updatedAt" to FieldValue.serverTimestamp(),
            ),
        ).await()
        Telemetry.event("circle_create", "kind" to kind.name.lowercase())
        return ref.id
    }

    override suspend fun rename(circleId: String, name: String) {
        circles.document(circleId).update(mapOf("name" to name.trim(), "updatedAt" to FieldValue.serverTimestamp())).committed()
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun call(name: String, data: Map<String, Any?>): Map<String, Any?> =
        functions().getHttpsCallable(name).call(data).await().getData() as? Map<String, Any?> ?: emptyMap()

    override suspend fun createInvite(circleId: String): Invite {
        val result = call("createInvite", mapOf("circleId" to circleId))
        Telemetry.event("invite_create")
        return Invite(result["code"] as String, result["url"] as String, (result["expiresAt"] as Number).toLong())
    }

    override suspend fun previewInvite(code: String): InvitePreview {
        val result = call("previewInvite", mapOf("code" to code))
        return InvitePreview(
            circleName = result["circleName"] as? String ?: "",
            kind = if (result["kind"] == "pair") CircleKind.PAIR else CircleKind.GROUP,
            inviterName = result["inviterName"] as? String ?: "",
            memberCount = (result["memberCount"] as? Number)?.toInt() ?: 0,
        )
    }

    override suspend fun joinWithInvite(code: String): String =
        (call("redeemInvite", mapOf("code" to code))["circleId"] as String).also { Telemetry.event("invite_accept") }

    override suspend fun removeMember(circleId: String, userId: String) {
        call("removeMember", mapOf("circleId" to circleId, "userId" to userId))
    }

    override suspend fun leave(circleId: String) {
        call("leaveCircle", mapOf("circleId" to circleId))
        Telemetry.event("circle_leave")
    }
}

class FirebaseWishRepository @Inject constructor(private val session: FirebaseSession) : WishRepository {
    private val wishes get() = firestore().collection("wishes")

    override fun myWishes(): Flow<List<Wish>> = session.whenSignedIn(emptyList()) { uid ->
        wishes.whereEqualTo("ownerId", uid).orderBy("sortKey", Query.Direction.DESCENDING).liveList().map { docs ->
            docs.map { it.toWish() }.also { list -> Telemetry.count("wishes_count", list.count { it.status == WishStatus.ACTIVE }) }
        }
    }

    override fun visibleWishes(): Flow<List<Wish>> = session.whenSignedIn(emptyList()) { uid ->
        wishes.whereArrayContains("viewerIds", uid).orderBy("updatedAt", Query.Direction.DESCENDING).limit(300)
            .liveList().map { docs -> docs.map { it.toWish() } }
    }

    override fun wishesOf(personId: String): Flow<List<Wish>> = session.whenSignedIn(emptyList()) { uid ->
        if (personId == uid) {
            myWishes()
        } else {
            wishes.whereArrayContains("viewerIds", uid).whereEqualTo("ownerId", personId)
                .orderBy("sortKey", Query.Direction.DESCENDING).liveList().map { docs -> docs.map { it.toWish() } }
        }
    }

    override fun wish(wishId: String): Flow<Wish?> =
        wishes.document(wishId).liveDoc().map { if (it?.exists() == true) it.toWish() else null }

    override fun newWishId(): String = wishes.document().id

    override suspend fun uploadPhoto(wishId: String, jpeg: ByteArray): String {
        val uid = session.requireUid()
        val ref = Firebase.storage.reference.child("users/$uid/wishes/$wishId/${java.util.UUID.randomUUID()}.jpg")
        ref.putBytes(jpeg, com.google.firebase.storage.StorageMetadata.Builder().setContentType("image/jpeg").build()).await()
        return ref.downloadUrl.await().toString().also { Telemetry.event("photo_add") }
    }

    override suspend fun save(wishId: String, isNew: Boolean, draft: WishDraft): String {
        val uid = session.requireUid()
        val ref = wishes.document(wishId)
        val price = draft.priceAmount?.let { mapOf("amount" to it, "currency" to draft.currency) }
        val fields = mutableMapOf<String, Any?>(
            "ownerId" to uid,
            "title" to draft.title.trim(),
            "note" to draft.note.trim().ifEmpty { null },
            "urls" to listOfNotNull(draft.url.trim().ifEmpty { null }),
            "imageUrls" to draft.imageUrls.take(8),
            "price" to price,
            "store" to draft.store.trim().ifEmpty { null },
            "kind" to if (draft.kind == WishKind.IDEA) "idea" else "product",
            "priority" to draft.priority.level,
            "quantity" to 1,
            "status" to "active",
            "visibleCircleIds" to draft.visibleCircleIds,
            "updatedAt" to FieldValue.serverTimestamp(),
        )
        if (isNew) {
            fields["viewerIds"] = emptyList<String>()
            fields["sortKey"] = System.currentTimeMillis()
            fields["createdAt"] = FieldValue.serverTimestamp()
            ref.set(fields).committed()
        } else {
            fields.remove("status")
            ref.update(fields).committed()
        }
        Telemetry.event(
            if (isNew) "wish_add" else "wish_edit",
            "kind" to if (draft.kind == WishKind.IDEA) "idea" else "product",
            "priority" to draft.priority.name.lowercase(),
            "has_link" to draft.url.isNotBlank(),
            "has_photo" to draft.imageUrls.isNotEmpty(),
            "has_price" to (price != null),
            "has_note" to draft.note.isNotBlank(),
            "shared" to draft.visibleCircleIds.isNotEmpty(),
        )
        return ref.id
    }

    override suspend fun markReceived(wishId: String) {
        wishes.document(wishId).update(mapOf("status" to "received", "updatedAt" to FieldValue.serverTimestamp())).committed()
        Telemetry.event("wish_received")
    }

    override suspend fun delete(wishId: String) {
        wishes.document(wishId).delete().committed()
        Telemetry.event("wish_delete")
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun analyzePhoto(jpeg: ByteArray, locale: String): PhotoDetails {
        val image = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
        val data = runCatching {
            functions().getHttpsCallable("analyzePhoto").call(mapOf("image" to image, "locale" to locale)).await()
                .getData() as? Map<*, *> ?: emptyMap<String, Any?>()
        }.onFailure { Telemetry.event("photo_read", "success" to false) }.getOrThrow()
        Telemetry.event("photo_read", "success" to true, "is_product" to (data["isProduct"] == true), "has_price" to (data["priceAmount"] is Number))
        fun text(key: String) = (data[key] as? String)?.takeIf { it.isNotBlank() }
        return PhotoDetails(
            isProduct = data["isProduct"] as? Boolean ?: false,
            title = text("title"),
            brand = text("brand"),
            model = text("model"),
            store = text("store"),
            priceAmount = (data["priceAmount"] as? Number)?.toDouble(),
            priceCurrency = text("priceCurrency"),
            url = text("url"),
            note = text("note"),
            searchQuery = text("searchQuery"),
        )
    }

    override suspend fun unfurl(url: String, wishId: String?): LinkPreview {
        val args = mapOf("url" to url, "wishId" to wishId, "locale" to java.util.Locale.getDefault().toLanguageTag())
        val data = runCatching {
            functions().getHttpsCallable("unfurlLink").call(args).await().getData() as? Map<String, Any?> ?: emptyMap()
        }.onFailure { Telemetry.event("link_read", "success" to false) }.getOrThrow()
        val price = data["price"] as? Map<String, Any?>
        Telemetry.event("link_read", "success" to true, "has_title" to (data["title"] != null), "has_price" to (price != null))
        return LinkPreview(
            url = data["url"] as? String ?: url,
            title = data["title"] as? String,
            imageUrls = (data["imageUrls"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
            siteName = data["siteName"] as? String,
            priceAmount = (price?.get("amount") as? Number)?.toDouble(),
            priceCurrency = price?.get("currency") as? String,
            note = (data["note"] as? String)?.takeIf { it.isNotBlank() },
        )
    }
}

class FirebaseClaimRepository @Inject constructor(private val session: FirebaseSession) : ClaimRepository {
    private val claims get() = firestore().collection("claims")

    override fun claimsOnWishesOf(personId: String): Flow<Map<String, List<Claim>>> = session.whenSignedIn(emptyMap()) { uid ->
        // Never query claims on your own wishes: the rules deny it, and the UI must not show them.
        if (personId == uid) {
            flowOf(emptyMap())
        } else {
            claims.whereArrayContains("viewerIds", uid).whereEqualTo("wishOwnerId", personId).liveList()
                .map { docs -> docs.map { it.toClaim() }.groupBy { it.wishId } }
        }
    }

    override fun myClaims(): Flow<List<Claim>> = session.whenSignedIn(emptyList()) { uid ->
        claims.whereEqualTo("claimerId", uid).liveList().map { docs -> docs.map { it.toClaim() } }
    }

    override suspend fun claim(wish: Wish) {
        val uid = session.requireUid()
        require(wish.ownerId != uid) { "You can't claim your own wish." }
        val wishDoc = firestore().collection("wishes").document(wish.id).get().await()
        val viewers = (wishDoc.get("viewerIds") as? List<*>)?.filterIsInstance<String>().orEmpty()
        val myName = firestore().collection("users").document(uid).get().await().getString("displayName").orEmpty()
        claims.document("${wish.id}_$uid").set(
            mapOf(
                "wishId" to wish.id, "wishOwnerId" to wish.ownerId, "claimerId" to uid, "claimerName" to myName,
                "viewerIds" to viewers, "status" to "reserved", "quantity" to 1,
                "createdAt" to FieldValue.serverTimestamp(), "updatedAt" to FieldValue.serverTimestamp(),
            ),
        ).await()
        Telemetry.event("gift_claim")
    }

    override suspend fun setPurchased(wishId: String, purchased: Boolean) {
        claims.document("${wishId}_${session.requireUid()}")
            .update(mapOf("status" to if (purchased) "purchased" else "reserved", "updatedAt" to FieldValue.serverTimestamp())).await()
        Telemetry.event("gift_bought", "bought" to purchased)
    }

    override suspend fun release(wishId: String) {
        claims.document("${wishId}_${session.requireUid()}").delete().await()
        Telemetry.event("gift_unclaim")
    }
}

class FirebaseOccasionRepository @Inject constructor(private val session: FirebaseSession) : OccasionRepository {
    private val occasions get() = firestore().collection("occasions")

    override fun occasions(): Flow<List<Occasion>> = session.whenSignedIn(emptyList()) { uid ->
        combine(
            occasions.whereEqualTo("ownerId", uid).liveList(),
            occasions.whereArrayContains("viewerIds", uid).liveList(),
        ) { mine, shared -> (mine + shared).distinctBy { it.id }.map { it.toOccasion() } }
    }

    override suspend fun save(occasion: Occasion): String {
        val uid = session.requireUid()
        val ref = if (occasion.id.isEmpty()) occasions.document() else occasions.document(occasion.id)
        val data = mutableMapOf<String, Any?>(
            "ownerId" to uid,
            "personId" to (occasion.personId ?: uid),
            "kind" to occasion.kind.name.lowercase(),
            "title" to occasion.title,
            "month" to occasion.month,
            "day" to occasion.day,
            "year" to occasion.year,
            "recurrence" to if (occasion.yearly) "yearly" else "once",
            "visibleCircleIds" to occasion.visibleCircleIds,
        )
        if (occasion.id.isEmpty()) {
            data["viewerIds"] = emptyList<String>()
            ref.set(data).committed()
        } else {
            ref.update(data).committed()
        }
        Telemetry.event(if (occasion.id.isEmpty()) "date_add" else "date_edit", "kind" to occasion.kind.name.lowercase())
        return ref.id
    }

    override suspend fun delete(occasionId: String) {
        occasions.document(occasionId).delete().committed()
        Telemetry.event("date_delete")
    }
}
