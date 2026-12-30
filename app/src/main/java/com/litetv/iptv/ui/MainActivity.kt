package com.litetv.iptv.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.litetv.iptv.LiteTvApp
import com.litetv.iptv.R
import com.litetv.iptv.data.Channel
import com.litetv.iptv.data.PlaylistSource
import com.litetv.iptv.databinding.ActivityMainBinding
import com.litetv.iptv.player.PlayerEngine
import com.litetv.iptv.tv.TvHomeChannelManager
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: LiteTvApp
    private lateinit var playerEngine: PlayerEngine

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var epgPreviewAdapter: EpgPreviewAdapter

    private var allChannels: List<Channel> = emptyList()
    private var visibleChannels: List<Channel> = emptyList()
    private var epgUrls: List<String> = emptyList()
    private var selectedGroupKey: String = GROUP_ALL
    private var currentChannel: Channel? = null
    // [v1.0.3] Lưu tạm kênh đang lướt bằng ▲/▼ trong thời gian chờ 1 giây trước khi play
    private var previewZapChannel: Channel? = null
    private var pendingDeepLinkChannelId: String? = null
    // [v1.0.4] Theo dõi vị trí mục đang chờ nhận focus khi RecyclerView cần cuộn sang item ngoài màn hình
    private var pendingGroupFocusPos: Int = RecyclerView.NO_POSITION
    private var pendingChannelFocusPos: Int = RecyclerView.NO_POSITION

    private val handler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var lastBackPressMs = 0L
    private var retryCount = 0
    private val numberBuffer = StringBuilder()

    private val hideOsdRunnable = Runnable {
        binding.osdInfoBar.visibility = View.GONE
    }

    // [v1.0.3] Sau 1 giây dừng ở kênh đã lướt ▲/▼ mới thực sự play và lưu vào mục Gần đây
    private val commitZapRunnable = Runnable {
        val target = previewZapChannel ?: return@Runnable
        previewZapChannel = null
        if (target.id != currentChannel?.id) {
            playChannel(target)
        }
    }

    private val commitNumberRunnable = Runnable {
        val num = numberBuffer.toString().toIntOrNull()
        numberBuffer.clear()
        binding.numberInputOsd.visibility = View.GONE
        if (num != null) {
            val target = allChannels.firstOrNull { it.number == num }
            if (target != null) {
                playChannel(target)
            } else {
                Toast.makeText(this, "Không tìm thấy kênh số $num", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val clockTicker = object : Runnable {
        override fun run() {
            val nowText = clockFormat.format(Date())
            binding.osdClock.text = nowText
            binding.overlayClock.text = nowText
            handler.postDelayed(this, 15_000L)
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importLocalPlaylistUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemUi()

        app = application as LiteTvApp
        pendingDeepLinkChannelId = extractDeepLinkChannelId(intent)

        initPlayer()
        initAdapters()
        initButtons()
        applyAspectRatio(app.prefs.aspectRatioMode)
        handler.post(clockTicker)

        loadActivePlaylist(forceRefresh = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val deepId = extractDeepLinkChannelId(intent)
        if (!deepId.isNullOrBlank()) {
            val target = allChannels.firstOrNull { it.id == deepId }
            if (target != null) {
                hideOverlay()
                hideQuickMenu()
                playChannel(target)
            } else {
                pendingDeepLinkChannelId = deepId
            }
        }
    }

    private fun extractDeepLinkChannelId(intent: Intent?): String? {
        val data = intent?.data ?: return null
        if (data.scheme == "litetv" && data.host == "play") {
            return data.getQueryParameter("id")
        }
        return null
    }

    private fun hideSystemUi() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun initPlayer() {
        playerEngine = PlayerEngine(this, app.okHttpClient, app.prefs.bufferProfile)
        binding.playerView.player = playerEngine.player

        playerEngine.player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        binding.loadingIndicator.visibility = View.VISIBLE
                        binding.errorBanner.visibility = View.GONE
                    }

                    Player.STATE_READY -> {
                        retryCount = 0
                        binding.loadingIndicator.visibility = View.GONE
                        binding.errorBanner.visibility = View.GONE
                        updateOsdTechInfo()
                    }

                    Player.STATE_ENDED -> {
                        binding.loadingIndicator.visibility = View.GONE
                        scheduleAutoRetry()
                    }

                    Player.STATE_IDLE -> {
                        binding.loadingIndicator.visibility = View.GONE
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateOsdTechInfo()
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateOsdTechInfo()
            }

            override fun onPlayerError(error: PlaybackException) {
                binding.loadingIndicator.visibility = View.GONE
                if (retryCount < 2 && currentChannel != null) {
                    scheduleAutoRetry()
                } else {
                    binding.errorMessage.text = PlayerEngine.friendlyError(error)
                    binding.errorBanner.visibility = View.VISIBLE
                    binding.btnRetry.requestFocus()
                }
            }
        })
    }

    private fun scheduleAutoRetry() {
        val ch = currentChannel ?: return
        retryCount++
        val delayMs = retryCount * 1500L
        binding.loadingIndicator.visibility = View.VISIBLE
        handler.postDelayed({
            if (currentChannel?.id == ch.id && !isFinishing) {
                playerEngine.playChannel(ch, app.prefs.udpxyUrl)
            }
        }, delayMs)
    }

    private fun initAdapters() {
        groupAdapter = GroupAdapter { entry, clicked ->
            selectedGroupKey = entry.key
            refreshChannelListForGroup(entry.key)
            if (clicked && visibleChannels.isNotEmpty()) {
                // [v1.0.4] Cuộn về đầu danh sách kênh và focus chắc chắn kênh đầu tiên khi bấm OK vào nhóm
                focusChannelAt(0)
            }
        }
        binding.rvGroups.layoutManager = LinearLayoutManager(this)
        // [v1.0.3] Tắt itemAnimator để tránh RecyclerView làm giật/mất focus khi điều khiển remote
        binding.rvGroups.itemAnimator = null
        // [v1.0.4] Fix mất trỏ remote TV: tắt focusable trực tiếp trên container RecyclerView
        // (constructor của RecyclerView tự bật isFocusableInTouchMode=true nên phải tắt bằng code)
        binding.rvGroups.isFocusable = false
        binding.rvGroups.isFocusableInTouchMode = false
        binding.rvGroups.adapter = groupAdapter

        channelAdapter = ChannelAdapter(
            epgRepository = app.epgRepository,
            isFavorite = { id -> app.prefs.getFavorites().contains(id) },
            onChannelClick = { channel ->
                hideOverlay()
                playChannel(channel)
            },
            onChannelLongClick = { channel ->
                toggleFavorite(channel)
            },
            onChannelFocused = { channel ->
                updateMiniEpgPreview(channel)
            }
        )
        binding.rvChannels.layoutManager = LinearLayoutManager(this)
        // [v1.0.3] Tắt itemAnimator trên danh sách kênh để giữ focus ổn định
        binding.rvChannels.itemAnimator = null
        // [v1.0.4] Tắt focusable trên container rvChannels để chỉ item kênh nhận focus
        binding.rvChannels.isFocusable = false
        binding.rvChannels.isFocusableInTouchMode = false
        binding.rvChannels.adapter = channelAdapter

        epgPreviewAdapter = EpgPreviewAdapter()
        binding.rvPreviewEpg.layoutManager = LinearLayoutManager(this)
        // [v1.0.4] Chặn khung EPG preview cướp focus vô hình khi bấm phím điều hướng
        binding.rvPreviewEpg.isFocusable = false
        binding.rvPreviewEpg.isFocusableInTouchMode = false
        binding.rvPreviewEpg.adapter = epgPreviewAdapter
    }

    private fun initButtons() {
        binding.btnRetry.setOnClickListener {
            retryCount = 0
            currentChannel?.let { playChannel(it) }
        }

        // Overlay sidebar utility buttons
        binding.btnSearch.setOnClickListener { showSearchDialog() }
        binding.btnPlaylists.setOnClickListener { showPlaylistsDialog() }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }

        // Quick Action Menu buttons
        binding.actFav.setOnClickListener {
            currentChannel?.let { toggleFavorite(it) }
            updateQuickMenuLabels()
        }
        binding.actAspect.setOnClickListener {
            val next = (app.prefs.aspectRatioMode + 1) % 3
            app.prefs.aspectRatioMode = next
            applyAspectRatio(next)
            updateQuickMenuLabels()
        }
        binding.actVideoTrack.setOnClickListener { showTrackPickerDialog(C.TRACK_TYPE_VIDEO, "Chất lượng Video") }
        binding.actAudioTrack.setOnClickListener { showTrackPickerDialog(C.TRACK_TYPE_AUDIO, "Chọn Âm thanh") }
        binding.actSubTrack.setOnClickListener { showTrackPickerDialog(C.TRACK_TYPE_TEXT, "Chọn Phụ đề") }
        binding.actSearch.setOnClickListener {
            hideQuickMenu()
            showSearchDialog()
        }
        binding.actPlaylists.setOnClickListener {
            hideQuickMenu()
            showPlaylistsDialog()
        }
        binding.actSettings.setOnClickListener {
            hideQuickMenu()
            showSettingsDialog()
        }

        // Touch support for tablets/mouse users
        binding.playerView.setOnClickListener {
            when {
                isOverlayVisible() -> hideOverlay()
                isQuickMenuVisible() -> hideQuickMenu()
                else -> showOverlay(focusGroups = false)
            }
        }
        // [v1.0.4] Fix mất trỏ remote TV: setOnClickListener có thể tự bật focusable trên Android 8+,
        // tắt lại ngay sau khi gắn listener để PlayerView không bao giờ cướp focus khi overlay mở
        binding.playerView.isFocusable = false
        binding.playerView.isFocusableInTouchMode = false
    }

    private fun loadActivePlaylist(forceRefresh: Boolean) {
        val playlists = app.prefs.getPlaylists()
        if (playlists.isEmpty()) {
            binding.loadingIndicator.visibility = View.GONE
            binding.errorBanner.visibility = View.GONE
            playerEngine.player.stop()
            currentChannel = null
            allChannels = emptyList()
            epgUrls = emptyList()
            rebuildGroupsAndChannels()
            showOverlay(focusGroups = true)
            showPlaylistsDialog()
            return
        }
        val active = playlists.firstOrNull { it.id == app.prefs.activePlaylistId } ?: playlists.first().also {
            app.prefs.activePlaylistId = it.id
        }
        binding.loadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch {
            try {
                val result = app.playlistRepository.loadPlaylist(active, forceRefresh)
                allChannels = result.channels
                epgUrls = buildList {
                    if (active.epgUrl.isNotBlank()) add(active.epgUrl)
                    addAll(result.epgUrls)
                }.distinct()

                rebuildGroupsAndChannels()

                // Launch EPG load in background
                if (epgUrls.isNotEmpty()) {
                    launch {
                        val loadedCount = app.epgRepository.loadEpg(epgUrls, forceRefresh)
                        if (loadedCount > 0) {
                            channelAdapter.notifyDataSetChanged()
                            currentChannel?.let { updateOsdEpg(it) }
                            TvHomeChannelManager.syncHomeChannelAsync(
                                this@MainActivity,
                                app.prefs,
                                app.epgRepository
                            )
                        }
                    }
                }

                // Determine initial channel to play
                val deepId = pendingDeepLinkChannelId
                pendingDeepLinkChannelId = null
                val initialChannel = when {
                    !deepId.isNullOrBlank() -> allChannels.firstOrNull { it.id == deepId }
                    app.prefs.autoPlayOnStart -> {
                        val lastId = app.prefs.lastChannelId
                        allChannels.firstOrNull { it.id == lastId } ?: allChannels.firstOrNull()
                    }
                    else -> null
                }

                if (initialChannel != null) {
                    playChannel(initialChannel)
                } else {
                    binding.loadingIndicator.visibility = View.GONE
                    showOverlay(focusGroups = false)
                }
            } catch (e: Exception) {
                binding.loadingIndicator.visibility = View.GONE
                Toast.makeText(
                    this@MainActivity,
                    "Lỗi tải playlist: ${e.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
                showOverlay(focusGroups = true)
            }
        }
    }

    private fun rebuildGroupsAndChannels() {
        val favs = app.prefs.getFavorites()
        val recents = app.prefs.getRecentChannels()

        val entries = mutableListOf<GroupEntry>()
        entries.add(GroupEntry(GROUP_ALL, getString(R.string.group_all), allChannels.size))
        entries.add(
            GroupEntry(
                GROUP_FAV,
                getString(R.string.group_favorites),
                allChannels.count { favs.contains(it.id) }
            )
        )
        entries.add(
            GroupEntry(
                GROUP_RECENT,
                getString(R.string.group_recent),
                recents.count { r -> allChannels.any { it.id == r.id } }
            )
        )

        val grouped = LinkedHashMap<String, Int>()
        allChannels.forEach { ch ->
            grouped[ch.group] = (grouped[ch.group] ?: 0) + 1
        }
        grouped.forEach { (grp, count) ->
            entries.add(GroupEntry(grp, grp, count))
        }

        if (entries.none { it.key == selectedGroupKey }) {
            selectedGroupKey = GROUP_ALL
        }
        groupAdapter.submitList(entries, selectedGroupKey)
        refreshChannelListForGroup(selectedGroupKey)
    }

    private fun refreshChannelListForGroup(groupKey: String) {
        val favs = app.prefs.getFavorites()
        visibleChannels = when (groupKey) {
            GROUP_ALL -> allChannels
            GROUP_FAV -> allChannels.filter { favs.contains(it.id) }
            GROUP_RECENT -> {
                val map = allChannels.associateBy { it.id }
                app.prefs.getRecentChannels().mapNotNull { map[it.id] }
            }
            else -> allChannels.filter { it.group == groupKey }
        }

        val title = when (groupKey) {
            GROUP_ALL -> getString(R.string.group_all)
            GROUP_FAV -> getString(R.string.group_favorites)
            GROUP_RECENT -> getString(R.string.group_recent)
            else -> groupKey
        }
        binding.tvSelectedGroupTitle.text = title
        binding.tvChannelCount.text = visibleChannels.size.toString()
        channelAdapter.submitList(visibleChannels, currentChannel?.id.orEmpty())
    }

    private fun playChannel(channel: Channel) {
        handler.removeCallbacks(commitZapRunnable)
        previewZapChannel = null
        currentChannel = channel
        retryCount = 0
        binding.errorBanner.visibility = View.GONE
        binding.loadingIndicator.visibility = View.VISIBLE

        app.prefs.lastChannelId = channel.id
        app.prefs.addRecentChannel(channel)
        channelAdapter.playingChannelId = channel.id

        // Sync Android TV Home Screen Channel when source is Recent
        if (app.prefs.homeChannelSource == com.litetv.iptv.data.AppPrefs.HOME_SOURCE_RECENT) {
            TvHomeChannelManager.syncHomeChannelAsync(
                context = this,
                prefs = app.prefs,
                epgRepository = app.epgRepository,
                requestBrowsable = app.prefs.tvHomeChannelId <= 0L
            )
        }

        playerEngine.playChannel(channel, app.prefs.udpxyUrl)
        showOsdInfo(channel)
    }

    // [v1.0.3] Đổi kênh bằng ▲/▼: chỉ hiện OSD xem trước ngay, sau 1000ms mới play và lưu Gần đây.
    // Nếu đổi tiếp kênh khác dưới 1s thì hủy hẹn giờ cũ -> không play và không lưu vào mục Gần đây.
    private fun zapChannel(delta: Int) {
        val list = if (visibleChannels.isNotEmpty()) visibleChannels else allChannels
        if (list.isEmpty()) return
        val baseChannel = previewZapChannel ?: currentChannel
        val curIdx = list.indexOfFirst { it.id == baseChannel?.id }
        val nextIdx = if (curIdx < 0) 0 else (curIdx + delta + list.size) % list.size
        val target = list[nextIdx]

        previewZapChannel = target
        showOsdInfo(target, isZapPreview = true)

        handler.removeCallbacks(commitZapRunnable)
        handler.postDelayed(commitZapRunnable, 1000L)
    }

    private fun showOsdInfo(channel: Channel, isZapPreview: Boolean = false) {
        binding.osdChannelNumber.text = channel.number.toString()
        binding.osdChannelName.text = channel.name
        binding.osdGroupBadge.text = channel.group
        binding.osdProtocolBadge.text = channel.protocolBadge
        binding.osdFavStar.visibility =
            if (app.prefs.getFavorites().contains(channel.id)) View.VISIBLE else View.GONE
        binding.osdClock.text = clockFormat.format(Date())

        if (channel.logoUrl.isNotBlank()) {
            binding.osdLogo.load(channel.logoUrl) {
                placeholder(R.drawable.ic_launcher_tv)
                error(R.drawable.ic_launcher_tv)
            }
        } else {
            binding.osdLogo.setImageResource(R.drawable.ic_launcher_tv)
        }

        if (isZapPreview) {
            binding.osdTechInfo.text = "Đang chuyển kênh..."
        } else {
            updateOsdTechInfo()
        }
        updateOsdEpg(channel)

        binding.osdInfoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideOsdRunnable)
        handler.postDelayed(hideOsdRunnable, 4500L)
    }

    private fun updateOsdTechInfo() {
        val summary = playerEngine.getCurrentTechInfo().formatSummary()
        binding.osdTechInfo.text = summary
    }

    private fun updateOsdEpg(channel: Channel) {
        val nowMs = System.currentTimeMillis()
        val nowProg = app.epgRepository.getCurrentProgram(channel.tvgId, nowMs)
        val nextProg = app.epgRepository.getNextProgram(channel.tvgId, nowMs)
        if (nowProg != null) {
            binding.osdEpgContainer.visibility = View.VISIBLE
            binding.osdEpgNowTitle.text = nowProg.title
            binding.osdEpgNowTime.text =
                "${clockFormat.format(Date(nowProg.startMs))} - ${clockFormat.format(Date(nowProg.endMs))}"
            binding.osdEpgProgress.progress = nowProg.progressPercent(nowMs)
            if (nextProg != null) {
                binding.osdEpgNext.visibility = View.VISIBLE
                binding.osdEpgNext.text =
                    "Tiếp theo ${clockFormat.format(Date(nextProg.startMs))}: ${nextProg.title}"
            } else {
                binding.osdEpgNext.visibility = View.GONE
            }
        } else {
            binding.osdEpgContainer.visibility = View.GONE
        }
    }

    private fun updateMiniEpgPreview(channel: Channel) {
        binding.previewChannelName.text = "${channel.number}. ${channel.name}"
        binding.previewChannelMeta.text = "${channel.group}  •  ${channel.protocolBadge}"
        if (channel.logoUrl.isNotBlank()) {
            binding.previewLogo.load(channel.logoUrl) {
                placeholder(R.drawable.ic_launcher_tv)
                error(R.drawable.ic_launcher_tv)
            }
        } else {
            binding.previewLogo.setImageResource(R.drawable.ic_launcher_tv)
        }
        val upcoming = app.epgRepository.getUpcomingPrograms(channel.tvgId)
        epgPreviewAdapter.submitList(upcoming)
        binding.previewNoEpg.visibility = if (upcoming.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun toggleFavorite(channel: Channel) {
        val added = app.prefs.toggleFavorite(channel)
        Toast.makeText(
            this,
            if (added) "Đã thêm ★ ${channel.name} vào Yêu thích" else "Đã bỏ ★ ${channel.name}",
            Toast.LENGTH_SHORT
        ).show()
        rebuildGroupsAndChannels()
        // [v1.0.4] Giữ lại focus trên kênh vừa đánh dấu Yêu thích khi overlay đang mở
        if (isOverlayVisible()) {
            val idx = channelAdapter.indexOfChannel(channel.id)
            if (idx >= 0) {
                focusChannelAt(idx)
            }
        }
        if (currentChannel?.id == channel.id) {
            binding.osdFavStar.visibility = if (added) View.VISIBLE else View.GONE
        }
        if (app.prefs.homeChannelSource == com.litetv.iptv.data.AppPrefs.HOME_SOURCE_FAVORITES) {
            TvHomeChannelManager.syncHomeChannelAsync(this, app.prefs, app.epgRepository)
        }
    }

    private fun isOverlayVisible() = binding.overlayContainer.visibility == View.VISIBLE
    private fun isQuickMenuVisible() = binding.quickMenuBar.visibility == View.VISIBLE

    private fun showOverlay(focusGroups: Boolean, selectGroupKey: String? = null) {
        handler.removeCallbacks(commitZapRunnable)
        previewZapChannel = null
        hideQuickMenu()
        handler.removeCallbacks(hideOsdRunnable)
        binding.osdInfoBar.visibility = View.GONE

        if (selectGroupKey != null) {
            selectedGroupKey = selectGroupKey
        }
        rebuildGroupsAndChannels()
        binding.overlayContainer.visibility = View.VISIBLE

        if (focusGroups) {
            focusSelectedGroup()
        } else {
            focusSelectedChannel()
        }
    }

    // [v1.0.3] Focus đúng nhóm đang chọn trong cột Nhóm thay vì luôn focus mục đầu tiên
    private fun focusSelectedGroup() {
        val gIdx = groupAdapter.indexOfKey(selectedGroupKey).coerceAtLeast(0)
        focusGroupAt(gIdx)
    }

    // [v1.0.3] Focus đúng kênh đang phát (hoặc kênh đầu tiên) trong cột Kênh
    private fun focusSelectedChannel() {
        val idx = currentChannel?.let { channelAdapter.indexOfChannel(it.id) } ?: 0
        val targetIdx = if (idx >= 0) idx else 0
        focusChannelAt(targetIdx)
    }

    // [v1.0.4] Chuyển focus chắc chắn tới đúng vị trí trong cột Nhóm (cuộn trước nếu item nằm ngoài màn hình)
    private fun focusGroupAt(position: Int) {
        val count = groupAdapter.itemCount
        if (count <= 0) {
            binding.btnPlaylists.requestFocus()
            return
        }
        val target = position.coerceIn(0, count - 1)
        pendingChannelFocusPos = RecyclerView.NO_POSITION
        val vh = binding.rvGroups.findViewHolderForAdapterPosition(target)
        if (vh != null && isItemFullyVisible(binding.rvGroups, vh.itemView)) {
            pendingGroupFocusPos = RecyclerView.NO_POSITION
            vh.itemView.requestFocus()
            return
        }
        pendingGroupFocusPos = target
        binding.rvGroups.scrollToPosition(target)
        binding.rvGroups.post {
            if (!isOverlayVisible() || pendingGroupFocusPos != target) return@post
            val targetVh = binding.rvGroups.findViewHolderForAdapterPosition(target)
            if (targetVh != null) {
                pendingGroupFocusPos = RecyclerView.NO_POSITION
                targetVh.itemView.requestFocus()
            } else {
                // Nếu RecyclerView chưa kịp layout xong trong frame đầu, thử lại thêm 1 nhịp
                binding.rvGroups.post {
                    if (!isOverlayVisible() || pendingGroupFocusPos != target) return@post
                    pendingGroupFocusPos = RecyclerView.NO_POSITION
                    binding.rvGroups.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
                }
            }
        }
    }

    // [v1.0.4] Chuyển focus chắc chắn tới đúng vị trí kênh trong cột Kênh
    private fun focusChannelAt(position: Int) {
        val count = channelAdapter.itemCount
        if (count <= 0) return
        val target = position.coerceIn(0, count - 1)
        pendingGroupFocusPos = RecyclerView.NO_POSITION
        val vh = binding.rvChannels.findViewHolderForAdapterPosition(target)
        if (vh != null && isItemFullyVisible(binding.rvChannels, vh.itemView)) {
            pendingChannelFocusPos = RecyclerView.NO_POSITION
            vh.itemView.requestFocus()
            channelAdapter.getItemAt(target)?.let { updateMiniEpgPreview(it) }
            return
        }
        pendingChannelFocusPos = target
        binding.rvChannels.scrollToPosition(target)
        binding.rvChannels.post {
            if (!isOverlayVisible() || pendingChannelFocusPos != target) return@post
            val targetVh = binding.rvChannels.findViewHolderForAdapterPosition(target)
            if (targetVh != null) {
                pendingChannelFocusPos = RecyclerView.NO_POSITION
                targetVh.itemView.requestFocus()
                channelAdapter.getItemAt(target)?.let { updateMiniEpgPreview(it) }
            } else {
                binding.rvChannels.post {
                    if (!isOverlayVisible() || pendingChannelFocusPos != target) return@post
                    pendingChannelFocusPos = RecyclerView.NO_POSITION
                    binding.rvChannels.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
                    channelAdapter.getItemAt(target)?.let { updateMiniEpgPreview(it) }
                }
            }
        }
    }

    // [v1.0.4] Kiểm tra item đã hiển thị trọn vẹn trong vùng nhìn thấy của RecyclerView hay chưa
    private fun isItemFullyVisible(rv: RecyclerView, itemView: View): Boolean {
        return rv.height > 0 && itemView.top >= rv.paddingTop && itemView.bottom <= rv.height - rv.paddingBottom
    }

    private fun hideOverlay() {
        // [v1.0.4] Xóa trạng thái chờ focus khi đóng overlay
        pendingGroupFocusPos = RecyclerView.NO_POSITION
        pendingChannelFocusPos = RecyclerView.NO_POSITION
        binding.overlayContainer.visibility = View.GONE
    }

    private fun showQuickMenu() {
        hideOverlay()
        handler.removeCallbacks(hideOsdRunnable)
        binding.osdInfoBar.visibility = View.GONE
        updateQuickMenuLabels()
        binding.quickMenuBar.visibility = View.VISIBLE
        binding.actFav.requestFocus()
    }

    private fun hideQuickMenu() {
        binding.quickMenuBar.visibility = View.GONE
    }

    private fun updateQuickMenuLabels() {
        val isFav = currentChannel?.let { app.prefs.getFavorites().contains(it.id) } ?: false
        binding.actFav.text = if (isFav) "★ Bỏ yêu thích" else "☆ Yêu thích"
        val aspectLabel = when (app.prefs.aspectRatioMode) {
            1 -> "Đầy màn hình"
            2 -> "Phóng to"
            else -> "Vừa màn hình"
        }
        binding.actAspect.text = "⛶ Tỷ lệ: $aspectLabel"
    }

    private fun applyAspectRatio(mode: Int) {
        binding.playerView.resizeMode = when (mode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode

            // Number keys 0-9 for direct channel jump when watching fullscreen
            if (!isOverlayVisible() && !isQuickMenuVisible() &&
                code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9
            ) {
                val digit = code - KeyEvent.KEYCODE_0
                if (numberBuffer.length < 4) {
                    numberBuffer.append(digit)
                    binding.numberInputOsd.text = numberBuffer.toString()
                    binding.numberInputOsd.visibility = View.VISIBLE
                    handler.removeCallbacks(commitNumberRunnable)
                    handler.postDelayed(commitNumberRunnable, 1600L)
                }
                return true
            }

            // Hardware Channel Up / Down always zap channels
            if (code == KeyEvent.KEYCODE_CHANNEL_UP) {
                hideOverlay()
                hideQuickMenu()
                zapChannel(1)
                return true
            }
            if (code == KeyEvent.KEYCODE_CHANNEL_DOWN) {
                hideOverlay()
                hideQuickMenu()
                zapChannel(-1)
                return true
            }

            // Menu / Info keys
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS) {
                if (isQuickMenuVisible()) hideQuickMenu() else showQuickMenu()
                return true
            }
            if (code == KeyEvent.KEYCODE_INFO || code == KeyEvent.KEYCODE_GUIDE) {
                currentChannel?.let { showOsdInfo(it) }
                return true
            }

            // [v1.0.4] Fix triệt để lỗi mất trỏ khi cuộn xuống dưới tab Nhóm kênh và khi chạm biên overlay:
            // tự điều phối phím điều hướng ▲/▼/◄/► giữa rvGroups, 3 nút tiện ích phía dưới và rvChannels
            if (isOverlayVisible() && handleOverlayDpad(code)) {
                return true
            }

            // When watching fullscreen (no overlay / no quick menu)
            if (!isOverlayVisible() && !isQuickMenuVisible() && binding.errorBanner.visibility != View.VISIBLE) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        zapChannel(-1)
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        zapChannel(1)
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (event.repeatCount > 0) {
                            showQuickMenu()
                            return true
                        }
                        // [v1.0.3] Đổi nút OK ngắn từ "mở Danh sách" sang "bật/tắt thanh thông tin kênh (OSD)"
                        if (binding.osdInfoBar.visibility == View.VISIBLE) {
                            handler.removeCallbacks(hideOsdRunnable)
                            binding.osdInfoBar.visibility = View.GONE
                        } else {
                            (previewZapChannel ?: currentChannel)?.let { showOsdInfo(it) }
                        }
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        showOverlay(focusGroups = true)
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        showOverlay(focusGroups = false, selectGroupKey = GROUP_RECENT)
                        return true
                    }
                }
            }

            // Back button behavior
            if (code == KeyEvent.KEYCODE_BACK) {
                when {
                    isOverlayVisible() -> {
                        hideOverlay()
                        return true
                    }

                    isQuickMenuVisible() -> {
                        hideQuickMenu()
                        return true
                    }

                    binding.osdInfoBar.visibility == View.VISIBLE -> {
                        binding.osdInfoBar.visibility = View.GONE
                        return true
                    }

                    else -> {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressMs < 2000L) {
                            finish()
                        } else {
                            lastBackPressMs = now
                            Toast.makeText(this, R.string.press_back_again, Toast.LENGTH_SHORT).show()
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showTrackPickerDialog(trackType: @C.TrackType Int, title: String) {
        val options = playerEngine.getTrackOptions(trackType)
        if (options.size <= 1) {
            Toast.makeText(this, "Kênh hiện tại không có tùy chọn $title khác", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = options.map { it.label }.toTypedArray()
        val checked = options.indexOfFirst { it.isSelected }.coerceAtLeast(0)
        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                playerEngine.selectTrack(trackType, options[which])
                dialog.dismiss()
                hideQuickMenu()
                currentChannel?.let { showOsdInfo(it) }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showSearchDialog() {
        val input = EditText(this).apply {
            hint = "Nhập tên kênh (VD: VTV, HBO, On Sports...)"
            setTextColor(getColor(R.color.tv_text_primary))
            setHintTextColor(getColor(R.color.tv_text_muted))
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(36, 28, 36, 28)
        }
        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Tìm kiếm kênh")
            .setView(input)
            .setPositiveButton("Tìm") { _, _ ->
                val query = input.text.toString().trim()
                if (query.isEmpty()) return@setPositiveButton
                val matches = allChannels.filter {
                    it.name.contains(query, ignoreCase = true) ||
                            it.group.contains(query, ignoreCase = true)
                }
                if (matches.isEmpty()) {
                    Toast.makeText(this, "Không tìm thấy kênh \"$query\"", Toast.LENGTH_SHORT).show()
                } else {
                    val names = matches.map { "${it.number}. ${it.name} [${it.group}]" }.toTypedArray()
                    AlertDialog.Builder(this, R.style.LiteTvDialog)
                        .setTitle("Kết quả (${matches.size})")
                        .setItems(names) { _, idx ->
                            hideOverlay()
                            playChannel(matches[idx])
                        }
                        .setNegativeButton("Đóng", null)
                        .show()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showPlaylistsDialog() {
        val playlists = app.prefs.getPlaylists()
        val activeId = app.prefs.activePlaylistId
        val items = mutableListOf<String>()
        playlists.forEach { p ->
            val mark = if (p.id == activeId) "✓ " else "   "
            items.add("$mark${p.name}")
        }
        val addUrlIndex = items.size
        items.add("➕  Thêm Playlist từ URL (M3U/M3U8)")
        val pickLocalIndex = items.size
        items.add("📂  Chọn file M3U từ bộ nhớ")
        val reloadIndex = if (playlists.isNotEmpty()) {
            val idx = items.size
            items.add("🔄  Tải lại Playlist & EPG hiện tại")
            idx
        } else -1
        val deleteIndex = if (playlists.isNotEmpty()) {
            val idx = items.size
            items.add("🗑  Xóa Playlist")
            idx
        } else -1

        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Danh sách phát (M3U)")
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which < playlists.size -> {
                        val chosen = playlists[which]
                        if (chosen.id != activeId) {
                            app.prefs.activePlaylistId = chosen.id
                            loadActivePlaylist(forceRefresh = false)
                        }
                    }

                    which == addUrlIndex -> showAddUrlPlaylistDialog()
                    which == pickLocalIndex -> showPickLocalM3uDialog()
                    which == reloadIndex -> loadActivePlaylist(forceRefresh = true)
                    which == deleteIndex -> showDeletePlaylistDialog()
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showDeletePlaylistDialog() {
        val playlists = app.prefs.getPlaylists()
        if (playlists.isEmpty()) {
            Toast.makeText(this, "Chưa có Playlist nào để xóa", Toast.LENGTH_SHORT).show()
            return
        }
        val names = playlists.map { it.name }.toTypedArray()
        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Chọn Playlist muốn xóa")
            .setItems(names) { _, which ->
                val target = playlists[which]
                AlertDialog.Builder(this, R.style.LiteTvDialog)
                    .setTitle("Xác nhận xóa")
                    .setMessage("Bạn có chắc muốn xóa playlist \"${target.name}\"?")
                    .setPositiveButton("Xóa") { _, _ ->
                        val wasActive = app.prefs.activePlaylistId == target.id
                        app.prefs.removePlaylist(target.id)
                        app.playlistRepository.deletePlaylistCache(target.id)
                        Toast.makeText(this, "Đã xóa playlist \"${target.name}\"", Toast.LENGTH_SHORT).show()
                        if (wasActive || app.prefs.getPlaylists().isEmpty()) {
                            loadActivePlaylist(forceRefresh = false)
                        }
                    }
                    .setNegativeButton("Hủy", null)
                    .show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showAddUrlPlaylistDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 8)
        }
        val nameInput = EditText(this).apply {
            hint = "Tên playlist (VD: IPTV Nhà)"
            setTextColor(getColor(R.color.tv_text_primary))
            setHintTextColor(getColor(R.color.tv_text_muted))
        }
        val urlInput = EditText(this).apply {
            hint = "URL M3U/M3U8 (http://...)"
            setTextColor(getColor(R.color.tv_text_primary))
            setHintTextColor(getColor(R.color.tv_text_muted))
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        layout.addView(nameInput)
        layout.addView(urlInput)

        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Thêm Playlist URL")
            .setView(layout)
            .setPositiveButton("Lưu & Tải") { _, _ ->
                val url = urlInput.text.toString().trim()
                if (!url.startsWith("http", ignoreCase = true)) {
                    Toast.makeText(this, "URL không hợp lệ", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val name = nameInput.text.toString().trim().ifEmpty { "Playlist ${System.currentTimeMillis() % 1000}" }
                val source = PlaylistSource(
                    id = "url_${System.currentTimeMillis()}",
                    name = name,
                    type = PlaylistSource.SourceType.URL,
                    uri = url
                )
                app.prefs.addPlaylist(source)
                loadActivePlaylist(forceRefresh = true)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showPickLocalM3uDialog() {
        val scanned = app.playlistRepository.scanLocalM3uFiles()
        if (scanned.isEmpty()) {
            openSystemFilePicker()
            return
        }
        val labels = scanned.map { "${it.name} (${it.parentFile?.name})" }.toMutableList()
        labels.add("📂  Duyệt file bằng trình chọn hệ thống...")

        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Chọn file M3U")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < scanned.size) {
                    val file = scanned[which]
                    val source = PlaylistSource(
                        id = "file_${file.absolutePath.hashCode()}",
                        name = file.name,
                        type = PlaylistSource.SourceType.FILE,
                        uri = file.absolutePath
                    )
                    app.prefs.addPlaylist(source)
                    loadActivePlaylist(forceRefresh = true)
                } else {
                    openSystemFilePicker()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun openSystemFilePicker() {
        runCatching {
            filePickerLauncher.launch(arrayOf("*/*"))
        }.onFailure {
            Toast.makeText(
                this,
                "Thiết bị TV không có trình duyệt file. Hãy chép file .m3u vào thư mục Download!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun importLocalPlaylistUri(uri: Uri) {
        try {
            val id = "import_${System.currentTimeMillis()}"
            val copied = app.playlistRepository.copyImportedFile(uri, id)
            val displayName = uri.lastPathSegment?.substringAfterLast("/") ?: "Local M3U"
            val source = PlaylistSource(
                id = id,
                name = displayName,
                type = PlaylistSource.SourceType.FILE,
                uri = copied.absolutePath
            )
            app.prefs.addPlaylist(source)
            loadActivePlaylist(forceRefresh = true)
        } catch (e: Exception) {
            Toast.makeText(this, "Không thể nhập file: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showSettingsDialog() {
        val udpxy = app.prefs.udpxyUrl.ifBlank { "Tắt (Phát UDP trực tiếp)" }
        val bufName = when (app.prefs.bufferProfile) {
            1 -> "Cân bằng"
            2 -> "Bộ đệm lớn"
            else -> "Nhanh (Chuyển kênh siêu tốc)"
        }
        val autoPlay = if (app.prefs.autoPlayOnStart) "Bật" else "Tắt"
        val homeSourceName = if (app.prefs.homeChannelSource == com.litetv.iptv.data.AppPrefs.HOME_SOURCE_FAVORITES) {
            "★ Yêu thích"
        } else {
            "⏱ Kênh gần đây"
        }

        val items = arrayOf(
            "📺  Ghim / Cập nhật Home Screen Channel ($homeSourceName)",
            "🌐  Cấu hình UDPXY Proxy: $udpxy",
            "⚡  Bộ đệm phát (Buffer): $bufName",
            "▶  Tự phát kênh gần nhất khi mở app: $autoPlay",
            "🔄  Cập nhật lịch phát sóng (EPG) ngay"
        )

        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Cài đặt LiteTV")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showHomeChannelSourceDialog()

                    1 -> showUdpxyDialog()

                    2 -> {
                        app.prefs.bufferProfile = (app.prefs.bufferProfile + 1) % 3
                        Toast.makeText(
                            this,
                            "Đã đổi chế độ bộ đệm (áp dụng khi mở lại app)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }

                    3 -> {
                        app.prefs.autoPlayOnStart = !app.prefs.autoPlayOnStart
                        showSettingsDialog()
                    }

                    4 -> {
                        lifecycleScope.launch {
                            Toast.makeText(this@MainActivity, "Đang tải EPG...", Toast.LENGTH_SHORT).show()
                            val count = app.epgRepository.loadEpg(epgUrls, forceRefresh = true)
                            Toast.makeText(
                                this@MainActivity,
                                "Đã cập nhật EPG cho $count kênh",
                                Toast.LENGTH_SHORT
                            ).show()
                            channelAdapter.notifyDataSetChanged()
                            currentChannel?.let { updateOsdEpg(it) }
                        }
                    }
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showHomeChannelSourceDialog() {
        val current = app.prefs.homeChannelSource
        val options = arrayOf(
            "⏱  Kênh đã xem gần đây",
            "★  Mục Yêu thích"
        )
        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("Nguồn Home Screen Channel")
            .setSingleChoiceItems(options, current) { dialog, which ->
                app.prefs.homeChannelSource = which
                TvHomeChannelManager.syncHomeChannelAsync(
                    this,
                    app.prefs,
                    app.epgRepository,
                    requestBrowsable = true
                )
                val label = if (which == com.litetv.iptv.data.AppPrefs.HOME_SOURCE_FAVORITES) {
                    "Kênh Yêu thích"
                } else {
                    "Kênh đã xem gần đây"
                }
                Toast.makeText(
                    this,
                    "Đã ghim & cập nhật \"$label\" lên Android TV Home!",
                    Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
            }
            .setNeutralButton("Cập nhật ngay") { _, _ ->
                TvHomeChannelManager.syncHomeChannelAsync(
                    this,
                    app.prefs,
                    app.epgRepository,
                    requestBrowsable = true
                )
                Toast.makeText(this, "Đã làm mới Home Screen Channel!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showUdpxyDialog() {
        val input = EditText(this).apply {
            hint = "VD: http://192.168.1.1:4022 (Để trống = UDP trực tiếp)"
            setText(app.prefs.udpxyUrl)
            setTextColor(getColor(R.color.tv_text_primary))
            setHintTextColor(getColor(R.color.tv_text_muted))
            setPadding(36, 28, 36, 28)
        }
        AlertDialog.Builder(this, R.style.LiteTvDialog)
            .setTitle("UDPXY Proxy (Tùy chọn)")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                app.prefs.udpxyUrl = input.text.toString().trim()
                currentChannel?.let { if (it.isUdp) playChannel(it) }
            }
            .setNeutralButton("Tắt UDPXY") { _, _ ->
                app.prefs.udpxyUrl = ""
                currentChannel?.let { if (it.isUdp) playChannel(it) }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // [v1.0.4] Điều phối D-pad hoàn toàn chủ động bên trong overlay để không bao giờ bị mất trỏ
    // khi cuộn xuống các nhóm cuối (Địa phương, Quốc Tế...), chuyển sang 3 nút tiện ích hoặc chạm biên màn hình
    private fun handleOverlayDpad(code: Int): Boolean {
        if (code != KeyEvent.KEYCODE_DPAD_UP &&
            code != KeyEvent.KEYCODE_DPAD_DOWN &&
            code != KeyEvent.KEYCODE_DPAD_LEFT &&
            code != KeyEvent.KEYCODE_DPAD_RIGHT
        ) {
            return false
        }

        val focused = currentFocus

        // 1) Đang focus trong danh sách nhóm (rvGroups) hoặc đang chờ cuộn sang mục nhóm kế tiếp
        val inGroups = pendingGroupFocusPos != RecyclerView.NO_POSITION ||
                (focused != null && isDescendantOf(focused, binding.rvGroups) && focused !== binding.rvGroups)
        if (inGroups) {
            if (groupAdapter.itemCount <= 0) {
                pendingGroupFocusPos = RecyclerView.NO_POSITION
                binding.btnPlaylists.requestFocus()
                return true
            }
            val curPos = if (pendingGroupFocusPos != RecyclerView.NO_POSITION) {
                pendingGroupFocusPos
            } else {
                focused?.let { binding.rvGroups.findContainingViewHolder(it)?.bindingAdapterPosition }
                    ?: RecyclerView.NO_POSITION
            }
            val lastIdx = groupAdapter.itemCount - 1
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    when {
                        curPos in 0 until lastIdx -> focusGroupAt(curPos + 1)
                        curPos == lastIdx -> {
                            // Đã ở nhóm cuối cùng -> chuyển mượt xuống nút "Tìm kiếm kênh"
                            pendingGroupFocusPos = RecyclerView.NO_POSITION
                            binding.btnSearch.requestFocus()
                        }
                        else -> focusSelectedGroup()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    when {
                        curPos > 0 -> focusGroupAt(curPos - 1)
                        curPos == RecyclerView.NO_POSITION -> focusSelectedGroup()
                        // Đã ở nhóm đầu tiên (pos == 0) -> giữ nguyên focus, không cho thoát ra ngoài
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (visibleChannels.isNotEmpty()) {
                        focusSelectedChannel()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    // Đã ở cột trái cùng -> chặn focus thoát sang PlayerView
                    return true
                }
            }
        }

        // 2) Đang focus ở 3 nút tiện ích phía dưới cột Nhóm (Tìm kiếm / Playlist / Cài đặt)
        when (focused?.id) {
            R.id.btnSearch -> {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (groupAdapter.itemCount > 0) {
                            focusGroupAt(groupAdapter.itemCount - 1)
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> binding.btnPlaylists.requestFocus()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (visibleChannels.isNotEmpty()) focusSelectedChannel()
                    KeyEvent.KEYCODE_DPAD_LEFT -> Unit
                }
                return true
            }

            R.id.btnPlaylists -> {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> binding.btnSearch.requestFocus()
                    KeyEvent.KEYCODE_DPAD_DOWN -> binding.btnSettings.requestFocus()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (visibleChannels.isNotEmpty()) focusSelectedChannel()
                    KeyEvent.KEYCODE_DPAD_LEFT -> Unit
                }
                return true
            }

            R.id.btnSettings -> {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> binding.btnPlaylists.requestFocus()
                    // Đã ở nút cuối cùng -> khóa biên dưới, không cho mất trỏ sang PlayerView
                    KeyEvent.KEYCODE_DPAD_DOWN -> Unit
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (visibleChannels.isNotEmpty()) focusSelectedChannel()
                    KeyEvent.KEYCODE_DPAD_LEFT -> Unit
                }
                return true
            }
        }

        // 3) Đang focus trong danh sách kênh (rvChannels) hoặc đang chờ cuộn sang kênh kế tiếp
        val inChannels = pendingChannelFocusPos != RecyclerView.NO_POSITION ||
                (focused != null && isDescendantOf(focused, binding.rvChannels) && focused !== binding.rvChannels)
        if (inChannels) {
            val curPos = if (pendingChannelFocusPos != RecyclerView.NO_POSITION) {
                pendingChannelFocusPos
            } else {
                focused?.let { binding.rvChannels.findContainingViewHolder(it)?.bindingAdapterPosition }
                    ?: RecyclerView.NO_POSITION
            }
            val lastIdx = channelAdapter.itemCount - 1
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    when {
                        curPos in 0 until lastIdx -> focusChannelAt(curPos + 1)
                        curPos == RecyclerView.NO_POSITION -> focusSelectedChannel()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    when {
                        curPos > 0 -> focusChannelAt(curPos - 1)
                        curPos == RecyclerView.NO_POSITION -> focusSelectedChannel()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusSelectedGroup()
                    return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // Chặn focus nhảy sang khung EPG preview bên phải
                    return true
                }
            }
        }

        // 4) Phục hồi tự động nếu focus bị rơi ra ngoài overlay (null / container / PlayerView)
        if (groupAdapter.itemCount > 0) {
            focusSelectedGroup()
        } else {
            binding.btnPlaylists.requestFocus()
        }
        return true
    }

    private fun isDescendantOf(child: View, parent: View): Boolean {
        var cur: Any? = child
        while (cur is View) {
            if (cur === parent) return true
            cur = cur.parent
        }
        return false
    }

    override fun onStop() {
        super.onStop()
        playerEngine.player.pause()
    }

    override fun onStart() {
        super.onStart()
        if (currentChannel != null) {
            playerEngine.player.play()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        playerEngine.release()
    }

    companion object {
        private const val GROUP_ALL = "__ALL__"
        private const val GROUP_FAV = "__FAV__"
        private const val GROUP_RECENT = "__RECENT__"
    }
}
