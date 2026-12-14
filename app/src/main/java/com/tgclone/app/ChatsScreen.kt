package com.tgclone.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import coil.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class ChatDialogItem(
    val id: String,
    val title: String,
    val username: String,
    val type: String,
    val isForum: Boolean,
    val archived: Boolean,
    val pinned: Boolean,
    val unread: Int,
    val lastMsg: String,
    val lastTime: String,
    val restricted: Boolean,
    val folderIds: List<Int> = emptyList()
)

data class ChatMsgItem(
    val id: Int,
    val out: Boolean,
    val sender: String,
    val fwdFrom: String,
    val replyPreview: String,
    val time: String,
    val dateLabel: String,
    val text: String,
    val mediaType: String,
    val fileName: String,
    val sizeMb: Double,
    val duration: String,
    val hasThumb: Boolean,
    val msgLink: String,
    val views: Int,
    val resumeMs: Long,
    val restricted: Boolean,
    val showDateHeader: Boolean
)

class ChatsScreen(
    private val ctx: Context,
    private val pal: AppPalette,
    private val scope: CoroutineScope,
    private val vm: AppViewModel,
    private val onRequestFilePick: () -> Unit
) {
    private lateinit var accSwitcherRow: LinearLayout
    private lateinit var folderSwitcherRow: LinearLayout
    private lateinit var listSection: LinearLayout
    private lateinit var roomSection: LinearLayout
    private lateinit var dialogSwipeRefresh: SwipeRefreshLayout
    private lateinit var dialogRecycler: RecyclerView
    private lateinit var dialogCountTv: TextView
    private lateinit var searchInp: EditText

    private lateinit var roomTitleTv: TextView
    private lateinit var roomSubTv: TextView
    private lateinit var roomSearchInp: EditText
    private lateinit var roomCountTv: TextView
    private lateinit var topicsScroll: HorizontalScrollView
    private lateinit var topicsRow: LinearLayout
    private lateinit var pinnedTv: TextView
    private lateinit var msgRecycler: RecyclerView
    private lateinit var replyBar: LinearLayout
    private lateinit var replyLabelTv: TextView
    private lateinit var msgInput: EditText

    private var lastAccSig = ""
    private var loadedInitial = false
    private var oldestMsgId = 0
    private var isLoadingOlder = false
    private var hasMoreOlder = true
    private var roomRequestToken = 0
    private var replyToId = 0
    private var currentMessages = mutableListOf<ChatMsgItem>()
    private var cachedDialogs = listOf<ChatDialogItem>()
    private var cachedFolders = listOf<Pair<Int, String>>()

    private val dialogAdapter = DialogListAdapter()
    private val msgAdapter = MessageListAdapter()

    fun isInChatRoom(): Boolean = ::roomSection.isInitialized && roomSection.visibility == View.VISIBLE

    fun exitChatRoomToList() {
        vm.activeOpenChatId = ""
        vm.activeTopicId = 0
        replyToId = 0
        if (::replyBar.isInitialized) replyBar.visibility = View.GONE
        if (::roomSection.isInitialized) roomSection.visibility = View.GONE
        if (::listSection.isInitialized) listSection.visibility = View.VISIBLE
    }

    fun build(): View {
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // Account Switcher Pills
        val accCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ThemeSystem.dp(ctx, 12), ThemeSystem.dp(ctx, 5), ThemeSystem.dp(ctx, 12), ThemeSystem.dp(ctx, 2))
        }
        val hScroll = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false }
        accSwitcherRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        hScroll.addView(accSwitcherRow)
        accCard.addView(hScroll)
        root.addView(accCard)

        // Telegram-native folder tabs (synced separately for each account)
        val folderCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ThemeSystem.dp(ctx, 12), ThemeSystem.dp(ctx, 2), ThemeSystem.dp(ctx, 12), ThemeSystem.dp(ctx, 3))
        }
        val folderScroll = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false }
        folderSwitcherRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        folderScroll.addView(folderSwitcherRow)
        folderCard.addView(folderScroll)
        root.addView(folderCard)

        // SECTION A: DIALOGS LIST (RecyclerView + DiffUtil + SwipeRefresh)
        listSection = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val filterCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ThemeSystem.dp(ctx, 14), ThemeSystem.dp(ctx, 6), ThemeSystem.dp(ctx, 14), ThemeSystem.dp(ctx, 6))
        }
        val sRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchInp = ThemeSystem.inputField(ctx, pal, "Search channel, @username or link...").apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    loadDialogs(instantCache = false)
                    true
                } else false
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, ThemeSystem.dp(ctx, 8), 0)
            }
        }
        sRow.addView(searchInp)
        sRow.addView(ThemeSystem.chipButton(ctx, "Search", pal.primary, Color.WHITE, 0.35f, 0) {
            loadDialogs(instantCache = false)
        })
        filterCard.addView(sRow)

        val fScroll = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false }
        val fRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val cats = listOf(
            Pair("all", "All"),
            Pair("channel", "Channels"),
            Pair("group", "Groups"),
            Pair("private", "Private"),
            Pair("archived", "Archived")
        )
        for ((key, lbl) in cats) {
            val btn = Button(ctx).apply {
                text = lbl
                setTextColor(Color.WHITE)
                isAllCaps = false
                minimumHeight = ThemeSystem.dp(ctx, 48)
                background = ThemeSystem.roundedBg(if (key == vm.activeChatFilter) pal.primary else pal.surfaceElevated, 12, null, ctx)
                setPadding(ThemeSystem.dp(ctx, 14), 0, ThemeSystem.dp(ctx, 14), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, ThemeSystem.dp(ctx, 6), 0) }
                setOnClickListener {
                    vm.activeChatFilter = key
                    for (idx in 0 until fRow.childCount) {
                        val child = fRow.getChildAt(idx) as? Button ?: continue
                        val sel = (idx == cats.indexOfFirst { it.first == key })
                        child.background = ThemeSystem.roundedBg(if (sel) pal.primary else pal.surfaceElevated, 12, null, ctx)
                    }
                    loadDialogs(instantCache = true)
                }
            }
            fRow.addView(btn)
        }
        fScroll.addView(fRow)
        filterCard.addView(fScroll)

        dialogCountTv = TextView(ctx).apply {
            text = "All joined channels, groups & archived chats"
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, ThemeSystem.dp(ctx, 6), 0, 0)
        }
        filterCard.addView(dialogCountTv)
        listSection.addView(filterCard)

        dialogSwipeRefresh = SwipeRefreshLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setOnRefreshListener { loadDialogs(instantCache = false) }
        }
        dialogRecycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = dialogAdapter
        }
        dialogSwipeRefresh.addView(dialogRecycler)
        listSection.addView(dialogSwipeRefresh, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(listSection, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // SECTION B: CHAT ROOM (Sticky Search + Media Filter Chips + RecyclerView + Composer)
        roomSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val headerCard = ThemeSystem.card(ctx, pal)
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(ThemeSystem.chipButton(ctx, "Back", pal.surfaceElevated, pal.textPrimary, 0.35f, 8) {
            exitChatRoomToList()
        })
        val titleBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        roomTitleTv = TextView(ctx).apply {
            text = "Chat"
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        roomSubTv = TextView(ctx).apply {
            text = ""
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        titleBox.addView(roomTitleTv)
        titleBox.addView(roomSubTv)
        topRow.addView(titleBox)

        topRow.addView(ThemeSystem.chipButton(ctx, "Menu", pal.surfaceElevated, pal.textPrimary, 0.35f, 0) {
            showRoomOptionsMenu()
        })
        headerCard.addView(topRow)

        pinnedTv = TextView(ctx).apply {
            setTextColor(pal.warning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            setPadding(0, ThemeSystem.dp(ctx, 6), 0, 0)
        }
        headerCard.addView(pinnedTv)

        topicsScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
        topicsRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        topicsScroll.addView(topicsRow)
        headerCard.addView(topicsScroll)

        // Sticky In-Chat Search & Media Filter Chips
        val rSearchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        roomSearchInp = ThemeSystem.inputField(ctx, pal, "Search in chat...").apply {
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    openRoom(vm.activeOpenChatId, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
                    true
                } else false
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, ThemeSystem.dp(ctx, 6), 0)
            }
        }
        rSearchRow.addView(roomSearchInp)
        rSearchRow.addView(ThemeSystem.chipButton(ctx, "Go", pal.primary, Color.WHITE, 0.28f, 0) {
            openRoom(vm.activeOpenChatId, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
        })
        headerCard.addView(rSearchRow)

        val mFilterRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val mediaFilters = listOf(
            Pair("all", "All"),
            Pair("video", "Videos"),
            Pair("file", "Files/PDF"),
            Pair("photo", "Photos")
        )
        for ((mfKey, mfLabel) in mediaFilters) {
            mFilterRow.addView(ThemeSystem.chipButton(
                ctx,
                mfLabel,
                if (mfKey == vm.activeRoomMediaFilter) pal.primary else pal.surfaceElevated,
                Color.WHITE,
                1f,
                4
            ) {
                vm.activeRoomMediaFilter = mfKey
                for (k in 0 until mFilterRow.childCount) {
                    val b = mFilterRow.getChildAt(k) as? Button ?: continue
                    val active = (k == mediaFilters.indexOfFirst { it.first == mfKey })
                    b.background = ThemeSystem.roundedBg(if (active) pal.primary else pal.surfaceElevated, 12, null, ctx)
                }
                openRoom(vm.activeOpenChatId, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
            })
        }
        headerCard.addView(mFilterRow)

        val navBarRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        navBarRow.addView(ThemeSystem.chipButton(ctx, "Jump Latest", pal.accent, Color.WHITE, 1f, 0) {
            if (currentMessages.isNotEmpty()) msgRecycler.smoothScrollToPosition(currentMessages.size - 1)
        })
        headerCard.addView(navBarRow)

        roomCountTv = TextView(ctx).apply {
            text = ""
            setTextColor(pal.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        headerCard.addView(roomCountTv)
        roomSection.addView(headerCard)

        msgRecycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx).apply { stackFromEnd = true }
            adapter = msgAdapter
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        roomSection.addView(msgRecycler)
        msgRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                // Telegram-style history loading: fetch the next older page automatically.
                if (dy < 0 && lm.findFirstVisibleItemPosition() <= 2 &&
                    !isLoadingOlder && hasMoreOlder && oldestMsgId > 0
                ) {
                    openRoom(vm.activeOpenChatId, vm.activeOpenChatTitle, loadOlder = true, topicId = vm.activeTopicId)
                }
            }
        })

        // Bottom Composer
        val compCard = ThemeSystem.card(ctx, pal)
        replyBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        replyLabelTv = TextView(ctx).apply {
            setTextColor(pal.primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        replyBar.addView(replyLabelTv)
        replyBar.addView(ThemeSystem.chipButton(ctx, "Cancel", pal.danger, Color.WHITE, 0.3f, 0) {
            replyToId = 0
            replyBar.visibility = View.GONE
        })
        compCard.addView(replyBar)

        val sendRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sendRow.addView(ThemeSystem.chipButton(ctx, "Attach", pal.surfaceElevated, pal.textPrimary, 0.35f, 6) {
            onRequestFilePick()
        })
        msgInput = ThemeSystem.inputField(ctx, pal, "Write a message...").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, ThemeSystem.dp(ctx, 6), 0)
            }
        }
        sendRow.addView(msgInput)
        sendRow.addView(ThemeSystem.chipButton(ctx, "Send", pal.success, Color.WHITE, 0.35f, 0) {
            val txt = msgInput.text.toString().trim()
            if (txt.isBlank() || vm.activeOpenChatId.isBlank()) return@chipButton
            msgInput.setText("")
            val rep = if (replyToId > 0) replyToId else vm.activeTopicId
            replyToId = 0
            replyBar.visibility = View.GONE
            scope.launch {
                val res = vm.callChatApi("ui_chat_send_text", vm.activeChatAccId, vm.activeOpenChatId, txt, rep)
                if (res.optBoolean("ok")) {
                    openRoom(vm.activeOpenChatId, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
                } else {
                    ThemeSystem.showSnack(roomSection, res.optString("message", "Send failed"))
                }
            }
        })
        compCard.addView(sendRow)
        roomSection.addView(compCard)

        root.addView(
            roomSection,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        return root
    }

    fun bind(snap: UiStateSnapshot) {
        val d = snap.rawJson
        val accs = d.optJSONArray("accounts") ?: JSONArray()
        val sig = "${accs}|${vm.activeChatAccId}"
        if (sig != lastAccSig) {
            lastAccSig = sig
            accSwitcherRow.removeAllViews()
            if (accs.length() > 0) {
                if (vm.activeChatAccId.isBlank()) {
                    vm.activeChatAccId = accs.getJSONObject(0).getString("id")
                }
                for (i in 0 until accs.length()) {
                    val a = accs.getJSONObject(i)
                    val aid = a.getString("id")
                    val name = a.optString("name")
                    val isSel = (aid == vm.activeChatAccId)
                    val pill = Button(ctx).apply {
                        text = name
                        setTextColor(Color.WHITE)
                        isAllCaps = false
                        minimumHeight = ThemeSystem.dp(ctx, 48)
                        background = ThemeSystem.roundedBg(if (isSel) pal.success else pal.surfaceElevated, 20, null, ctx)
                        setPadding(ThemeSystem.dp(ctx, 16), 0, ThemeSystem.dp(ctx, 16), 0)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 0, ThemeSystem.dp(ctx, 8), 0) }
                        setOnClickListener {
                            vm.activeChatAccId = aid
                            vm.activeChatFolderId = 0
                            lastAccSig = ""
                            exitChatRoomToList()
                            loadDialogs(instantCache = true)
                        }
                    }
                    accSwitcherRow.addView(pill)
                }
            }
        }

        if (!loadedInitial && snap.loggedIn) {
            loadedInitial = true
            loadDialogs(instantCache = true)
        }
    }

    fun loadDialogs(instantCache: Boolean) {
        val q = if (::searchInp.isInitialized) searchInp.text.toString().trim() else ""
        val f = vm.activeChatFilter
        val acc = vm.activeChatAccId

        scope.launch {
            if (instantCache) {
                val cRes = vm.callChatApi("ui_chat_get_dialogs", acc, f, q, "true")
                val cArr = cRes.optJSONObject("data")?.optJSONArray("chats") ?: JSONArray()
                if (cArr.length() > 0) {
                    val items = parseDialogs(cArr)
                    cachedDialogs = items
                    applyFolderSelection()
                    dialogCountTv.text = "${visibleDialogs().size} Chats (Cached • Syncing live...)"
                }
            }
            val liveRes = vm.callChatApi("ui_chat_get_dialogs", acc, f, q, "false")
            dialogSwipeRefresh.isRefreshing = false
            if (liveRes.optBoolean("ok")) {
                val data = liveRes.optJSONObject("data") ?: JSONObject()
                val arr = data.optJSONArray("chats") ?: JSONArray()
                val items = parseDialogs(arr)
                cachedDialogs = items
                val folderArr = data.optJSONArray("folders") ?: JSONArray()
                cachedFolders = buildList {
                    for (i in 0 until folderArr.length()) {
                        val f = folderArr.optJSONObject(i) ?: continue
                        add(f.optInt("id") to f.optString("title", "Folder"))
                    }
                }.ifEmpty { listOf(0 to "All Chats") }
                renderFolderTabs()
                applyFolderSelection()
                dialogCountTv.text = "${visibleDialogs().size} Chats • Telegram folders synced"
            } else {
                dialogCountTv.text = liveRes.optString("message", "Could not load chats")
            }
        }
    }

    private fun parseDialogs(arr: JSONArray): List<ChatDialogItem> {
        val list = ArrayList<ChatDialogItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(
                ChatDialogItem(
                    id = o.getString("id"),
                    title = o.optString("title"),
                    username = o.optString("username"),
                    type = o.optString("type", "group"),
                    isForum = o.optBoolean("is_forum"),
                    archived = o.optBoolean("archived"),
                    pinned = o.optBoolean("pinned"),
                    unread = o.optInt("unread"),
                    lastMsg = o.optString("last_msg"),
                    lastTime = o.optString("last_time"),
                    restricted = o.optBoolean("restricted"),
                    folderIds = o.optJSONArray("folder_ids")?.let { ids ->
                        (0 until ids.length()).mapNotNull { idx -> if (ids.isNull(idx)) null else ids.optInt(idx) }
                    } ?: emptyList()
                )
            )
        }
        return list
    }

    private fun visibleDialogs(): List<ChatDialogItem> {
        val selected = vm.activeChatFolderId
        return if (selected == 0) cachedDialogs else cachedDialogs.filter { selected in it.folderIds }
    }

    private fun applyFolderSelection() {
        val visible = visibleDialogs()
        dialogAdapter.submitList(visible)
        if (::dialogCountTv.isInitialized) dialogCountTv.text = "${visible.size} Chats • Telegram folder"
    }

    private fun renderFolderTabs() {
        if (!::folderSwitcherRow.isInitialized) return
        folderSwitcherRow.removeAllViews()
        for ((folderId, title) in cachedFolders) {
            folderSwitcherRow.addView(ThemeSystem.chipButton(
                ctx, title,
                if (folderId == vm.activeChatFolderId) pal.primary else pal.surfaceElevated,
                Color.WHITE, 1f, 5
            ) {
                vm.activeChatFolderId = folderId
                for (i in 0 until folderSwitcherRow.childCount) {
                    val child = folderSwitcherRow.getChildAt(i) as? Button ?: continue
                    val active = cachedFolders.getOrNull(i)?.first == folderId
                    child.background = ThemeSystem.roundedBg(if (active) pal.primary else pal.surfaceElevated, 12, null, ctx)
                }
                applyFolderSelection()
            })
        }
    }

    fun openRoom(chatId: String, chatTitle: String, loadOlder: Boolean, topicId: Int = 0) {
        if (loadOlder && (isLoadingOlder || !hasMoreOlder || oldestMsgId <= 0)) return
        vm.activeOpenChatId = chatId
        vm.activeOpenChatTitle = chatTitle
        vm.activeTopicId = topicId
        roomTitleTv.text = chatTitle
        listSection.visibility = View.GONE
        roomSection.visibility = View.VISIBLE

        val offset = if (loadOlder) oldestMsgId else 0
        val requestToken = if (loadOlder) roomRequestToken else ++roomRequestToken
        val layoutManager = msgRecycler.layoutManager as? LinearLayoutManager
        val anchorPosition = if (loadOlder) layoutManager?.findFirstVisibleItemPosition() ?: 0 else 0
        val anchorTop = if (loadOlder && anchorPosition >= 0) {
            layoutManager?.findViewByPosition(anchorPosition)?.top ?: 0
        } else 0
        if (loadOlder) {
            isLoadingOlder = true
            roomCountTv.text = "Loading older messages..."
        } else {
            isLoadingOlder = false
            hasMoreOlder = true
            oldestMsgId = 0
            currentMessages.clear()
            msgAdapter.submitList(emptyList())
            roomCountTv.text = "Loading messages..."
        }
        val mFilter = vm.activeRoomMediaFilter
        val rQuery = if (::roomSearchInp.isInitialized) roomSearchInp.text.toString().trim() else ""

        scope.launch {
            val res = vm.callChatApi("ui_chat_get_messages", vm.activeChatAccId, chatId, offset, topicId, mFilter, rQuery, 45)
            if (requestToken != roomRequestToken) return@launch
            if (!res.optBoolean("ok")) {
                if (loadOlder) isLoadingOlder = false
                roomCountTv.text = res.optString("message", "Error")
                return@launch
            }
            val data = res.optJSONObject("data") ?: JSONObject()
            roomSubTv.text = data.optString("sub_info")
            val pinTxt = data.optString("pinned_preview")
            pinnedTv.text = pinTxt
            pinnedTv.visibility = if (pinTxt.isNotBlank()) View.VISIBLE else View.GONE

            val topics = data.optJSONArray("topics") ?: JSONArray()
            if (data.optBoolean("is_forum") && topics.length() > 0) {
                topicsScroll.visibility = View.VISIBLE
                topicsRow.removeAllViews()
                fun addTopic(tid: Int, title: String) {
                    val sel = (tid == vm.activeTopicId)
                    topicsRow.addView(Button(ctx).apply {
                        text = title
                        setTextColor(Color.WHITE)
                        isAllCaps = false
                        minimumHeight = ThemeSystem.dp(ctx, 48)
                        background = ThemeSystem.roundedBg(if (sel) pal.primary else pal.surfaceElevated, 16, null, ctx)
                        setPadding(ThemeSystem.dp(ctx, 12), 0, ThemeSystem.dp(ctx, 12), 0)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 0, ThemeSystem.dp(ctx, 6), 0) }
                        setOnClickListener { openRoom(chatId, chatTitle, loadOlder = false, topicId = tid) }
                    })
                }
                addTopic(0, "All Topics")
                for (tIdx in 0 until topics.length()) {
                    val t = topics.getJSONObject(tIdx)
                    addTopic(t.getInt("id"), t.optString("title"))
                }
            } else {
                topicsScroll.visibility = View.GONE
            }

            val mArr = data.optJSONArray("messages") ?: JSONArray()
            val parsed = ArrayList<ChatMsgItem>(mArr.length())
            var prevDate = ""
            for (i in 0 until mArr.length()) {
                val m = mArr.getJSONObject(i)
                val dLbl = m.optString("date_label")
                val showDate = dLbl.isNotBlank() && dLbl != prevDate
                prevDate = dLbl
                parsed.add(
                    ChatMsgItem(
                        id = m.getInt("id"),
                        out = m.optBoolean("out"),
                        sender = m.optString("sender"),
                        fwdFrom = m.optString("fwd_from"),
                        replyPreview = m.optString("reply_preview"),
                        time = m.optString("time"),
                        dateLabel = dLbl,
                        text = m.optString("text"),
                        mediaType = m.optString("media_type"),
                        fileName = m.optString("file_name"),
                        sizeMb = m.optDouble("size_mb"),
                        duration = m.optString("duration"),
                        hasThumb = m.optBoolean("has_thumb"),
                        msgLink = m.optString("msg_link"),
                        views = m.optInt("views"),
                        resumeMs = m.optLong("resume_ms"),
                        restricted = m.optBoolean("restricted"),
                        showDateHeader = showDate
                    )
                )
            }

            if (loadOlder) {
                val existingIds = currentMessages.asSequence().map { it.id }.toHashSet()
                val uniqueOlder = parsed.filterNot { it.id in existingIds }
                if (uniqueOlder.isNotEmpty()) {
                    currentMessages.addAll(0, uniqueOlder)
                    oldestMsgId = minOf(oldestMsgId, uniqueOlder.first().id)
                }
                hasMoreOlder = parsed.size >= 45
                isLoadingOlder = false
            } else {
                currentMessages = parsed.distinctBy { it.id }.toMutableList()
                oldestMsgId = currentMessages.firstOrNull()?.id ?: 0
                hasMoreOlder = parsed.size >= 45
            }
            roomCountTv.text = "Showing ${currentMessages.size} messages ($mFilter)" +
                if (hasMoreOlder) " • Scroll up for older" else " • Beginning reached"
            msgAdapter.submitList(currentMessages.toList()) {
                if (loadOlder && currentMessages.isNotEmpty()) {
                    val safePosition = anchorPosition.coerceIn(0, currentMessages.lastIndex)
                    (msgRecycler.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(safePosition + parsed.size, anchorTop)
                } else if (currentMessages.isNotEmpty()) {
                    msgRecycler.scrollToPosition(currentMessages.size - 1)
                }
            }
        }
    }

    private fun showRoomOptionsMenu() {
        val cid = vm.activeOpenChatId
        if (cid.isBlank()) return
        val opts = arrayOf("Set as Clone Target Group", "Mute Notifications", "Unmute Notifications", "Leave Channel/Group")
        AlertDialog.Builder(ctx)
            .setTitle(vm.activeOpenChatTitle)
            .setItems(opts) { _, idx ->
                scope.launch {
                    when (idx) {
                        0 -> {
                            val r = vm.callStateApi("ui_set_dest_group", cid)
                            ThemeSystem.showSnack(roomSection, r.optString("message", "Updated"))
                            vm.refreshState()
                        }
                        1 -> {
                            val r = vm.callChatApi("ui_chat_msg_action", vm.activeChatAccId, cid, 0, "mute", "")
                            ThemeSystem.showSnack(roomSection, r.optString("message", "Muted"))
                        }
                        2 -> {
                            val r = vm.callChatApi("ui_chat_msg_action", vm.activeChatAccId, cid, 0, "unmute", "")
                            ThemeSystem.showSnack(roomSection, r.optString("message", "Unmuted"))
                        }
                        3 -> {
                            ThemeSystem.confirmAction(ctx, "Leave Chat?", "Leave ${vm.activeOpenChatTitle}?", "Leave") {
                                scope.launch {
                                    vm.callChatApi("ui_chat_msg_action", vm.activeChatAccId, cid, 0, "leave", "")
                                    exitChatRoomToList()
                                    loadDialogs(instantCache = false)
                                }
                            }
                        }
                    }
                }
            }
            .show()
    }

    fun getCurrentComposerCaption(): String = if (::msgInput.isInitialized) msgInput.text.toString().trim() else ""
    fun clearComposerAfterUpload() {
        if (::msgInput.isInitialized) msgInput.setText("")
        replyToId = 0
        if (::replyBar.isInitialized) replyBar.visibility = View.GONE
    }
    fun getReplyOrTopicId(): Int = if (replyToId > 0) replyToId else vm.activeTopicId

    // ---- RecyclerView Adapter 1: Dialogs ----
    inner class DialogListAdapter : ListAdapter<ChatDialogItem, DialogListAdapter.VH>(
        object : DiffUtil.ItemCallback<ChatDialogItem>() {
            override fun areItemsTheSame(a: ChatDialogItem, b: ChatDialogItem) = a.id == b.id
            override fun areContentsTheSame(a: ChatDialogItem, b: ChatDialogItem) = a == b
        }
    ) {
        inner class VH(val root: LinearLayout, val avatarTv: TextView, val titleTv: TextView, val subTv: TextView, val metaTv: TextView) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ThemeSystem.roundedBg(pal.bg, 0, null, ctx)
                val p = ThemeSystem.dp(ctx, 10)
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 8)) }
            }
            val avatarTv = TextView(ctx).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.DEFAULT_BOLD
                val d = ThemeSystem.dp(ctx, 52)
                layoutParams = LinearLayout.LayoutParams(d, d).apply {
                    setMargins(0, 0, ThemeSystem.dp(ctx, 12), 0)
                }
            }
            val left = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tTv = TextView(ctx).apply {
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val sTv = TextView(ctx).apply {
                setTextColor(pal.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
            }
            val mTv = TextView(ctx).apply {
                setTextColor(pal.primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
            }
            left.addView(tTv)
            left.addView(sTv)
            row.addView(avatarTv)
            row.addView(left)
            row.addView(mTv)
            return VH(row, avatarTv, tTv, sTv, mTv)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            holder.titleTv.text = item.title + if (item.pinned) "  📌" else ""
            holder.subTv.text = item.lastMsg.ifBlank { item.username }.ifBlank { item.type.replaceFirstChar { it.uppercase() } }
            holder.metaTv.text = item.lastTime + if (item.unread > 0) "  •  ${item.unread}" else ""
            val initials = item.title.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.take(2)
                .mapNotNull { it.firstOrNull()?.uppercaseChar() }.joinToString("").ifBlank { "•" }
            holder.avatarTv.text = initials
            val colors = listOf(0xFF4F8EDC.toInt(), 0xFF8E63C7.toInt(), 0xFF2D9D8F.toInt(), 0xFFE08A45.toInt(), 0xFFCB668A.toInt(), 0xFF6686A8.toInt())
            holder.avatarTv.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(colors[(item.title.hashCode() and Int.MAX_VALUE) % colors.size])
            }
            holder.root.setOnClickListener {
                vm.activeRoomMediaFilter = "all"
                if (::roomSearchInp.isInitialized) roomSearchInp.setText("")
                openRoom(item.id, item.title, loadOlder = false, topicId = 0)
            }
        }
    }

    // ---- RecyclerView Adapter 2: Chat Room Messages (with Coil X-Stream-Token & Media3 Player Launch) ----
    inner class MessageListAdapter : ListAdapter<ChatMsgItem, MessageListAdapter.MVH>(
        object : DiffUtil.ItemCallback<ChatMsgItem>() {
            override fun areItemsTheSame(a: ChatMsgItem, b: ChatMsgItem) = a.id == b.id
            override fun areContentsTheSame(a: ChatMsgItem, b: ChatMsgItem) = a == b
        }
    ) {
        inner class MVH(
            val wrapper: LinearLayout,
            val dateTv: TextView,
            val bubble: LinearLayout,
            val headerTv: TextView,
            val replyTv: TextView,
            val thumbIv: ImageView,
            val mediaTv: TextView,
            val bodyTv: TextView,
            val btnRow: LinearLayout
        ) : RecyclerView.ViewHolder(wrapper)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MVH {
            val wrapper = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, ThemeSystem.dp(ctx, 8)) }
            }
            val dateTv = TextView(ctx).apply {
                setTextColor(pal.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                setPadding(0, ThemeSystem.dp(ctx, 4), 0, ThemeSystem.dp(ctx, 6))
                visibility = View.GONE
            }
            val bubble = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val p = ThemeSystem.dp(ctx, 12)
                setPadding(p, p, p, p)
            }
            val headerTv = TextView(ctx).apply {
                setTextColor(pal.primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val replyTv = TextView(ctx).apply {
                setTextColor(pal.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                visibility = View.GONE
            }
            val thumbIv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = "Media thumbnail"
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    ThemeSystem.dp(ctx, 180)
                ).apply { setMargins(0, ThemeSystem.dp(ctx, 6), 0, ThemeSystem.dp(ctx, 6)) }
            }
            val mediaTv = TextView(ctx).apply {
                setTextColor(pal.success)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                visibility = View.GONE
            }
            val bodyTv = TextView(ctx).apply {
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                visibility = View.GONE
            }
            val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }

            bubble.addView(headerTv)
            bubble.addView(replyTv)
            bubble.addView(thumbIv)
            bubble.addView(mediaTv)
            bubble.addView(bodyTv)
            bubble.addView(btnRow)
            wrapper.addView(dateTv)
            wrapper.addView(bubble)
            return MVH(wrapper, dateTv, bubble, headerTv, replyTv, thumbIv, mediaTv, bodyTv, btnRow)
        }

        override fun onBindViewHolder(h: MVH, position: Int) {
            val m = getItem(position)
            val snap = vm.state.value
            val port = snap.streamPort
            val token = snap.streamToken
            val acc = vm.activeChatAccId
            val cid = vm.activeOpenChatId

            if (m.showDateHeader) {
                h.dateTv.text = m.dateLabel
                h.dateTv.visibility = View.VISIBLE
            } else {
                h.dateTv.visibility = View.GONE
            }

            h.bubble.background = ThemeSystem.roundedBg(
                if (m.out) pal.bubbleOut else pal.bubbleIn,
                14,
                pal.stroke,
                ctx
            )
            h.headerTv.text = "${m.sender} • ${m.time} (#${m.id})"

            if (m.replyPreview.isNotBlank()) {
                h.replyTv.text = "| ${m.replyPreview}"
                h.replyTv.visibility = View.VISIBLE
            } else {
                h.replyTv.visibility = View.GONE
            }

            // P0 1.5 & P2 3.3: Load thumbnail via Coil with X-Stream-Token header
            if (m.hasThumb && port > 0 && token.isNotBlank()) {
                h.thumbIv.visibility = View.VISIBLE
                val thumbUrl = "http://127.0.0.1:$port/thumb?acc_id=${Uri.encode(acc)}&chat_id=${Uri.encode(cid)}&msg_id=${m.id}"
                h.thumbIv.load(thumbUrl) {
                    addHeader("X-Stream-Token", token)
                    crossfade(true)
                }
                h.thumbIv.setOnClickListener {
                    if (m.mediaType == "video") {
                        launchMedia3Player(port, token, acc, cid, m)
                    } else {
                        openFullPhoto(port, token, acc, cid, m)
                    }
                }
            } else {
                h.thumbIv.visibility = View.GONE
            }

            if (m.mediaType.isNotBlank()) {
                val resumeTag = if (m.resumeMs > 3000L) " [Resume]" else ""
                h.mediaTv.text = "[${m.mediaType.uppercase()}] ${m.fileName} (${m.sizeMb} MB)$resumeTag"
                h.mediaTv.visibility = View.VISIBLE
            } else {
                h.mediaTv.visibility = View.GONE
            }

            if (m.text.isNotBlank()) {
                h.bodyTv.text = m.text
                h.bodyTv.visibility = View.VISIBLE
            } else {
                h.bodyTv.visibility = View.GONE
            }

            h.btnRow.removeAllViews()
            if (m.mediaType == "video") {
                h.btnRow.addView(ThemeSystem.chipButton(ctx, "Watch", pal.primary, Color.WHITE, 1f, 4) {
                    launchMedia3Player(port, token, acc, cid, m)
                })
            }
            if (m.mediaType.isNotBlank() && !m.restricted) {
                h.btnRow.addView(ThemeSystem.chipButton(ctx, "Send TG", pal.success, Color.WHITE, 1f, 4) {
                    promptTransfer(acc, cid, m, "telegram")
                })
                h.btnRow.addView(ThemeSystem.chipButton(ctx, "Save", pal.accent, Color.WHITE, 1f, 4) {
                    promptTransfer(acc, cid, m, "phone")
                })
            }
            h.btnRow.addView(ThemeSystem.chipButton(ctx, "Reply", pal.surfaceElevated, pal.textPrimary, 0.9f, 4) {
                replyToId = m.id
                replyLabelTv.text = "Replying to #${m.id} (${m.sender})"
                replyBar.visibility = View.VISIBLE
                msgInput.requestFocus()
            })
            h.btnRow.addView(ThemeSystem.chipButton(ctx, "More", pal.surfaceElevated, pal.textPrimary, 0.7f, 0) {
                showMsgMenu(acc, cid, m)
            })
        }
    }

    private fun launchMedia3Player(port: Int, token: String, acc: String, cid: String, m: ChatMsgItem) {
        if (port <= 0 || token.isBlank()) {
            ThemeSystem.showSnack(roomSection, "Stream server starting — retry in 1 second")
            return
        }
        val url = "http://127.0.0.1:$port/stream?acc_id=${Uri.encode(acc)}&chat_id=${Uri.encode(cid)}&msg_id=${m.id}"
        val intent = Intent(ctx, PlayerActivity::class.java).apply {
            putExtra("stream_url", url)
            putExtra("stream_token", token)
            putExtra("title", m.fileName)
            putExtra("media_key", "$acc:$cid:${m.id}")
            putExtra("resume_ms", m.resumeMs)
        }
        ctx.startActivity(intent)
    }

    private fun openFullPhoto(port: Int, token: String, acc: String, cid: String, m: ChatMsgItem) {
        val url = "http://127.0.0.1:$port/thumb?acc_id=${Uri.encode(acc)}&chat_id=${Uri.encode(cid)}&msg_id=${m.id}&full=1"
        val iv = ImageView(ctx).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        iv.load(url) { addHeader("X-Stream-Token", token) }
        AlertDialog.Builder(ctx)
            .setTitle(m.fileName)
            .setView(iv)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun promptTransfer(acc: String, cid: String, m: ChatMsgItem, mode: String) {
        val nameInp = ThemeSystem.inputField(ctx, pal, "Custom file name (Optional)").apply {
            setText(m.fileName.substringBeforeLast("."))
        }
        AlertDialog.Builder(ctx)
            .setTitle(if (mode == "telegram") "Stream to Target Group (RAM)" else "Save to Downloads/oTgram")
            .setView(nameInp)
            .setPositiveButton("Start") { _, _ ->
                scope.launch {
                    val res = vm.callTransferApi("ui_chat_transfer_msg", acc, cid, m.id, mode, nameInp.text.toString().trim())
                    ThemeSystem.showSnack(roomSection, res.optString("message", "Started"))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMsgMenu(acc: String, cid: String, m: ChatMsgItem) {
        val opts = mutableListOf("Copy Text", "Copy Link", "Pin Message")
        if (!m.restricted) opts.add("Forward to Chat")
        if (m.out && m.text.isNotBlank()) opts.add("Edit Message")
        opts.add("Delete Message")

        val arr = opts.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("Message #${m.id}")
            .setItems(arr) { _, idx ->
                when (arr[idx]) {
                    "Copy Text" -> {
                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("Text", m.text))
                        ThemeSystem.showSnack(roomSection, "Copied text")
                    }
                    "Copy Link" -> {
                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("Link", m.msgLink))
                        ThemeSystem.showSnack(roomSection, "Copied link")
                    }
                    "Pin Message" -> scope.launch {
                        val r = vm.callChatApi("ui_chat_msg_action", acc, cid, m.id, "pin", "")
                        ThemeSystem.showSnack(roomSection, r.optString("message", "Pinned"))
                    }
                    "Forward to Chat" -> {
                        if (cachedDialogs.isEmpty()) return@setItems
                        val names = Array<CharSequence>(cachedDialogs.size) { cachedDialogs[it].title }
                        AlertDialog.Builder(ctx)
                            .setTitle("Forward To")
                            .setItems(names) { _, pick ->
                                val dest = cachedDialogs[pick].id
                                scope.launch {
                                    val r = vm.callChatApi("ui_chat_msg_action", acc, cid, m.id, "forward", dest)
                                    ThemeSystem.showSnack(roomSection, r.optString("message", "Forwarded"))
                                }
                            }
                            .show()
                    }
                    "Edit Message" -> {
                        val editInp = ThemeSystem.inputField(ctx, pal, "Edit message").apply { setText(m.text) }
                        AlertDialog.Builder(ctx)
                            .setTitle("Edit Message")
                            .setView(editInp)
                            .setPositiveButton("Save") { _, _ ->
                                scope.launch {
                                    val r = vm.callChatApi("ui_chat_msg_action", acc, cid, m.id, "edit", editInp.text.toString())
                                    ThemeSystem.showSnack(roomSection, r.optString("message", "Edited"))
                                    openRoom(cid, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    "Delete Message" -> {
                        ThemeSystem.confirmAction(ctx, "Delete Message?", "Delete message #${m.id}?", "Delete") {
                            scope.launch {
                                val r = vm.callChatApi("ui_chat_msg_action", acc, cid, m.id, "delete", "")
                                ThemeSystem.showSnack(roomSection, r.optString("message", "Deleted"))
                                openRoom(cid, vm.activeOpenChatTitle, loadOlder = false, topicId = vm.activeTopicId)
                            }
                        }
                    }
                }
            }
            .show()
    }
}
