package com.thinkofme.feature.wishes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.thinkofme.core.data.AuthRepository
import com.thinkofme.core.data.CircleRepository
import com.thinkofme.core.data.ClaimRepository
import com.thinkofme.core.data.ObserveOverview
import com.thinkofme.core.data.OccasionRepository
import com.thinkofme.core.data.ProfileRepository
import com.thinkofme.core.data.Today
import com.thinkofme.core.data.WishRepository
import com.thinkofme.core.model.ALL_CIRCLES
import com.thinkofme.core.model.Circle
import com.thinkofme.core.model.Claim
import com.thinkofme.core.model.Person
import com.thinkofme.core.model.TextLimits
import com.thinkofme.core.model.UpcomingOccasion
import com.thinkofme.core.model.Wish
import com.thinkofme.core.model.WishDraft
import com.thinkofme.core.model.WishStatus
import com.thinkofme.core.model.clip
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

// ---------- person ----------

data class PersonUiState(
    val loading: Boolean = true,
    val person: Person? = null,
    val isMe: Boolean = false,
    val wishes: List<Wish> = emptyList(),
    /** Wish ids someone is getting. Always empty when viewing your own list. */
    val wrappedIds: Set<String> = emptySet(),
    val nextOccasion: UpcomingOccasion? = null,
)

@HiltViewModel
class PersonViewModel @Inject constructor(
    savedState: SavedStateHandle,
    profiles: ProfileRepository,
    wishes: WishRepository,
    claims: ClaimRepository,
    occasions: OccasionRepository,
    auth: AuthRepository,
    today: Today,
) : ViewModel() {
    private val personId = savedState.toRoute<PersonRoute>().personId

    val state: StateFlow<PersonUiState> = combine(
        profiles.people(),
        wishes.wishesOf(personId),
        claims.claimsOnWishesOf(personId),
        occasions.occasions(),
        auth.session,
    ) { people, list, claimMap, occasionList, session ->
        val isMe = session?.id == personId
        PersonUiState(
            loading = false,
            person = people[personId],
            isMe = isMe,
            wishes = list.filter { it.status == WishStatus.ACTIVE },
            wrappedIds = if (isMe) emptySet() else claimMap.keys,
            nextOccasion = ObserveOverview.upcoming(occasionList.filter { (it.personId ?: it.ownerId) == personId }, people, today()).firstOrNull(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PersonUiState())
}

// ---------- wish detail ----------

data class WishUiState(
    val loading: Boolean = true,
    val wish: Wish? = null,
    val owner: Person? = null,
    val isMine: Boolean = false,
    val claims: List<Claim> = emptyList(),
    val myClaim: Claim? = null,
    val busy: Boolean = false,
    val error: Boolean = false,
)

@HiltViewModel
class WishViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val wishes: WishRepository,
    private val claims: ClaimRepository,
    profiles: ProfileRepository,
    auth: AuthRepository,
) : ViewModel() {
    private val wishId = savedState.toRoute<WishRoute>().wishId
    private val ownerId = savedState.toRoute<WishRoute>().ownerId
    private val transient = MutableStateFlow(false to false) // busy, error

    val state: StateFlow<WishUiState> = combine(
        wishes.wish(wishId),
        profiles.people(),
        claims.claimsOnWishesOf(ownerId),
        auth.session,
        transient,
    ) { wish, people, claimMap, session, (busy, error) ->
        val isMine = wish?.ownerId == session?.id
        // Defense in depth: never surface claims to the wish's owner.
        val visibleClaims = if (isMine) emptyList() else claimMap[wishId].orEmpty()
        WishUiState(
            loading = false,
            wish = wish,
            owner = wish?.let { people[it.ownerId] },
            isMine = isMine,
            claims = visibleClaims,
            myClaim = visibleClaims.firstOrNull { it.claimerId == session?.id },
            busy = busy,
            error = error,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WishUiState())

    fun toggleClaim() = run {
        val current = state.value
        val wish = current.wish ?: return@run
        if (current.myClaim == null) claims.claim(wish) else claims.release(wish.id)
    }

    fun setBought(bought: Boolean) = run { claims.setPurchased(wishId, bought) }

    fun markReceived() = run { wishes.markReceived(wishId) }

    fun dismissError() = transient.update { it.first to false }

    fun delete(onDeleted: () -> Unit) = run {
        wishes.delete(wishId)
        onDeleted()
    }

    private fun run(block: suspend () -> Unit) {
        viewModelScope.launch {
            transient.value = true to false
            val ok = runCatching { block() }.isSuccess
            transient.value = false to !ok
        }
    }
}

// ---------- my list ----------

data class MyListUiState(val loading: Boolean = true, val wishes: List<Wish> = emptyList(), val me: Person? = null)

@HiltViewModel
class MyListViewModel @Inject constructor(wishes: WishRepository, profiles: ProfileRepository) : ViewModel() {
    val state: StateFlow<MyListUiState> = combine(wishes.myWishes(), profiles.me()) { list, me ->
        MyListUiState(false, list.filter { it.status == WishStatus.ACTIVE }, me)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MyListUiState())
}

// ---------- edit wish ----------

/**
 * The values a photo read put into the draft (null = that field was not filled), plus the
 * currency it replaced. Clearing only removes values the user has not changed since.
 */
data class PhotoFill(
    val title: String? = null,
    val priceText: String? = null,
    val currency: String? = null,
    val previousCurrency: String? = null,
    val store: String? = null,
    val url: String? = null,
    val note: String? = null,
    /** Photos added along with the details (from a link). */
    val images: List<String>? = null,
) {
    val isEmpty: Boolean get() = listOf(title, priceText, store, url, note).all { it == null } && images.isNullOrEmpty()

    /** Both fills together; the earlier one wins where both filled the same field. */
    operator fun plus(other: PhotoFill?): PhotoFill = if (other == null) this else PhotoFill(
        title = title ?: other.title,
        priceText = priceText ?: other.priceText,
        currency = if (priceText != null) currency else other.currency,
        previousCurrency = if (priceText != null) previousCurrency else other.previousCurrency,
        store = store ?: other.store,
        url = url ?: other.url,
        note = note ?: other.note,
        images = (images.orEmpty() + other.images.orEmpty()).distinct().ifEmpty { null },
    )
}

/** Where the last automatic fill came from, for the "Filled in from…" line. */
enum class FillSource { PHOTO, LINK }

data class EditWishUiState(
    val draft: WishDraft = WishDraft(),
    val circles: List<Circle> = emptyList(),
    /** The first list of circles has arrived. */
    val circlesLoaded: Boolean = false,
    val isNew: Boolean = true,
    val unfurling: Boolean = false,
    val unfurlFailed: Boolean = false,
    val uploadingPhoto: Boolean = false,
    /** The photo is being read for product details. */
    val readingPhoto: Boolean = false,
    /** The photo being read, shown under the magnifying glass while it works. */
    val readingPhotoJpeg: ByteArray? = null,
    /** What was filled in from the photo, so it can be cleared again. Null when nothing was. */
    val photoFill: PhotoFill? = null,
    val fillSource: FillSource = FillSource.PHOTO,
    /** Upload URL of the photo the details were read from. */
    val analyzedPhotoUrl: String? = null,
    /** The photo the details came from was removed: ask whether to clear them too. */
    val askClearAfterRemove: Boolean = false,
    /** A web search that should find the photographed product, when no link is known. */
    val photoSearchQuery: String? = null,
    val saving: Boolean = false,
    /** A new wish asks who should see it after Save is tapped, before anything is written. */
    val askingCircles: Boolean = false,
    val saved: Boolean = false,
    val error: Boolean = false,
)

@HiltViewModel
class EditWishViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val wishes: WishRepository,
    circles: CircleRepository,
) : ViewModel() {
    private val route = savedState.toRoute<EditWishRoute>()

    /** Stable id for this wish, also for a new one, so photos can be stored under it. */
    private val wishId: String = route.wishId ?: savedState.get<String>("draftWishId") ?: wishes.newWishId().also { savedState["draftWishId"] = it }
    // New wishes are shared with all of your circles (including future ones) by default.
    private val _state = MutableStateFlow(EditWishUiState(isNew = route.wishId == null, draft = WishDraft(visibleCircleIds = listOf(ALL_CIRCLES))))
    val state: StateFlow<EditWishUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            circles.circles().collect { list ->
                _state.update { it.copy(circles = list, circlesLoaded = true) }
            }
        }
        route.wishId?.let { id ->
            viewModelScope.launch {
                val wish = wishes.wish(id).first() ?: return@launch
                _state.update {
                    it.copy(
                        draft = WishDraft(
                            title = wish.title, note = wish.note.orEmpty(), url = wish.urls.firstOrNull().orEmpty(),
                            imageUrls = wish.imageUrls, priceText = wish.price?.amount?.let(::formatAmount).orEmpty(),
                            currency = wish.price?.currency ?: "USD", store = wish.store.orEmpty(), kind = wish.kind,
                            priority = wish.priority, visibleCircleIds = wish.visibleCircleIds,
                        ),
                    )
                }
            }
        }
        route.sharedText?.let { text -> extractUrl(text)?.let { url -> update { copy(url = url) }; unfurl() } }
    }

    fun update(change: WishDraft.() -> WishDraft) = _state.update { it.copy(draft = it.draft.change(), error = false) }

    /** "All my circles" and specific circles are mutually exclusive choices. */
    fun toggleCircle(id: String) = update {
        copy(visibleCircleIds = toggleVisibility(visibleCircleIds, id))
    }

    private var lastUnfurledUrl: String? = null
    private var urlJob: kotlinx.coroutines.Job? = null

    /** Typing or pasting a link reads it automatically once it looks complete. */
    fun onUrlChanged(text: String) {
        update { copy(url = text) }
        urlJob?.cancel()
        val url = extractUrl(text) ?: return
        // Wait until it looks like a whole address, so typing by hand doesn't fire half-way.
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return
        if (!host.contains('.') || url == lastUnfurledUrl) return
        urlJob = viewModelScope.launch {
            kotlinx.coroutines.delay(700)
            unfurl()
        }
    }

    /** Fetch title, photo, price and store for the link. Fields the user already typed win. */
    fun unfurl() {
        val url = extractUrl(_state.value.draft.url.trim()) ?: return
        if (_state.value.unfurling && url == lastUnfurledUrl) return
        lastUnfurledUrl = url
        viewModelScope.launch {
            _state.update { it.copy(unfurling = true, unfurlFailed = false) }
            val result = runCatching { wishes.unfurl(url, wishId) }.getOrNull()
            _state.update { s ->
                if (result == null) {
                    s.copy(unfurling = false, unfurlFailed = true)
                } else {
                    val merged = mergeLink(s.draft, result)
                    val fill = photoFillBetween(s.draft, merged)
                    s.copy(
                        unfurling = false,
                        unfurlFailed = result.title == null && result.imageUrls.isEmpty(),
                        draft = merged,
                        photoFill = s.photoFill?.plus(fill) ?: fill,
                        fillSource = if (fill != null) FillSource.LINK else s.fillSource,
                    )
                }
            }
        }
    }

    /** Adds a photo (already downscaled to a JPEG) to the wish, and reads details from it. */
    fun addPhoto(jpeg: ByteArray) {
        if (_state.value.draft.imageUrls.size >= 8) return
        val reads = needsDetails(_state.value.draft) && !_state.value.readingPhoto
        if (reads) readPhoto(jpeg)
        viewModelScope.launch {
            _state.update { it.copy(uploadingPhoto = true, error = false) }
            val url = runCatching { wishes.uploadPhoto(wishId, jpeg) }.getOrNull()
            _state.update { s ->
                if (url == null) {
                    s.copy(uploadingPhoto = false, error = true)
                } else {
                    s.copy(
                        uploadingPhoto = false,
                        draft = s.draft.copy(imageUrls = listOf(url) + s.draft.imageUrls),
                        analyzedPhotoUrl = if (reads) url else s.analyzedPhotoUrl,
                    )
                }
            }
        }
    }

    private var readJob: kotlinx.coroutines.Job? = null

    private fun readPhoto(jpeg: ByteArray) {
        readJob = viewModelScope.launch {
            _state.update { it.copy(readingPhoto = true, readingPhotoJpeg = jpeg) }
            val details = runCatching { wishes.analyzePhoto(jpeg, java.util.Locale.getDefault().toLanguageTag()) }.getOrNull()
            _state.update { s ->
                if (details == null || !details.isProduct) {
                    s.copy(readingPhoto = false, readingPhotoJpeg = null)
                } else {
                    val merged = mergePhotoDetails(s.draft, details)
                    s.copy(
                        readingPhoto = false,
                        readingPhotoJpeg = null,
                        photoFill = photoFillBetween(s.draft, merged)?.let { fill -> s.photoFill?.plus(fill) ?: fill } ?: s.photoFill,
                        fillSource = FillSource.PHOTO,
                        photoSearchQuery = details.searchQuery.takeIf { merged.url.isBlank() },
                        draft = merged,
                    )
                }
            }
            if (_state.value.draft.url.startsWith("http") && _state.value.draft.imageUrls.size <= 1) unfurl()
        }
    }

    /** Removing the photo the details came from stops a read in progress, or offers to clear them. */
    fun removePhoto(url: String) {
        val s = _state.value
        val isSource = url == s.analyzedPhotoUrl
        if (isSource && s.readingPhoto) {
            readJob?.cancel()
            _state.update { it.copy(readingPhoto = false, readingPhotoJpeg = null, analyzedPhotoUrl = null) }
        }
        _state.update {
            it.copy(
                draft = it.draft.copy(imageUrls = it.draft.imageUrls - url),
                askClearAfterRemove = isSource && it.photoFill != null,
                analyzedPhotoUrl = if (isSource) null else it.analyzedPhotoUrl,
            )
        }
    }

    /** Takes back what the photo filled in (fields the user has since edited stay). */
    fun clearPhotoDetails() {
        _state.update { s ->
            val fill = s.photoFill ?: return@update s.copy(askClearAfterRemove = false)
            s.copy(draft = clearPhotoFill(s.draft, fill), photoFill = null, photoSearchQuery = null, askClearAfterRemove = false)
        }
    }

    fun keepPhotoDetails() = _state.update { it.copy(askClearAfterRemove = false) }

    /**
     * Save button on the form. A new wish picks its circles in a prompt first; without any
     * circles there is nothing to pick, so it saves straight away (all circles, as before).
     */
    fun saveTapped() {
        val s = _state.value
        if (!s.draft.isValid || s.saving || s.unfurling || s.readingPhoto) return
        if (s.isNew && (!s.circlesLoaded || s.circles.isNotEmpty())) {
            _state.update { it.copy(askingCircles = true, error = false) }
        } else {
            save()
        }
    }

    /** The circles prompt was closed without saving: back to the form, nothing written. */
    fun dismissCirclesPrompt() {
        if (_state.value.saving) return
        _state.update { it.copy(askingCircles = false) }
    }

    fun save() {
        val s = _state.value
        if (!s.draft.isValid || s.saving || s.unfurling || s.readingPhoto) return
        viewModelScope.launch {
            _state.update { it.copy(saving = true, error = false) }
            val ok = runCatching { wishes.save(wishId, isNew = route.wishId == null, draft = s.draft) }.isSuccess
            _state.update { it.copy(saving = false, saved = ok, error = !ok) }
        }
    }

    companion object {
        fun toggleVisibility(current: List<String>, id: String): List<String> = when {
            id == ALL_CIRCLES -> if (ALL_CIRCLES in current) emptyList() else listOf(ALL_CIRCLES)
            id in current -> current - id
            else -> current - ALL_CIRCLES + id
        }

        /** Only spend a photo read when there is something left to fill in. */
        fun needsDetails(draft: WishDraft): Boolean =
            draft.title.isBlank() || draft.priceText.isBlank() || draft.store.isBlank()

        /** What [merged] filled in compared with [before], or null if nothing changed. */
        fun photoFillBetween(before: WishDraft, merged: WishDraft): PhotoFill? {
            fun filled(old: String, new: String) = new.takeIf { old.isBlank() && new.isNotBlank() }
            val priceFilled = filled(before.priceText, merged.priceText)
            val fill = PhotoFill(
                title = filled(before.title, merged.title),
                priceText = priceFilled,
                currency = merged.currency.takeIf { priceFilled != null },
                previousCurrency = before.currency.takeIf { priceFilled != null },
                store = filled(before.store, merged.store),
                url = filled(before.url, merged.url),
                note = filled(before.note, merged.note),
                images = (merged.imageUrls - before.imageUrls.toSet()).ifEmpty { null },
            )
            return fill.takeUnless { it.isEmpty }
        }

        /** Empties each field still holding what the photo put there. */
        fun clearPhotoFill(draft: WishDraft, fill: PhotoFill): WishDraft {
            fun clear(current: String, filled: String?) = if (filled != null && current == filled) "" else current
            val priceCleared = fill.priceText != null && draft.priceText == fill.priceText
            return draft.copy(
                title = clear(draft.title, fill.title),
                priceText = clear(draft.priceText, fill.priceText),
                currency = if (priceCleared && draft.currency == fill.currency) fill.previousCurrency ?: draft.currency else draft.currency,
                store = clear(draft.store, fill.store),
                url = clear(draft.url, fill.url),
                note = clear(draft.note, fill.note),
                imageUrls = draft.imageUrls - fill.images.orEmpty().toSet(),
            )
        }

        /** Fills empty fields from a link preview. Anything the user typed wins. */
        fun mergeLink(draft: WishDraft, link: com.thinkofme.core.data.LinkPreview): WishDraft {
            val takePrice = draft.priceText.isBlank() && link.priceAmount != null
            return draft.copy(
                title = draft.title.ifBlank { link.title.orEmpty().clip(TextLimits.WISH_TITLE) },
                imageUrls = draft.imageUrls.ifEmpty { link.imageUrls.take(4) },
                priceText = if (takePrice) formatAmount(link.priceAmount!!) else draft.priceText,
                currency = if (takePrice) link.priceCurrency ?: draft.currency else draft.currency,
                store = draft.store.ifBlank { link.siteName.orEmpty().clip(TextLimits.STORE) },
                note = draft.note.ifBlank { link.note.orEmpty().clip(TextLimits.WISH_NOTE) },
            )
        }

        /** Fills empty fields from what was read off the photo. Anything the user typed wins. */
        fun mergePhotoDetails(draft: WishDraft, details: com.thinkofme.core.data.PhotoDetails): WishDraft {
            val title = details.title ?: listOfNotNull(details.brand, details.model).joinToString(" ").ifBlank { null }
            val takePrice = draft.priceText.isBlank() && details.priceAmount != null
            return draft.copy(
                title = draft.title.ifBlank { title.orEmpty().clip(TextLimits.WISH_TITLE) },
                priceText = if (takePrice) formatAmount(details.priceAmount!!) else draft.priceText,
                currency = if (takePrice) details.priceCurrency ?: draft.currency else draft.currency,
                store = draft.store.ifBlank { details.store.orEmpty().clip(TextLimits.STORE) },
                url = draft.url.ifBlank { details.url.orEmpty() },
                note = draft.note.ifBlank { details.note.orEmpty().clip(TextLimits.WISH_NOTE) },
            )
        }

        private val urlRegex = Regex("""https?://\S+""")
        fun extractUrl(text: String): String? = urlRegex.find(text)?.value?.trimEnd('.', ',', ')', '"')
        fun formatAmount(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, value)
    }
}
