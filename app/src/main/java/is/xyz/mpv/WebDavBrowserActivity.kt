package `is`.xyz.mpv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.preference.PreferenceManager
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import `is`.xyz.mpv.databinding.ActivityWebdavBrowserBinding
import okhttp3.HttpUrl
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Browse a WebDAV server using the same purple list style as the regular file picker.
 *
 * Listings use PROPFIND through OkHttp (HTTP/2 when available). Selected files are handed to mpv
 * as plain WebDAV URLs; mpv's libcurl stream negotiates HTTP/2 itself and handles Range requests,
 * while the Authorization header is supplied as a playback option.
 */
class WebDavBrowserActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWebdavBrowserBinding
    private lateinit var adapter: EntryAdapter

    private val ui = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "webdav-browser").apply { isDaemon = true }
    }

    private var session: WebDavSession? = null
    private var currentUrl: HttpUrl? = null
    private var currentEntries: List<WebDavSession.Entry> = emptyList()
    private var currentProtocol: String? = null
    private val pathStack = ArrayDeque<HttpUrl>()

    /** Last visible item of a directory, so returning to it restores the previous scroll position. */
    private data class ScrollPosition(val position: Int, val offset: Int)
    private val scrollPositions = HashMap<String, ScrollPosition>()

    /** Entries currently shown by the adapter: the whole folder, or only search matches. */
    private var displayedEntries: List<WebDavSession.Entry> = emptyList()
    /** Current search text; empty when the search bar is closed. */
    private var searchQuery = ""

    private var busy = false
    private var destroyed = false
    private var loadGeneration = 0
    private var sessionAllowSelfSigned = false

    private lateinit var serverStore: WebDavServerStore
    /** Server being edited, or null when adding a new one. */
    private var editingServerId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityWebdavBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.webdavToolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.webdav_browser_title)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val spacer = binding.webdavStatusBar.layoutParams
            if (spacer.height != bars.top) {
                spacer.height = bars.top
                binding.webdavStatusBar.layoutParams = spacer
            }
            binding.webdavToolbar.setPadding(bars.left, 0, bars.right, 0)
            binding.webdavContent.setPadding(
                bars.left,
                0,
                bars.right,
                maxOf(bars.bottom, ime.bottom)
            )
            insets
        }

        adapter = EntryAdapter { entry -> onEntryClick(entry) }
        binding.webdavList.layoutManager = LinearLayoutManager(this)
        binding.webdavList.adapter = adapter

        binding.webdavSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applySearchFilter(s?.toString().orEmpty())
            }
        })
        binding.webdavSearchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else {
                false
            }
        }
        binding.webdavSearchClear.setOnClickListener {
            binding.webdavSearchInput.setText("")
            binding.webdavSearchInput.requestFocus()
            showKeyboard(binding.webdavSearchInput)
        }

        serverStore = WebDavServerStore(this)
        migrateLegacyServer()

        binding.webdavConnect.setOnClickListener { saveAndConnect() }
        binding.webdavAddServer.setOnClickListener { showEditor(null) }
        binding.webdavCancel.setOnClickListener {
            if (serverStore.servers().isEmpty())
                finish()
            else
                showServerList()
        }
        binding.webdavPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveAndConnect()
                true
            } else {
                false
            }
        }

        if (serverStore.servers().isEmpty())
            showEditor(null)
        else
            showServerList()

        onBackPressedDispatcher.addCallback(this) { handleBack() }
    }

    override fun onDestroy() {
        destroyed = true
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_webdav_browser, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val browsing = session != null &&
                binding.webdavBrowserContainer.visibility == View.VISIBLE
        menu.findItem(R.id.action_webdav_search).isVisible = browsing
        menu.findItem(R.id.action_webdav_refresh).isVisible = browsing
        menu.findItem(R.id.action_webdav_play_folder).isVisible =
            browsing && displayedEntries.any { !it.isDirectory }
        menu.findItem(R.id.action_webdav_change_server).isVisible = browsing
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> {
                handleBack()
                return true
            }
            R.id.action_webdav_search -> {
                toggleSearch()
                return true
            }
            R.id.action_webdav_refresh -> {
                refresh()
                return true
            }
            R.id.action_webdav_play_folder -> {
                playFolder()
                return true
            }
            R.id.action_webdav_change_server -> {
                showLogin()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    private fun handleBack() {
        if (isSearchOpen()) {
            closeSearch(restorePosition = true)
            return
        }
        if (session != null && binding.webdavBrowserContainer.visibility == View.VISIBLE) {
            if (pathStack.isNotEmpty()) {
                navigateTo(pathStack.removeLast(), push = false)
            } else {
                showLogin()
            }
        } else if (binding.webdavEditor.visibility == View.VISIBLE &&
            serverStore.servers().isNotEmpty()
        ) {
            showServerList()
        } else {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    private fun saveAndConnect() {
        if (busy || destroyed)
            return

        val urlText = binding.webdavUrl.text.toString().trim()
        if (urlText.isEmpty()) {
            binding.webdavUrl.error = getString(R.string.webdav_error_url_empty)
            return
        }
        val baseUrl = WebDavSession.normalizeBaseUrl(urlText)
        if (baseUrl == null) {
            binding.webdavUrl.error = getString(R.string.webdav_error_url_invalid)
            return
        }

        startConnection(
            baseUrl.toString(),
            binding.webdavUser.text.toString().trim(),
            binding.webdavPassword.text.toString(),
            binding.webdavSelfSigned.isChecked,
            PendingSave(
                id = editingServerId,
                name = binding.webdavName.text.toString().trim(),
                makeDefault = binding.webdavSetDefault.isChecked,
            )
        )
    }

    private fun connectToServer(server: WebDavServerStore.Server) {
        if (busy || destroyed)
            return

        val credentials = serverStore.credentials(server.id)
        if (credentials == null) {
            Toast.makeText(this, R.string.webdav_password_lost, Toast.LENGTH_LONG).show()
            showEditor(server)
            return
        }

        startConnection(
            credentials.server.url,
            credentials.server.username,
            credentials.password,
            credentials.server.allowSelfSigned,
            pendingSave = null
        )
    }

    private data class PendingSave(
        val id: String?,
        val name: String,
        val makeDefault: Boolean,
    )

    private fun startConnection(
        url: String,
        user: String,
        password: String,
        allowSelfSigned: Boolean,
        pendingSave: PendingSave?,
    ) {
        val baseUrl = WebDavSession.normalizeBaseUrl(url)
        if (baseUrl == null) {
            Toast.makeText(this, R.string.webdav_error_url_invalid, Toast.LENGTH_SHORT).show()
            return
        }

        hideKeyboard()
        busy = true
        setLoginEnabled(false)
        binding.webdavLoginProgress.visibility = View.VISIBLE

        executor.execute {
            try {
                val newSession = WebDavSession.create(
                    baseUrl,
                    user,
                    password,
                    allowSelfSigned
                )
                // This first PROPFIND verifies URL, TLS and credentials before showing the list.
                val listing = newSession.list(baseUrl)
                ui.post {
                    if (destroyed)
                        return@post
                    busy = false
                    binding.webdavLoginProgress.visibility = View.GONE
                    setLoginEnabled(true)

                    if (pendingSave != null) {
                        // Only remember servers that actually worked.
                        val saved = serverStore.save(
                            pendingSave.id,
                            pendingSave.name,
                            baseUrl.toString(),
                            user,
                            password,
                            allowSelfSigned,
                            pendingSave.makeDefault
                        )
                        editingServerId = saved.id
                    }

                    binding.webdavUrl.setText(baseUrl.toString())
                    session = newSession
                    sessionAllowSelfSigned = allowSelfSigned
                    pathStack.clear()
                    scrollPositions.clear()
                    resetSearchUi()
                    currentUrl = baseUrl
                    currentEntries = listing.entries
                    currentProtocol = listing.protocol
                    showBrowser()
                    showProgress(false)
                    updateBrowserUi()
                    restoreScrollPosition(baseUrl)
                    showProtocolToast(listing.protocol)
                }
            } catch (e: Exception) {
                Log.w(TAG, "WebDAV connection failed", e)
                ui.post {
                    if (destroyed)
                        return@post
                    busy = false
                    binding.webdavLoginProgress.visibility = View.GONE
                    setLoginEnabled(true)
                    showError(e)
                }
            }
        }
    }

    private fun navigateTo(url: HttpUrl, push: Boolean) {
        val sess = session ?: return
        if (destroyed)
            return
        // The folder's position was captured when the search bar opened; do not overwrite it
        // with the filtered list's position. Closing search also restores the full listing.
        if (isSearchOpen())
            closeSearch(restorePosition = false)
        else
            rememberCurrentScrollPosition()
        val generation = ++loadGeneration
        busy = true
        showProgress(true)

        executor.execute {
            try {
                val listing = sess.list(url)
                ui.post {
                    if (destroyed || generation != loadGeneration)
                        return@post
                    busy = false
                    if (push)
                        currentUrl?.let { pathStack.addLast(it) }
                    currentUrl = url
                    currentEntries = listing.entries
                    currentProtocol = listing.protocol
                    showProgress(false)
                    updateBrowserUi()
                    restoreScrollPosition(url)
                }
            } catch (e: Exception) {
                Log.w(TAG, "WebDAV listing failed", e)
                ui.post {
                    if (destroyed || generation != loadGeneration)
                        return@post
                    busy = false
                    showProgress(false)
                    showError(e)
                }
            }
        }
    }

    private fun refresh() {
        currentUrl?.let { navigateTo(it, push = false) }
    }

    private fun onEntryClick(entry: WebDavSession.Entry) {
        if (busy)
            return
        if (entry.isDirectory) {
            navigateTo(entry.url, push = true)
        } else {
            playFile(entry)
        }
    }

    private fun playFile(entry: WebDavSession.Entry) {
        if (busy || destroyed)
            return
        // Play the server URL directly; mpv's libcurl stream handles HTTP/2 and Range requests.
        // Keep this activity in the back stack so that finishing playback returns to this folder.
        startPlayer(entry.url.toString())
    }

    private fun playFolder() {
        if (busy || destroyed)
            return

        // When searching, "play all" uses only the visible matches.
        val files = displayedEntries.filter { !it.isDirectory }
        if (files.isEmpty()) {
            Toast.makeText(this, R.string.webdav_no_media, Toast.LENGTH_SHORT).show()
            return
        }

        startPlayer(Utils.makeMemoryPlaylist(files.map { it.url.toString() }.asIterable()))
    }

    private fun startPlayer(filepath: String) {
        val intent = Intent(this, MPVActivity::class.java)
        intent.putExtra("filepath", filepath)
        session?.authorizationHeader?.let {
            // mpv's http-header-fields wants complete "Name: value" lines, while OkHttp stores
            // just the credentials value. Passed as a plain string to avoid extra serialization
            // ambiguity between activities.
            intent.putExtra("http-header", "Authorization: $it")
        }
        // Only disable certificate checks for servers the user explicitly allowed above.
        intent.putExtra("tls-verify", !sessionAllowSelfSigned)
        startActivity(intent)
    }

    private fun showBrowser() {
        editingServerId = null
        binding.webdavLoginScroll.visibility = View.GONE
        binding.webdavBrowserContainer.visibility = View.VISIBLE
        supportActionBar?.title = getString(R.string.webdav_browser_title)
        supportActionBar?.subtitle = null
        invalidateOptionsMenu()
    }

    private fun showLogin() {
        loadGeneration++
        busy = false
        session = null
        sessionAllowSelfSigned = false
        currentUrl = null
        currentEntries = emptyList()
        currentProtocol = null
        pathStack.clear()
        scrollPositions.clear()
        resetSearchUi()
        displayedEntries = emptyList()
        adapter.submit(emptyList())
        binding.webdavLoginProgress.visibility = View.GONE
        binding.webdavBrowserContainer.visibility = View.GONE
        binding.webdavLoginScroll.visibility = View.VISIBLE
        binding.webdavProgress.visibility = View.GONE
        binding.webdavEmpty.visibility = View.GONE
        supportActionBar?.subtitle = null
        if (serverStore.servers().isEmpty())
            showEditor(null)
        else
            showServerList()
    }

    /** Quick-connect screen showing every saved server. */
    private fun showServerList() {
        editingServerId = null
        binding.webdavBrowserContainer.visibility = View.GONE
        binding.webdavLoginScroll.visibility = View.VISIBLE
        binding.webdavEditor.visibility = View.GONE
        binding.webdavServerListContainer.visibility = View.VISIBLE
        binding.webdavLoginProgress.visibility = View.GONE
        supportActionBar?.title = getString(R.string.webdav_servers_title)
        supportActionBar?.subtitle = null
        setLoginEnabled(true)
        renderServerList()
        invalidateOptionsMenu()
    }

    private fun renderServerList() {
        val servers = serverStore.servers()
        binding.webdavServerList.removeAllViews()
        if (servers.isEmpty()) {
            showEditor(null)
            return
        }

        val inflater = LayoutInflater.from(this)
        for (server in servers) {
            val row = inflater.inflate(R.layout.item_webdav_server, binding.webdavServerList, false)
            row.findViewById<TextView>(R.id.serverName).text = server.name
            row.findViewById<TextView>(R.id.serverUrl).text = server.url

            val defaultButton = row.findViewById<ImageButton>(R.id.serverDefault)
            defaultButton.setImageResource(
                if (server.isDefault)
                    R.drawable.ic_star_white_24dp
                else
                    R.drawable.ic_star_border_white_24dp
            )
            defaultButton.contentDescription = getString(
                if (server.isDefault) R.string.webdav_default_on
                else R.string.webdav_default_off
            )
            defaultButton.setOnClickListener {
                if (busy || destroyed)
                    return@setOnClickListener
                serverStore.setDefault(server.id)
                renderServerList()
            }

            row.findViewById<ImageButton>(R.id.serverEdit).setOnClickListener {
                if (!busy && !destroyed)
                    showEditor(server)
            }

            row.setOnClickListener { connectToServer(server) }
            row.setOnLongClickListener {
                if (!busy && !destroyed)
                    showServerActions(server)
                true
            }
            binding.webdavServerList.addView(row)
        }
    }

    /** Add/edit form. Passing null starts a new server. */
    private fun showEditor(server: WebDavServerStore.Server?) {
        editingServerId = server?.id
        binding.webdavBrowserContainer.visibility = View.GONE
        binding.webdavLoginScroll.visibility = View.VISIBLE
        binding.webdavServerListContainer.visibility = View.GONE
        binding.webdavEditor.visibility = View.VISIBLE
        binding.webdavLoginProgress.visibility = View.GONE

        val credentials = server?.let { serverStore.credentials(it.id) }
        if (server != null && credentials == null)
            Toast.makeText(this, R.string.webdav_password_lost, Toast.LENGTH_LONG).show()

        binding.webdavName.setText(server?.name.orEmpty())
        binding.webdavUrl.setText(server?.url.orEmpty())
        binding.webdavUser.setText(server?.username.orEmpty())
        binding.webdavPassword.setText(credentials?.password.orEmpty())
        binding.webdavSelfSigned.isChecked = server?.allowSelfSigned ?: false
        binding.webdavSetDefault.isChecked =
            server?.isDefault ?: serverStore.servers().isEmpty()
        binding.webdavCancel.visibility =
            if (serverStore.servers().isEmpty()) View.GONE else View.VISIBLE

        supportActionBar?.title = getString(
            if (server == null)
                R.string.webdav_add_server_title
            else
                R.string.webdav_edit_server_title
        )
        supportActionBar?.subtitle = null
        setLoginEnabled(true)
        invalidateOptionsMenu()
    }

    private fun showServerActions(server: WebDavServerStore.Server) {
        val labels = ArrayList<String>()
        val actions = ArrayList<Int>()
        if (!server.isDefault) {
            labels += getString(R.string.webdav_set_default)
            actions += ACTION_SET_DEFAULT
        }
        labels += getString(R.string.webdav_edit)
        actions += ACTION_EDIT
        labels += getString(R.string.webdav_delete)
        actions += ACTION_DELETE

        AlertDialog.Builder(this)
            .setTitle(server.name)
            .setItems(labels.toTypedArray()) { _, which ->
                when (actions[which]) {
                    ACTION_SET_DEFAULT -> {
                        serverStore.setDefault(server.id)
                        renderServerList()
                    }
                    ACTION_EDIT -> showEditor(server)
                    ACTION_DELETE -> confirmDelete(server)
                }
            }
            .show()
    }

    private fun confirmDelete(server: WebDavServerStore.Server) {
        AlertDialog.Builder(this)
            .setTitle(R.string.webdav_delete_title)
            .setMessage(getString(R.string.webdav_delete_message, server.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.webdav_delete) { _, _ ->
                serverStore.delete(server.id)
                if (serverStore.servers().isEmpty())
                    showEditor(null)
                else
                    renderServerList()
            }
            .show()
    }

    /** Import the single URL remembered by older versions once, then drop the plain-text keys. */
    private fun migrateLegacyServer() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (prefs.getBoolean(KEY_MIGRATED, false))
            return

        val legacyUrl = prefs.getString(KEY_URL, "").orEmpty().trim()
        if (legacyUrl.isNotEmpty() && serverStore.servers().isEmpty()) {
            val normalized = WebDavSession.normalizeBaseUrl(legacyUrl)?.toString() ?: legacyUrl
            serverStore.save(
                id = null,
                name = "",
                url = normalized,
                username = prefs.getString(KEY_USER, "").orEmpty(),
                password = "",
                allowSelfSigned = prefs.getBoolean(KEY_SELF_SIGNED, false),
                makeDefault = true
            )
        }

        prefs.edit()
            .putBoolean(KEY_MIGRATED, true)
            .remove(KEY_URL)
            .remove(KEY_USER)
            .remove(KEY_SELF_SIGNED)
            .apply()
    }

    private fun isSearchOpen(): Boolean =
        binding.webdavSearchBar.visibility == View.VISIBLE

    private fun toggleSearch() {
        if (isSearchOpen())
            closeSearch(restorePosition = true)
        else
            openSearch()
    }

    private fun openSearch() {
        if (isSearchOpen())
            return
        // Capture the folder position so closing search or revisiting the folder restores it.
        rememberCurrentScrollPosition()
        binding.webdavSearchBar.visibility = View.VISIBLE
        binding.webdavSearchInput.setText("")
        binding.webdavSearchInput.requestFocus()
        showKeyboard(binding.webdavSearchInput)
        applySearchFilter("")
    }

    private fun closeSearch(restorePosition: Boolean) {
        if (!isSearchOpen())
            return
        binding.webdavSearchBar.visibility = View.GONE
        if (binding.webdavSearchInput.text.isNotEmpty())
            binding.webdavSearchInput.setText("")
        searchQuery = ""
        binding.webdavSearchClear.visibility = View.GONE
        hideKeyboard()
        applySearchFilter("")
        if (restorePosition)
            currentUrl?.let { restoreScrollPosition(it) }
    }

    /** Hide the search bar without touching the list; the caller refreshes the list afterwards. */
    private fun resetSearchUi() {
        binding.webdavSearchBar.visibility = View.GONE
        if (binding.webdavSearchInput.text.isNotEmpty())
            binding.webdavSearchInput.setText("")
        searchQuery = ""
        binding.webdavSearchClear.visibility = View.GONE
        hideKeyboard()
    }

    /** Show all entries or only those whose name contains [query], updating the list instantly. */
    private fun applySearchFilter(query: String) {
        searchQuery = query
        displayedEntries = if (query.isBlank())
            currentEntries
        else
            currentEntries.filter { it.name.contains(query, ignoreCase = true) }
        adapter.submit(displayedEntries)
        binding.webdavSearchClear.visibility =
            if (isSearchOpen() && query.isNotEmpty()) View.VISIBLE else View.GONE
        updateEmptyState()
    }

    private fun updateEmptyState() {
        val empty = displayedEntries.isEmpty()
        binding.webdavList.visibility = if (empty) View.INVISIBLE else View.VISIBLE
        binding.webdavEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        binding.webdavEmpty.text =
            if (empty && searchQuery.isNotBlank() && currentEntries.isNotEmpty())
                getString(R.string.webdav_search_no_matches)
            else
                getString(R.string.webdav_empty)
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Record the first visible row of the current folder before the list is replaced. */
    private fun rememberCurrentScrollPosition() {
        val url = currentUrl ?: return
        val layoutManager = binding.webdavList.layoutManager as? LinearLayoutManager ?: return
        val position = layoutManager.findFirstVisibleItemPosition()
        if (position == RecyclerView.NO_POSITION)
            return
        val firstView = layoutManager.findViewByPosition(position)
        val offset = firstView?.let { it.top - binding.webdavList.paddingTop } ?: 0
        scrollPositions[url.toString()] = ScrollPosition(position, offset)
    }

    /** Restore a folder's remembered scroll position, or start at the top for a new folder. */
    private fun restoreScrollPosition(url: HttpUrl) {
        val key = url.toString()
        val saved = scrollPositions[key]
        binding.webdavList.post {
            // Ignore a stale restore if another folder was opened in the meantime.
            if (destroyed || currentUrl?.toString() != key)
                return@post
            val layoutManager = binding.webdavList.layoutManager as? LinearLayoutManager
                ?: return@post
            if (saved != null)
                layoutManager.scrollToPositionWithOffset(saved.position, saved.offset)
            else
                layoutManager.scrollToPositionWithOffset(0, 0)
        }
    }

    private fun updateBrowserUi() {
        val path = currentUrl?.let { displayPath(it) }
        val subtitle = listOfNotNull(path, currentProtocol)
            .joinToString(" · ")
            .ifEmpty { null }
        supportActionBar?.subtitle = subtitle
        applySearchFilter(searchQuery)
        invalidateOptionsMenu()
    }

    private fun showProgress(show: Boolean) {
        binding.webdavProgress.visibility = if (show) View.VISIBLE else View.GONE
        if (show)
            binding.webdavEmpty.visibility = View.GONE
    }

    private fun displayPath(url: HttpUrl): String {
        val defaultPort = if (url.isHttps) 443 else 80
        val port = if (url.port != defaultPort) ":${url.port}" else ""
        return url.host + port + url.encodedPath
    }

    private fun showProtocolToast(protocol: String) {
        Toast.makeText(
            this,
            getString(R.string.webdav_connected_protocol, protocol),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setLoginEnabled(enabled: Boolean) {
        binding.webdavName.isEnabled = enabled
        binding.webdavUrl.isEnabled = enabled
        binding.webdavUser.isEnabled = enabled
        binding.webdavPassword.isEnabled = enabled
        binding.webdavSelfSigned.isEnabled = enabled
        binding.webdavSetDefault.isEnabled = enabled
        binding.webdavConnect.isEnabled = enabled
        binding.webdavCancel.isEnabled = enabled
        binding.webdavAddServer.isEnabled = enabled
        binding.webdavServerList.alpha = if (enabled) 1f else 0.5f
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun showError(e: Throwable) {
        val message = when (e) {
            is WebDavException.Auth -> getString(R.string.webdav_error_auth)
            is WebDavException.Http -> when (e.code) {
                404 -> getString(R.string.webdav_error_not_found)
                405 -> getString(R.string.webdav_error_propfind)
                else -> getString(R.string.webdav_error_http, e.code)
            }
            is WebDavException.NotWebDav -> getString(R.string.webdav_error_propfind)
            is WebDavException.Empty -> getString(R.string.webdav_error_generic)
            is UnknownHostException -> getString(R.string.webdav_error_host)
            is ConnectException -> getString(R.string.webdav_error_connect)
            is SocketTimeoutException -> getString(R.string.webdav_error_timeout)
            is SSLHandshakeException, is SSLPeerUnverifiedException ->
                getString(R.string.webdav_error_tls)
            else -> e.message?.takeIf { it.isNotBlank() }
                ?: getString(R.string.webdav_error_generic)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.webdav_error_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private class EntryAdapter(
        private val onClick: (WebDavSession.Entry) -> Unit,
    ) : RecyclerView.Adapter<EntryAdapter.Holder>() {
        private val items = ArrayList<WebDavSession.Entry>()

        fun submit(newItems: List<WebDavSession.Entry>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.nnf_filepicker_listitem_dir, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position], onClick)
        }

        override fun getItemCount() = items.size

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val icon: ImageView = view.findViewById<ImageView>(R.id.item_icon)
            private val text: TextView = view.findViewById<TextView>(android.R.id.text1)

            fun bind(entry: WebDavSession.Entry, onClick: (WebDavSession.Entry) -> Unit) {
                text.text = entry.name
                icon.setImageResource(
                    if (entry.isDirectory)
                        R.drawable.nnf_ic_folder_black_48dp
                    else
                        R.drawable.ic_file_white_48dp
                )
                itemView.setOnClickListener { onClick(entry) }
            }
        }
    }

    companion object {
        private const val TAG = "mpv"
        private const val KEY_URL = "webdav_last_url"
        private const val KEY_USER = "webdav_last_user"
        private const val KEY_SELF_SIGNED = "webdav_allow_self_signed"
        private const val KEY_MIGRATED = "webdav_servers_migrated"

        private const val ACTION_SET_DEFAULT = 1
        private const val ACTION_EDIT = 2
        private const val ACTION_DELETE = 3
    }
}
