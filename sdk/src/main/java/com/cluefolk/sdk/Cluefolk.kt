package com.cluefolk.sdk

import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import java.util.Locale
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Initialize starts on main; storage loads in the background. Callbacks run on main. */
object Cluefolk {
    const val DEFAULT_API_URL = "https://cluefolk.com"
    /** The SDK version, as published to Maven Central. */
    const val VERSION = BuildConfig.SDK_VERSION

    /**
     * Only the project ID is required. The widget is built into the SDK and the
     * logo is the app's own icon unless [logoResource] names a drawable or mipmap.
     */
    data class Options @JvmOverloads constructor(
        val projectId: String,
        val apiUrl: String = DEFAULT_API_URL,
        val logoResource: String? = null,
    )

    fun interface Callback {
        fun complete(error: String?)
    }

    fun interface IdentityCallback {
        fun complete(token: String?, error: String?)
    }

    /**
     * Gives the SDK a fresh identity token from the game backend. It is asked once when support
     * opens while the player is anonymous, and when a new session is needed. Complete with a
     * token, or with an error when the player is not signed in to the game; support then stays
     * anonymous. An answer that takes longer than 15 seconds counts as an error.
     */
    fun interface IdentityTokenProvider {
        fun getToken(callback: IdentityCallback)
    }

    interface EventListener {
        fun onCluefolkReady()
        fun onCluefolkOpened()
        fun onCluefolkClosed()
        fun onCluefolkUnreadChanged(count: Int)
        fun onCluefolkConversationCreated(conversationId: String)
        fun onCluefolkConversationStatusChanged(conversationId: String, status: String)
        fun onCluefolkMessageSent(conversationId: String, messageId: String)
        fun onCluefolkError(code: String)
    }

    fun interface UnreadCallback {
        fun complete(count: Int, error: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newSingleThreadExecutor()
    private val storageIO = Executors.newSingleThreadExecutor()
    private var storageTransfers: StorageTransfers? = null
    private lateinit var context: Application
    internal var options: Options? = null
        private set

    private var session: Session? = null
    private var lastVerifiedExternalId: String? = null
    // The anonymous player of this install whose drafts and image copies move to the
    // verified player when the server reports a merge.
    private var anonymousPlayerId: String? = null
    private var installSecret: String? = null
    private var sliding = false
    @Volatile private var ready = false
    private var generation = UUID.randomUUID().toString()
    @Volatile private var lifetime = UUID.randomUUID().toString()
    private var provider: IdentityTokenProvider? = null
    private var refreshWaiters: MutableList<(String?) -> Unit>? = null
    // A sign-in with an identity token in flight; repeated calls for the same subject join it.
    private class SignIn(val subject: String?, val callbacks: MutableList<(String?) -> Unit>)
    private var pendingSignIn: SignIn? = null
    private var identityRevision = UUID.randomUUID().toString()
    private var activityReference: WeakReference<SupportActivity>? = null
    internal var activity: SupportActivity?
        get() = activityReference?.get()
        set(value) {
            activityReference = value?.let { WeakReference(it) }
        }

    private var supportRequestId: String? = null
    private var supportViewReference: WeakReference<SupportView>? = null
    private var supportView: SupportView?
        get() = supportViewReference?.get()
        set(value) { supportViewReference = value?.let { WeakReference(it) } }
    private var supportOpened = false
    private var navigation = BridgeMessages.navigation("home")
    // The game's own player ID for anonymous players: null until the game sets one, "" once cleared.
    private var gamePlayerId: String? = null
    private var gamePlayerIdSending = false
    private var language = Locale.getDefault().toLanguageTag()
    private var metadata = JSONObject()
    private var foregroundActivities = 0
    private var unreadRefreshing = false
    private var unreadCount: Int? = null
    private var unreadObservedAt: Long? = null
    private var initialHistory: JSONObject? = null
    private var historySyncId = UUID.randomUUID().toString()
    private var eventCursor: String? = null
    private var pendingPush: Pair<WeakReference<Activity>, JSONObject>? = null
    private val unreadPoll = object : Runnable {
        override fun run() {
            if (!ready || foregroundActivities == 0) return
            val observed = unreadObservedAt
            if (observed == null || android.os.SystemClock.elapsedRealtime() - observed >= 30_000)
                refreshUnreadCount()
            main.postDelayed(this, 30_000)
        }
    }
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            foregroundActivities++
            if (foregroundActivities == 1) {
                main.removeCallbacks(unreadPoll)
                main.post(unreadPoll)
            }
        }
        override fun onActivityStopped(activity: Activity) {
            foregroundActivities = (foregroundActivities - 1).coerceAtLeast(0)
            if (foregroundActivities == 0) main.removeCallbacks(unreadPoll)
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    // The theme from setAppearance; null is the default. Its rotation decides how support turns.
    private var theme: Appearance? = null
    private var logo: String? = null
    private val accountData = AccountData()
    private var listener: EventListener? = null
    private var attributeSending = false
    private var attributeRevision = 0L
    private var attributeScheduled = false

    @JvmStatic
    fun initialize(app: Context, config: Options) {
        checkMain()
        check(options == null) { "Cluefolk is already initialized" }
        require(trusted(config.apiUrl) && config.projectId.isNotBlank()) { "An HTTPS API origin is required" }
        val application = requireNotNull(app.applicationContext as? Application)
        val sessionTransfers = transfers(application, config)
        val packageInfo = application.packageManager.getPackageInfo(application.packageName, 0)
        val startupMetadata = JSONObject()
            .put("platform", "android").put("sdkVersion", VERSION).put("language", language)
            .put("osVersion", Build.VERSION.RELEASE.take(128))
            .put("deviceModel", (Build.MANUFACTURER + " " + Build.MODEL).take(256))
            .put("appVersion", packageInfo.versionName.orEmpty().take(128))
            .put("appBuild", if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode.toString() else JSONObject.NULL)
        val activityStarted = app is Activity && app.window?.decorView?.isAttachedToWindow == true
        application.registerActivityLifecycleCallbacks(lifecycle)
        context = application
        options = config
        storageTransfers = sessionTransfers
        metadata = startupMetadata
        foregroundActivities = if (activityStarted) 1 else 0
        val expected = lifetime
        network.execute {
            val saved = unseal(application, "cluefolk", "session", config)
                ?.let { runCatching { Session.parse(it, it.getLong("expires")) }.getOrNull() }
            val stored = saved?.takeIf { it.expires > System.currentTimeMillis() }
            val verified = unseal(application, "cluefolk", "verified", config)?.optString("externalUserId")
            val secret = try {
                loadInstallSecret(application, config)
            } catch (_: Exception) {
                main.post {
                    if (lifetime != expected) return@post
                    val observer = listener
                    shutdown()
                    observer?.onCluefolkError("INITIALIZATION_FAILED")
                }
                return@execute
            }
            val icon = gameIcon(application, config.logoResource)
            main.post {
                if (lifetime != expected) return@post
                logo = icon
                session = stored
                saved?.let { accountData.adopt(it, emptyList()) }
                // An expired anonymous session still names the player whose local data a merge moves.
                anonymousPlayerId = saved?.takeIf { it.kind == "anonymous" }?.playerId
                lastVerifiedExternalId = verified?.ifEmpty { null }
                installSecret = secret
                ready = true
                drainAccountTransfers()
                listener?.onCluefolkReady()
                main.post(unreadPoll)
                consumePendingPush()
                syncGamePlayerId()
            }
        }
    }

    @JvmStatic
    fun isReady(): Boolean = ready

    /** Optional: without a provider support starts anonymously; null removes it. */
    @JvmStatic
    fun setIdentityTokenProvider(value: IdentityTokenProvider?) {
        onMain {
            provider = value
        }
    }

    @JvmStatic
    fun setEventListener(value: EventListener?) {
        onMain {
            listener = value
            if (ready) value?.onCluefolkReady()
        }
    }

    /** Releases callbacks and transient state while preserving the stored session. */
    @JvmStatic
    fun shutdown() {
        onMain {
            lifetime = UUID.randomUUID().toString()
            if (options != null) context.unregisterActivityLifecycleCallbacks(lifecycle)
            foregroundActivities = 0
            main.removeCallbacks(unreadPoll)
            pendingPush = null
            ready = false
            listener = null
            provider = null
            reset(clearCredentials = false)
            installSecret = null
            theme = null
            logo = null
            options = null
            storageTransfers = null
        }
    }

    /**
     * Signs the player in with an identity token from the game backend. The current session stays
     * in use until the new one is ready, so a failure leaves it as it was. When the player is
     * already signed in as the token's `sub`, this completes at once without a request, and calls
     * for the same player while one is in flight share its result.
     */
    @JvmStatic
    fun loginWithIdentity(token: String, callback: Callback) {
        onMain {
            if (!ready) {
                callback.complete("NOT_READY")
                return@onMain
            }
            val currentLifetime = lifetime
            signIn(token, closePrevious = true) { error ->
                if (lifetime == currentLifetime) callback.complete(error)
            }
        }
    }

    // Creates a verified session and swaps it in only on success; the latest call wins. With
    // [closePrevious] (the game's own sign-in) support shown or opening for the previous session
    // closes; the provider sign-in of an opening support screen keeps it going with the new session.
    private fun signIn(token: String, closePrevious: Boolean, callback: (String?) -> Unit) {
        val subject = IdentityToken.subject(token)
        val pending = pendingSignIn
        if (IdentityToken.alreadySignedIn(session, subject, System.currentTimeMillis())) {
            identityRevision = UUID.randomUUID().toString()
            pendingSignIn = null
            callback(null)
            return
        }
        if (pending != null && subject != null && pending.subject == subject) {
            pending.callbacks.add(callback)
            return
        }
        val attempt = SignIn(subject, mutableListOf(callback))
        identityRevision = UUID.randomUUID().toString()
        pendingSignIn = attempt
        val expected = generation
        createSession(token, null, expected) { created, error ->
            val latest = pendingSignIn === attempt
            if (latest) pendingSignIn = null
            val result = when {
                // A later sign-in or a logout came first.
                !latest || generation != expected -> {
                    if (created != null) discard(created)
                    "ACCOUNT_CHANGED"
                }
                created == null -> error
                else -> install(created, replace = true, closePrevious = closePrevious)
            }
            attempt.callbacks.forEach { it(result) }
            if (result == null) consumePendingPush()
        }
    }

    /** A new session, pending installation. */
    private class Created(
        val configuration: Options,
        val session: Session,
        val unread: Int,
        val history: JSONObject?,
        val cursor: String?,
        val mergeSources: List<String>,
    )

    /**
     * POST /sessions with [identityToken], otherwise /sessions/anonymous; both carry the install secret.
     * An anonymous session claims the game's player ID, else [claimed] (the last verified external ID).
     * Read the durable merge receipts before [callback]. A session that cannot be installed or
     * arrives after an account change is logged out again.
     */
    private fun createSession(identityToken: String?, claimed: String?, expected: String, callback: (Created?, String?) -> Unit) {
        val config = options ?: return callback(null, "NOT_INITIALIZED")
        val secret = installSecret ?: return callback(null, "NOT_READY")
        val body = JSONObject().put("projectId", config.projectId).put("installSecret", secret)
        if (identityToken != null) body.put("identityToken", identityToken)
        else (gamePlayerId ?: claimed)?.takeIf { it.isNotEmpty() }?.let { body.put("claimedExternalId", it) }
        val path = if (identityToken != null) "/sessions" else "/sessions/anonymous"
        request(path, body = body, configuration = config) { result, error ->
            val token = result?.optString("sessionToken")?.takeIf { error == null && it.isNotEmpty() }
            fun fail(code: String) {
                if (token != null) revoke(token, config)
                callback(null, code)
            }
            if (generation != expected) return@request fail("ACCOUNT_CHANGED")
            if (error == "HTTP_403" && errorCode(result) == "IDENTITY_REQUIRED") return@request callback(null, "IDENTITY_REQUIRED")
            if (error != null || result == null) return@request callback(null, error ?: "INVALID_RESPONSE")
            val stored: Session
            val unread: Int
            try {
                stored = Session.parse(result, Timestamps.parseRfc3339(result.getString("sessionExpiresAt")))
                unread = parseUnreadCount(result.opt("unreadCount"))
            } catch (_: Exception) {
                return@request fail("INVALID_RESPONSE")
            }
            loadLocalMerges(stored, config, expected) { sources, mergeError ->
                if (mergeError != null) return@loadLocalMerges fail(mergeError)
                val history = completeHistory(result.optJSONObject("history"))
                val cursor = BridgeMessages.eventCursor(result.opt("eventCursor"))
                callback(Created(config, stored, unread, history, cursor, sources), null)
            }
        }
    }

    private fun discard(created: Created) {
        revoke(created.session.token, created.configuration)
    }

    private fun revoke(token: String, configuration: Options) {
        request("/sessions/logout", token = token, configuration = configuration) { _, _ -> }
    }

    /**
     * Makes [created] the current session. [replace] marks a sign-in that supersedes the current
     * session: work in flight for the previous one is dropped and its credential revoked. Returns
     * an error code when the session cannot be stored; the previous one then stays.
     */
    private fun install(created: Created, replace: Boolean, closePrevious: Boolean): String? {
        val config = created.configuration
        if (options !== config) {
            discard(created)
            return "ACCOUNT_CHANGED"
        }
        val stored = created.session
        val previous = session
        try {
            for (anonymous in created.mergeSources) {
                checkNotNull(storageTransfers).enqueue(namespace(config, anonymous), namespace(config, stored.playerId))
            }
            persist(stored)
            if (stored.kind == "verified") seal(context, "cluefolk", "verified", config,
                JSONObject().put("externalUserId", stored.externalUserId))
        } catch (_: Exception) {
            runCatching {
                if (previous != null) persist(previous)
                else context.getSharedPreferences("cluefolk", Context.MODE_PRIVATE).edit { remove("session") }
            }
            discard(created)
            return "SESSION_STORAGE_FAILED"
        }
        var waiters: List<(String?) -> Unit>? = null
        if (replace) {
            generation = UUID.randomUUID().toString()
            waiters = refreshWaiters
            refreshWaiters = null
            sliding = false
            unreadRefreshing = false
            gamePlayerIdSending = false
            attributeScheduled = false
            attributeSending = false
            if (previous != null && previous.token != stored.token) revoke(previous.token, config)
        }
        // Every adoption, including automatic renewal and recovery after 401,
        // checks the owner before any buffered values can use the new token.
        val continuingAccount = accountData.adopt(stored, created.mergeSources)
        // An existing WebView holds account-bound caches. A different player
        // starts with a fresh view, including after implicit session recovery.
        val requestToClose = supportRequestId?.takeIf {
            (replace && closePrevious) || (!continuingAccount && supportView != null)
        }
        session = stored
        if (stored.kind == "verified") lastVerifiedExternalId = stored.externalUserId
        if (stored.kind == "anonymous") anonymousPlayerId = stored.playerId
        else if (anonymousPlayerId in created.mergeSources) {
            anonymousPlayerId = null
        }
        drainAccountTransfers()
        initialHistory = created.history
        historySyncId = UUID.randomUUID().toString()
        eventCursor = created.cursor
        scheduleAttributes()
        syncGamePlayerId()
        val installedGeneration = generation
        // A game listener can call back into the SDK, so publish events after installing the session.
        notifyUnreadChanged(created.unread)
        if (requestToClose != null && supportRequestId == requestToClose) closeSupport()
        waiters?.forEach { it("ACCOUNT_CHANGED") }
        return if (generation == installedGeneration) null else "ACCOUNT_CHANGED"
    }

    /** Repeatable after a lost login response or a failed local storage update. */
    private fun loadLocalMerges(
        account: Session, configuration: Options, expected: String,
        completion: (List<String>, String?) -> Unit,
    ) {
        if (account.kind != "verified") return completion(emptyList(), null)
        val sources = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        fun page(cursor: String) {
            val path = "/sessions/merges" + if (cursor.isEmpty()) "" else "?cursor=" + Uri.encode(cursor)
            request(path, "GET", account.token, configuration = configuration) { result, error ->
                if (generation != expected) return@request completion(emptyList(), "ACCOUNT_CHANGED")
                if (error != null || result == null) return@request completion(emptyList(), error ?: "INVALID_RESPONSE")
                val data = runCatching { LocalMergePage(result).also {
                    require(account.playerId !in it.sources && (it.next.isEmpty() || cursors.add(it.next)))
                } }.getOrNull() ?: return@request completion(emptyList(), "INVALID_RESPONSE")
                sources.addAll(data.sources)
                if (data.next.isEmpty()) completion(sources.sorted(), null) else page(data.next)
            }
        }
        page("")
    }

    internal fun historyPage(syncId: String, index: Int): JSONObject {
        require(syncId == historySyncId && index == 0)
        return requireNotNull(initialHistory)
    }

    /**
     * Calls back once a usable session exists. A new one is verified with a token from the
     * identity provider when one is set; otherwise, or when that fails, it is anonymous.
     * Presentation waits for a pending sign-in. Reads may use the current session until it commits.
     */
    private fun ensureSession(waitForSignIn: Boolean = false, callback: (String?) -> Unit) {
        val now = System.currentTimeMillis()
        val current = session?.takeIf { it.usable(now) }
        val signIn = pendingSignIn
        if (signIn != null && (waitForSignIn || current == null)) {
            signIn.callbacks.add(callback)
            return
        }
        if (current != null) {
            if (current.expires < now + 7L * 86_400_000) slide(current)
            callback(null)
            return
        }
        refreshWaiters?.let {
            it.add(callback)
            return
        }
        val expected = generation
        val identity = identityRevision
        refreshWaiters = mutableListOf(callback)
        fun finish(error: String?) {
            if (generation != expected) return
            val waiters = refreshWaiters
            refreshWaiters = null
            waiters?.forEach { it(error) }
            if (error == null) consumePendingPush()
        }
        fun create(identityToken: String?) {
            createSession(identityToken, lastVerifiedExternalId, expected) { created, error ->
                when {
                    generation != expected -> {}
                    identityRevision != identity -> {
                        if (created != null) discard(created)
                        finish("ACCOUNT_CHANGED")
                    }
                    created != null -> finish(install(created, replace = false, closePrevious = false))
                    // Support stays available while the game backend cannot sign the player in.
                    identityToken != null -> {
                        notifyError("IDENTITY_UNAVAILABLE")
                        create(null)
                    }
                    else -> finish(error)
                }
            }
        }
        if (provider != null) identityToken { token ->
            if (generation != expected) return@identityToken
            if (identityRevision != identity) return@identityToken finish("ACCOUNT_CHANGED")
            if (token == null) notifyError("IDENTITY_UNAVAILABLE")
            create(token)
        } else create(null)
    }

    // The identity provider's token, or null when there is no provider, it fails or it takes over 15 s.
    private fun identityToken(callback: (String?) -> Unit) {
        val source = provider ?: return callback(null)
        var completed = false
        fun complete(token: String?) {
            if (completed) return
            completed = true
            callback(token)
        }
        val timeout = Runnable { complete(null) }
        main.postDelayed(timeout, 15_000)
        val answer = IdentityCallback { token, error ->
            main.post {
                main.removeCallbacks(timeout)
                complete(token?.takeIf { provider === source && error == null && it.isNotBlank() })
            }
        }
        try {
            source.getToken(answer)
        } catch (_: Exception) {
            answer.complete(null, "IDENTITY_PROVIDER_FAILED")
        }
    }

    /** Native sessions slide to 30 days; the refresh runs in the background during the last week. */
    private fun slide(current: Session) {
        if (sliding) return
        val config = options ?: return
        sliding = true
        val expected = generation
        request("/sessions/refresh", token = current.token, configuration = config) { result, error ->
            if (generation != expected) return@request
            sliding = false
            if (session?.token != current.token) return@request
            if (error == "HTTP_401") {
                dropSession()
                return@request
            }
            if (error != null) return@request
            val expires = runCatching { Timestamps.parseRfc3339(result?.getString("sessionExpiresAt").orEmpty()) }
                .getOrNull() ?: return@request
            val updated = current.copy(expires = expires)
            runCatching { persist(updated) }
            session = updated
        }
    }

    private fun dropSession() {
        session = null
        context.getSharedPreferences("cluefolk", Context.MODE_PRIVATE).edit { remove("session") }
    }

    /** Opens support on its home screen. */
    @JvmStatic
    fun open(host: Activity) = openTo(host, BridgeMessages.navigation("home"), valid = true)

    /**
     * Opens the player's chat: the active conversation, or a new message when there is none.
     * [category] (a category key of the project, for example "purchase") preselects the category
     * of a new conversation and is ignored while one is active; [message] fills an empty message
     * box. Null or empty means none. An invalid category or a message over 2000 characters is
     * left out and reported as INVALID_ARGUMENT; the chat still opens.
     */
    @JvmStatic
    @JvmOverloads
    fun openChat(host: Activity, category: String? = null, message: String? = null) {
        val wanted = category?.ifEmpty { null }
        val text = message?.ifEmpty { null }
        val chosen = wanted?.takeIf(BridgeMessages::validCategory)
        val prefill = text?.takeIf(BridgeMessages::validMessage)
        openTo(host, BridgeMessages.navigation("chat", chosen, prefill), valid = chosen == wanted && prefill == text)
    }

    private fun openTo(host: Activity, target: JSONObject, valid: Boolean) {
        onMain {
            if (!requireReady()) return@onMain
            if (!valid) notifyError("INVALID_ARGUMENT")
            navigation = target
            if (supportRequestId != null) {
                supportView?.navigate(navigation)
                return@onMain
            }
            val requestId = UUID.randomUUID().toString()
            supportRequestId = requestId
            val presenter = WeakReference(host)
            fun present() {
                if (supportRequestId != requestId) return
                val expected = generation
                ensureSession(waitForSignIn = true) { error ->
                    if (generation != expected || supportRequestId != requestId) return@ensureSession
                    if (error != null) {
                        supportRequestId = null
                        notifyError(error)
                        return@ensureSession
                    }
                    val current = presenter.get()
                    if (current == null || current.isFinishing || current.isDestroyed) {
                        supportRequestId = null
                        notifyError("NO_ACTIVITY")
                        return@ensureSession
                    }
                    // Retries a player ID that an earlier attempt could not deliver.
                    syncGamePlayerId()
                    try {
                        // Support turns the way the game does (landscape, portrait or both)
                        // unless the theme sets free rotation.
                        val freeRotation = theme?.rotation == Appearance.Rotation.FREE
                        current.startActivity(Intent(current, SupportActivity::class.java)
                            .putExtra("cluefolkRequestId", requestId)
                            .putExtra("cluefolkOrientation", SupportSettings.orientation(freeRotation, current.requestedOrientation)))
                    } catch (_: RuntimeException) {
                        supportRequestId = null
                        notifyError("PRESENTATION_FAILED")
                    }
                }
            }
            // An anonymous player who is signed in to the game becomes verified before support
            // opens; without a usable session ensureSession asks the provider itself.
            val existing = session
            val identity = identityRevision
            if (provider == null || pendingSignIn != null || existing == null ||
                !existing.usable(System.currentTimeMillis()) || existing.kind != "anonymous") present()
            else identityToken { token ->
                if (supportRequestId != requestId) return@identityToken
                if (identityRevision != identity) present()
                else if (token == null) {
                    notifyError("IDENTITY_UNAVAILABLE")
                    present()
                } else signIn(token, closePrevious = false) { error ->
                    if (error != null && error != "ACCOUNT_CHANGED") notifyError("IDENTITY_UNAVAILABLE")
                    present()
                }
            }
        }
    }

    internal fun isCurrentSupport(requestId: String): Boolean =
        ready && supportRequestId == requestId

    internal fun attachSupport(host: SupportActivity, requestId: String, retained: SupportView?): SupportView? {
        if (!isCurrentSupport(requestId)) return null
        val config = options ?: return null
        val view = retained ?: supportView ?: SupportView(context, config.apiUrl, requestId)
        supportView = view
        activity = host
        view.attach(host)
        return view
    }

    internal fun supportShown(requestId: String) {
        if (!isCurrentSupport(requestId) || supportOpened) return
        supportOpened = true
        listener?.onCluefolkOpened()
    }

    internal fun detachSupport(host: SupportActivity, requestId: String, changingConfiguration: Boolean) {
        if (activity !== host || supportRequestId != requestId) return
        if (changingConfiguration) {
            supportView?.detach()
            activity = null
            return
        }
        close()
    }

    @JvmStatic
    fun close() {
        onMain {
            pendingPush = null
            closeSupport()
        }
    }

    private fun closeSupport() {
        supportRequestId = null
        val view = supportView
        supportView = null
        val host = activity
        activity = null
        val opened = supportOpened
        supportOpened = false
        view?.destroy()
        host?.finish()
        if (opened) listener?.onCluefolkClosed()
    }

    @JvmStatic
    fun setLanguage(value: String) {
        require(value.length in 2..64 && value.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*")))
        onMain {
            language = value
            metadata.put("language", value)
            supportView?.setLanguage(value)
        }
    }

    /**
     * The game's own player ID (for example its user ID). Staff see it on an anonymous
     * player's conversations marked unverified; verified players are unaffected. Trimmed;
     * null or blank clears it. More than 256 characters, CR, LF or NUL is ignored and
     * reported as INVALID_ARGUMENT. Kept in memory until logout(); may be set before ready.
     */
    @JvmStatic
    fun setPlayerId(playerId: String?) {
        val value = SupportSettings.playerId(playerId)
        onMain {
            if (value == null) {
                notifyError("INVALID_ARGUMENT")
                return@onMain
            }
            gamePlayerId = value
            syncGamePlayerId()
        }
    }

    // An existing anonymous session gets the game's player ID by PATCH /players/me; a new one
    // claims it in createSession. A session is never created only to send it.
    private fun syncGamePlayerId() {
        val value = gamePlayerId ?: return
        val current = session ?: return
        val config = options ?: return
        if (!ready || gamePlayerIdSending || current.kind != "anonymous" || current.claimedExternalId == value) return
        val expected = generation
        gamePlayerIdSending = true
        val body = JSONObject().put("claimedExternalId", value)
        request("/players/me", "PATCH", current.token, body, configuration = config) { result, error ->
            if (generation != expected) return@request
            gamePlayerIdSending = false
            if (error == null) {
                val stored = session
                if (stored != null && stored.token == current.token) {
                    val updated = stored.copy(claimedExternalId = result?.optString("claimedExternalId", value) ?: value)
                    runCatching { persist(updated) }
                    session = updated
                }
                // Only a newer value or another session needs a further request.
                if (gamePlayerId != value || session?.token != current.token) syncGamePlayerId()
                return@request
            }
            when {
                error == "HTTP_409" && errorCode(result) == "PLAYER_VERIFIED" -> {}
                // The next session claims the ID when it is created.
                error == "HTTP_401" -> if (session?.token == current.token) dropSession()
                else -> notifyError(error)
            }
        }
    }

    @JvmStatic
    fun refreshUnreadCount() {
        onMain {
            if (!ready || session == null || unreadRefreshing) return@onMain
            unreadRefreshing = true
            val expected = generation
            getUnreadCount { count, error ->
                if (generation != expected) return@getUnreadCount
                unreadRefreshing = false
                if (error == null) notifyUnreadChanged(count)
            }
        }
    }

    @JvmStatic
    fun handlePush(data: Map<String, String>): Boolean {
        if (data["origin"] != "cluefolk") return false
        onMain { if (matchesPush(JSONObject(data))) refreshUnreadCount() }
        return true
    }

    @JvmStatic
    fun openFromPush(host: Activity, data: Map<String, String>): Boolean {
        if (data["origin"] != "cluefolk") return false
        val payload = JSONObject(data)
        onMain {
            pendingPush = Pair(WeakReference(host), payload)
            consumePendingPush()
        }
        return true
    }

    private fun matchesPush(data: JSONObject): Boolean {
        val config = options ?: return false
        val player = session?.playerId ?: return false
        return player.isNotEmpty() && data.optString("playerId") == player &&
            data.optString("projectId") == config.projectId
    }

    private fun consumePendingPush() {
        if (!ready || session?.playerId.isNullOrEmpty()) return
        val pending = pendingPush ?: return
        pendingPush = null
        if (!matchesPush(pending.second)) return
        val host = pending.first.get() ?: return
        openChat(host)
    }

    /** Signs the player out. Only this account's drafts and image copies are deleted from the device. */
    @JvmStatic
    fun logout() {
        onMain {
            if (!requireReady()) return@onMain
            val previous = session
            val config = options ?: return@onMain
            val player = previous?.playerId ?: anonymousPlayerId
            val namespace = player?.let { namespace(config, it) }
            val app = context
            var storageFailed = false
            if (namespace != null) {
                try {
                    checkNotNull(storageTransfers).purge(namespace)
                    drainAccountTransfers()
                } catch (_: Exception) {
                    storageFailed = true
                    storageIO.execute {
                        runCatching { SecureDrafts.open(app).clear(namespace) }
                        runCatching { SecureImages.open(app).clear(namespace) }
                    }
                }
            }
            pendingPush = null
            gamePlayerId = null
            reset()
            if (previous != null) revoke(previous.token, config)
            if (storageFailed && options === config) notifyError("STORAGE_UNAVAILABLE")
        }
    }

    /**
     * The widget theme built with [Appearance.Builder], usually from the file shipped with the
     * build; it also decides how the support screen turns. Applies on the next open; null
     * restores the default theme.
     */
    @JvmStatic
    fun setAppearance(appearance: Appearance?) {
        onMain {
            if (!requireReady()) return@onMain
            theme = appearance
        }
    }

    @JvmStatic
    fun setConversationContext(values: String) {
        require(values.toByteArray(Charsets.UTF_8).size <= 16_384)
        val context = JSONObject(values)
        onMain {
            if (!requireReady()) return@onMain
            val merged = JSONObject(context.toString()).put("_cluefolk", metadata)
            if (merged.toString().toByteArray(Charsets.UTF_8).size > 16_384) {
                notifyError("INVALID_CONTEXT")
                return@onMain
            }
            accountData.context = context
        }
    }

    @JvmStatic
    fun setAttributes(values: String) {
        boundedJSON(values, AccountData.MAX_ATTRIBUTE_BYTES, "The attributes JSON is larger than 15 KB")
        val incoming = JSONObject(values)
        require(incoming.length() <= AccountData.MAX_ATTRIBUTE_KEYS &&
            incoming.toString().toByteArray(Charsets.UTF_8).size <= AccountData.MAX_ATTRIBUTE_BYTES)
        onMain {
            if (!requireReady()) return@onMain
            if (!accountData.stageAttributes(incoming)) {
                notifyError("INVALID_ATTRIBUTES")
                return@onMain
            }
            scheduleAttributes()
        }
    }

    @JvmStatic
    fun unsetAttributes(keys: Array<String>) {
        val requested = keys.toSet()
        require(requested.size <= AccountData.MAX_ATTRIBUTE_KEYS)
        onMain {
            if (!requireReady()) return@onMain
            if (!accountData.stageUnset(requested)) {
                notifyError("INVALID_ATTRIBUTES")
                return@onMain
            }
            scheduleAttributes()
        }
    }

    private fun scheduleAttributes(delay: Long = 300L) {
        val config = options ?: return
        if (
            session == null ||
                attributeScheduled ||
                attributeSending ||
                (accountData.batch == null &&
                    accountData.attributes.length() == 0 &&
                    accountData.unset.isEmpty())
        )
            return
        val expected = generation
        attributeScheduled = true
        main.postDelayed(
            {
                if (generation != expected) return@postDelayed
                attributeScheduled = false
                val credential = session ?: return@postDelayed
                if (credential.expires <= System.currentTimeMillis() + 30_000) {
                    attributeSending = true
                    ensureSession { error ->
                        if (generation == expected) {
                            attributeSending = false
                            if (error == null) scheduleAttributes()
                            else notifyError(error)
                        }
                    }
                    return@postDelayed
                }
                if (accountData.batch == null) {
                    attributeRevision = maxOf(attributeRevision + 1, System.currentTimeMillis())
                    val format =
                        java.text
                            .SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                    val body =
                        JSONObject()
                            .put("observedAt", format.format(java.util.Date()))
                            .put("revision", attributeRevision)
                            .put("batchId", UUID.randomUUID().toString())
                    if (accountData.attributes.length() > 0) {
                        body.put("attributes", accountData.attributes)
                        accountData.attributes = JSONObject()
                        accountData.batch = Pair("/players/me/attributes", body)
                    } else {
                        body.put("keys", org.json.JSONArray(accountData.unset.toList()))
                        accountData.unset.clear()
                        accountData.batch = Pair("/players/me/attributes/unset", body)
                    }
                }
                val batch = accountData.batch ?: return@postDelayed
                attributeSending = true
                request(
                    batch.first,
                    if (batch.first.endsWith("/unset")) "POST" else "PATCH",
                    credential.token,
                    batch.second,
                    configuration = config,
                ) { _, error ->
                    if (generation != expected) return@request
                    attributeSending = false
                    if (error == null) {
                        accountData.batch = null
                        scheduleAttributes()
                    } else {
                        notifyError(error)
                        if (error == "HTTP_401") {
                            dropSession()
                            attributeSending = true
                            ensureSession { failure ->
                                if (generation == expected) {
                                    attributeSending = false
                                    if (failure == null) scheduleAttributes()
                                    else notifyError(failure)
                                }
                            }
                            return@request
                        }
                        val status = error.removePrefix("HTTP_").toIntOrNull()
                        if (status != null && status in 400..499 && status != 429)
                            accountData.batch = null
                        scheduleAttributes(5_000)
                    }
                }
            },
            delay,
        )
    }

    @JvmStatic
    fun getUnreadCount(callback: UnreadCallback) {
        onMain {
            val config = options
            if (!ready || config == null) {
                callback.complete(0, "NOT_READY")
                return@onMain
            }
            val expected = generation
            val currentLifetime = lifetime
            val previousToken = session?.token
            ensureSession { error ->
                if (lifetime != currentLifetime) return@ensureSession
                if (error != null) {
                    callback.complete(0, error)
                    return@ensureSession
                }
                if (generation != expected) {
                    callback.complete(0, "ACCOUNT_CHANGED")
                    return@ensureSession
                }
                val known = unreadCount
                if (session?.token != previousToken && known != null) {
                    callback.complete(known, null)
                    return@ensureSession
                }
                val revision = accountData.storageRevision
                request("/unread-count", "GET", session?.token, configuration = config) { result, failure ->
                    if (lifetime != currentLifetime) return@request
                    if (generation != expected || accountData.storageRevision != revision) {
                        callback.complete(0, "ACCOUNT_CHANGED")
                        return@request
                    }
                    if (failure != null) {
                        callback.complete(0, failure)
                        return@request
                    }
                    val count = runCatching { parseUnreadCount(result?.opt("count")) }.getOrNull()
                    if (count == null) callback.complete(0, "INVALID_RESPONSE")
                    else callback.complete(count, null)
                }
            }
        }
    }

    internal fun draft(id: String, content: JSONObject?, write: Boolean, callback: (JSONObject?, String?) -> Unit) {
        val namespace = accountNamespace() ?: return callback(null, "NOT_AUTHENTICATED")
        require(SecureDrafts.DRAFT.matches(id))
        val serialized = content?.toString()
        require(serialized == null || serialized.toByteArray(Charsets.UTF_8).size <= SecureDrafts.MAX_BYTES)
        accountStorage("DRAFT_STORAGE_UNAVAILABLE", callback) { app ->
            val store = SecureDrafts.open(app)
            if (write) { store.write(namespace, id, serialized); JSONObject() }
            else JSONObject().put("content", store.read(namespace, id)?.let(::JSONObject) ?: JSONObject.NULL)
        }
    }

    /** native.imagePut when [data] (base64 of a JPEG preview) is set, otherwise native.imageGet. */
    internal fun image(id: String, data: String?, callback: (JSONObject?, String?) -> Unit) {
        val namespace = accountNamespace() ?: return callback(null, "NOT_AUTHENTICATED")
        val jpeg = data?.let { Base64.decode(it, Base64.DEFAULT) }
        require(jpeg == null || SecureImages.isJpeg(jpeg))
        accountStorage("IMAGE_STORAGE_UNAVAILABLE", callback) { app ->
            val images = SecureImages.open(app)
            if (jpeg != null) { images.write(namespace, id, jpeg); JSONObject() }
            else JSONObject().put("data", images.read(namespace, id)?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: JSONObject.NULL)
        }
    }

    // Drafts and image copies are bound to the game account by this namespace.
    private fun accountNamespace(): String? {
        val config = options ?: return null
        val account = session ?: return null
        return if (ready) namespace(config, account.playerId) else null
    }

    private fun namespace(config: Options, playerId: String) = config.projectId + "/" + origin(config.apiUrl) + "/" + playerId

    private fun transfers(app: Application, config: Options): StorageTransfers {
        val name = accountHash(config.projectId + "/" + origin(config.apiUrl))
        return StorageTransfers(read = {
            val pending = unseal(app, "cluefolk.storage-transfers", name, config, strict = true)?.getJSONArray("pending")
            if (pending == null) emptyList() else (0 until pending.length()).map { index ->
                val work = pending.getJSONObject(index)
                StorageTransfer(work.getString("source"), if (work.isNull("target")) null else work.getString("target"))
            }
        }, write = { pending ->
            val values = org.json.JSONArray()
            pending.forEach { values.put(JSONObject().put("source", it.source).put("target", it.target ?: JSONObject.NULL)) }
            seal(app, "cluefolk.storage-transfers", name, config, JSONObject().put("pending", values))
        })
    }

    private fun finishTransfers(transfers: StorageTransfers, app: Application) {
        transfers.finish { work ->
            val target = work.target
            if (target != null) {
                SecureDrafts.open(app).move(work.source, target)
                SecureImages.open(app).move(work.source, target)
            } else {
                SecureDrafts.open(app).clear(work.source)
                SecureImages.open(app).clear(work.source)
            }
        }
    }

    private fun drainAccountTransfers() {
        val transfers = storageTransfers ?: return
        val app = context
        storageIO.execute {
            runCatching { finishTransfers(transfers, app) }
        }
    }

    // Runs off the main thread; a result computed for a previous account is dropped.
    private fun accountStorage(failure: String, callback: (JSONObject?, String?) -> Unit, work: (Application) -> JSONObject) {
        val expected = generation
        val account = accountData.storageRevision
        val app = context
        val transfers = storageTransfers
        storageIO.execute {
            val result = try {
                finishTransfers(checkNotNull(transfers), app)
                work(app)
            } catch (_: Exception) { null }
            main.post {
                if (generation != expected) return@post
                if (accountData.storageRevision != account) callback(null, "ACCOUNT_CHANGED")
                else callback(result, if (result == null) failure else null)
            }
        }
    }

    internal fun bootstrap(callback: (JSONObject?, String?) -> Unit) {
        val config = options
        if (!ready || config == null) {
            callback(null, "NOT_READY")
            return
        }
        val expected = generation
        fun exchange(retryOnUnauthorized: Boolean) {
            ensureSession { error ->
                val credential = session
                if (generation != expected) {
                    callback(null, "ACCOUNT_CHANGED")
                    return@ensureSession
                }
                if (error != null || credential == null) {
                    callback(null, error ?: "NOT_AUTHENTICATED")
                    return@ensureSession
                }
                request("/sessions/bootstrap", token = credential.token, configuration = config) { result, failure ->
                    val active = session
                    if (generation != expected || active == null || active.token != credential.token) {
                        callback(null, "ACCOUNT_CHANGED")
                        return@request
                    }
                    if (retryOnUnauthorized && failure == "HTTP_401") {
                        dropSession()
                        exchange(retryOnUnauthorized = false)
                    } else bootstrapResult(result, failure, active, config, callback)
                }
            }
        }
        exchange(retryOnUnauthorized = true)
    }

    private fun bootstrapResult(
        result: JSONObject?,
        error: String?,
        account: Session,
        config: Options,
        callback: (JSONObject?, String?) -> Unit,
    ) {
        val code = (result?.opt("bootstrapCode") as? String)?.takeIf(String::isNotEmpty)
        if (error != null || code == null) {
            callback(null, error ?: "INVALID_RESPONSE")
            return
        }
        val payload = try {
            BridgeMessages.bootstrap(
                code = code,
                apiBaseUrl = origin(config.apiUrl),
                context = JSONObject(accountData.context.toString()).put("_cluefolk", metadata),
                appearance = theme?.let { JSONObject(it.json) },
                logo = logo,
                language = language,
                navigation = navigation,
                unreadCount = unreadCount,
                eventCursor = eventCursor,
                historySyncId = historySyncId,
                historyPageCount = if (initialHistory == null) 0 else 1,
                session = account,
            )
        } catch (_: Exception) {
            callback(null, "INVALID_RESPONSE")
            return
        }
        callback(payload, null)
    }

    internal fun notifyUnreadChanged(count: Int) {
        if (count < 0) return
        unreadObservedAt = android.os.SystemClock.elapsedRealtime()
        if (unreadCount == count) return
        unreadCount = count
        listener?.onCluefolkUnreadChanged(count)
    }

    internal fun notifyConversationCreated(id: String) { listener?.onCluefolkConversationCreated(id) }
    internal fun notifyConversationStatusChanged(id: String, status: String) {
        listener?.onCluefolkConversationStatusChanged(id, status)
    }
    internal fun notifyMessageSent(id: String, messageId: String) {
        listener?.onCluefolkMessageSent(id, messageId)
    }

    internal fun notifyError(code: String) { listener?.onCluefolkError(code) }

    private fun requireReady(): Boolean {
        if (!ready) {
            notifyError("NOT_READY")
            return false
        }
        return true
    }

    private fun reset(clearCredentials: Boolean = true) {
        val resetGeneration = UUID.randomUUID().toString()
        generation = resetGeneration
        identityRevision = UUID.randomUUID().toString()
        pendingSignIn = null
        val waiters = refreshWaiters
        refreshWaiters = null
        session = null
        lastVerifiedExternalId = null
        anonymousPlayerId = null
        sliding = false
        unreadRefreshing = false
        gamePlayerIdSending = false
        initialHistory = null
        historySyncId = UUID.randomUUID().toString()
        eventCursor = null
        val hadUnread = (unreadCount ?: 0) > 0
        unreadCount = null
        unreadObservedAt = null
        accountData.reset()
        attributeScheduled = false
        attributeSending = false
        // The install secret lives in its own file and survives logout.
        if (clearCredentials)
            context.getSharedPreferences("cluefolk", Context.MODE_PRIVATE).edit { clear() }
        closeSupport()
        if (hadUnread && generation == resetGeneration) listener?.onCluefolkUnreadChanged(0)
        waiters?.forEach { it("ACCOUNT_CHANGED") }
    }

    private fun request(
        path: String,
        method: String = "POST",
        token: String? = null,
        body: JSONObject? = null,
        configuration: Options,
        callback: (JSONObject?, String?) -> Unit,
    ) {
        network.execute {
            var result: JSONObject? = null
            var error: String? = null
            try {
                val connection =
                    URL(origin(configuration.apiUrl) + "/v1/sdk" + path).openConnection()
                        as HttpURLConnection
                try {
                    connection.instanceFollowRedirects = false
                    connection.requestMethod = method
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 15_000
                    connection.setRequestProperty("Content-Type", "application/json")
                    if (token != null)
                        connection.setRequestProperty("Authorization", "Bearer $token")
                    if (body != null) {
                        connection.doOutput = true
                        connection.outputStream.use {
                            it.write(body.toString().toByteArray(Charsets.UTF_8))
                        }
                    }
                    val status = connection.responseCode
                    if (status in 200..299) {
                        val payload = read(connection.inputStream)
                        result = runCatching { JSONObject(payload) }.getOrNull()
                        if (result == null) error = "INVALID_RESPONSE"
                    } else {
                        error = "HTTP_$status"
                        // Error bodies are {"error":{"code":"..."}}; see errorCode.
                        result = runCatching { JSONObject(read(connection.errorStream)) }.getOrNull()
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                error = "NETWORK_UNAVAILABLE"
            }
            val output = result
            val failure = error
            main.post { callback(output, failure) }
        }
    }

    private fun read(stream: InputStream): String = stream.use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var count = it.read(buffer)
        while (count >= 0) {
            output.write(buffer, 0, count)
            check(output.size() <= 1_048_576)
            count = it.read(buffer)
        }
        output.toString("UTF-8")
    }

    private fun errorCode(result: JSONObject?): String? = result?.optJSONObject("error")?.optString("code")

    // The widget header shows the game's icon: the named drawable or mipmap, or the
    // app icon. Game engines pass resource names, so the lookup is by name.
    @SuppressLint("DiscouragedApi")
    private fun gameIcon(app: Application, name: String?): String? = runCatching {
        val drawable = if (name == null) app.packageManager.getApplicationIcon(app.applicationInfo) else {
            val id = listOf("drawable", "mipmap").map { app.resources.getIdentifier(name, it, app.packageName) }.firstOrNull { it != 0 }
            app.getDrawable(requireNotNull(id))!!
        }
        val bitmap = drawable.toBitmap(192, 192)
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        "data:image/png;base64," + Base64.encodeToString(png, Base64.NO_WRAP)
    }.getOrNull()

    internal fun origin(value: String): String {
        val u = value.toUri()
        return "${u.scheme}://${u.host}" + if (u.port != -1) ":${u.port}" else ""
    }

    internal fun trusted(value: String): Boolean {
        val u = value.toUri()
        return u.scheme == "https" &&
            u.host != null &&
            u.userInfo == null &&
            u.query == null &&
            u.fragment == null
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
            return
        }
        val expected = lifetime
        main.post { if (lifetime == expected) action() }
    }

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Call Cluefolk on the main thread" }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("cluefolk.session", null) as? SecretKey)?.let {
            return it
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            "cluefolk.session",
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }
            .generateKey()
    }

    private fun binding(config: Options): ByteArray =
        (config.projectId + "\u0000" + origin(config.apiUrl)).toByteArray(Charsets.UTF_8)

    // AES-GCM binds every record to its project and API origin. The synchronous
    // commit reports a failed credential write.
    private fun seal(app: Context, file: String, name: String, config: Options, value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(binding(config))
        val data = cipher.iv + cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
        val editor = app.getSharedPreferences(file, Context.MODE_PRIVATE).let(SharedPreferences::edit)
        editor.putString(name, Base64.encodeToString(data, Base64.NO_WRAP))
        check(editor.commit())
    }

    private fun unseal(app: Context, file: String, name: String, config: Options, strict: Boolean = false): JSONObject? =
        try {
            app.getSharedPreferences(file, Context.MODE_PRIVATE).getString(name, null)?.let {
                val bytes = Base64.decode(it, Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                cipher.updateAAD(binding(config))
                JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
            }
        } catch (error: Exception) {
            if (strict) throw error
            null
        }

    private fun persist(value: Session) = seal(context, "cluefolk", "session", options!!, value.toJSON())

    /** Created on first use and never cleared, so this install keeps its anonymous player across logouts. */
    private fun loadInstallSecret(app: Application, config: Options): String {
        val name = "secret." + MessageDigest.getInstance("SHA-256").digest(binding(config)).joinToString("") { "%02x".format(it) }
        unseal(app, "cluefolk.install", name, config)?.optString("secret")?.takeIf(InstallSecret::valid)?.let { return it }
        return InstallSecret.generate().also { secret ->
            runCatching { seal(app, "cluefolk.install", name, config, JSONObject().put("secret", secret)) }
        }
    }
}
