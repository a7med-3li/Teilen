package com.teilen.app.ui.feed

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import com.teilen.app.R
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.data.model.BlobPreview
import com.teilen.app.data.model.FeedItem
import com.teilen.app.network.TeilenApi
import com.teilen.app.ui.components.CountdownRingView
import com.teilen.app.ui.main.MainActivity

/**
 * Custom ListView adapter rendering the unified feed items inside MainActivity.
 * Displays content previews, countdown rings, thumbnail previews, and instant actions.
 */
class InlineFeedAdapter(private val activity: MainActivity) : BaseAdapter() {
    private val rows = ArrayList<FeedItem>()
    private val codeModes = HashMap<String, Boolean>()
    private val expandedModes = HashMap<String, Boolean>()

    fun replace(items: List<FeedItem>) {
        rows.clear()
        rows.addAll(items)
        notifyDataSetChanged()
    }

    fun insert(item: FeedItem, position: Int = 0) {
        val existingIndex = rows.indexOfFirst { it.id == item.id }
        if (existingIndex >= 0) {
            rows[existingIndex] = item
        } else {
            val pos = position.coerceIn(0, rows.size)
            rows.add(pos, item)
        }
        notifyDataSetChanged()
    }

    fun update(item: FeedItem) {
        val idx = rows.indexOfFirst { it.id == item.id }
        if (idx >= 0) {
            rows[idx] = item
            notifyDataSetChanged()
        }
    }

    fun remove(id: String) {
        val idx = rows.indexOfFirst { it.id == id }
        if (idx >= 0) {
            rows.removeAt(idx)
            notifyDataSetChanged()
        }
    }

    fun at(position: Int): FeedItem = rows[position]

    fun getAll(): List<FeedItem> = ArrayList(rows)

    override fun getCount(): Int = rows.size
    override fun getItem(position: Int): Any = rows[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(activity)
            .inflate(R.layout.item_feed, parent, false)
        val item = rows[position]

        val kindBadge = view.findViewById<TextView>(R.id.feed_kind)
        val metaText = view.findViewById<TextView>(R.id.feed_meta)
        val ring = view.findViewById<CountdownRingView>(R.id.feed_ring)
        val titleText = view.findViewById<TextView>(R.id.feed_title)
        val thumb = view.findViewById<ImageView>(R.id.feed_thumb)

        val btnCopy = view.findViewById<Button>(R.id.feed_action_copy)
        val btnDownload = view.findViewById<ImageButton>(R.id.feed_action_download)
        val btnExtend = view.findViewById<Button>(R.id.feed_action_extend)
        val btnDelete = view.findViewById<ImageButton>(R.id.feed_action_delete)
        val btnMore = view.findViewById<ImageButton>(R.id.feed_action_more)

        kindBadge.text = when (item.kind.uppercase()) {
            "TEXT" -> activity.getString(R.string.badge_text)
            "LINK" -> activity.getString(R.string.badge_link)
            "IMAGE" -> activity.getString(R.string.badge_image)
            "PDF" -> activity.getString(R.string.badge_pdf)
            "AUDIO" -> activity.getString(R.string.badge_audio)
            else -> activity.getString(R.string.badge_file)
        }
        metaText.text = item.meta()

        // Calculate countdown ring progress
        val now = System.currentTimeMillis()
        val created = item.createdAt?.toEpochMilli() ?: (now - 3600_000L)
        val expires = item.expiresAt?.toEpochMilli() ?: (created + 3600_000L)
        val totalSpan = (expires - created).coerceAtLeast(1L)
        val remaining = (expires - now).coerceAtLeast(0L)
        val ratio = (remaining.toFloat() / totalSpan.toFloat()).coerceIn(0f, 1f)
        ring.progress = ratio

        // Thumbnail for images
        val url = item.blobUrl(Server.get(activity))
        if (item.isImage && url != null) {
            thumb.visibility = View.VISIBLE
            BlobPreview.load(thumb, url)
        } else {
            thumb.tag = null
            thumb.setImageDrawable(null)
            thumb.visibility = View.GONE
        }

        // Body content display (untrimmed, full content)
        titleText.text = item.content

        // Code Mode toggle (<>)
        val isCode = codeModes[item.id] == true
        if (item.type == "TEXT" && isCode) {
            titleText.typeface = Typeface.MONOSPACE
            titleText.setBackgroundResource(R.drawable.bg_input)
            titleText.setPadding(16, 12, 16, 12)
        } else {
            titleText.typeface = Typeface.DEFAULT
            titleText.background = null
            titleText.setPadding(0, 0, 0, 0)
        }

        // Expand / Full View toggle
        val isLong = item.type == "TEXT" && (item.content.length > 200 || item.content.lines().size > 4)
        val isExpanded = expandedModes[item.id] == true
        if (isLong && !isExpanded) {
            titleText.maxLines = 6
            titleText.ellipsize = android.text.TextUtils.TruncateAt.END
        } else {
            titleText.maxLines = Integer.MAX_VALUE
            titleText.ellipsize = null
        }

        // Primary 1: Guaranteed Copy Action (Text, Link, Image) with 1-tap feedback
        val isCopyable = item.type == "TEXT" || item.type == "LINK" || item.isImage
        if (isCopyable) {
            btnCopy.visibility = View.VISIBLE
            btnCopy.text = activity.getString(R.string.btn_copy)
            btnCopy.setTextColor(activity.getColor(R.color.accent))
            btnCopy.setOnClickListener {
                if (item.isImage) {
                    btnCopy.text = activity.getString(R.string.status_connecting)
                    activity.copyImageToClipboard(item) {
                        btnCopy.text = activity.getString(R.string.btn_copied)
                        btnCopy.setTextColor(Color.parseColor("#10B981"))
                        btnCopy.postDelayed({
                            btnCopy.text = activity.getString(R.string.btn_copy)
                            btnCopy.setTextColor(activity.getColor(R.color.accent))
                        }, 1500)
                    }
                } else {
                    activity.performHaptic(it, HapticFeedbackConstants.CONFIRM)
                    val cm = activity.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Teilen", item.content))
                    btnCopy.text = activity.getString(R.string.btn_copied)
                    btnCopy.setTextColor(Color.parseColor("#10B981"))
                    btnCopy.postDelayed({
                        btnCopy.text = activity.getString(R.string.btn_copy)
                        btnCopy.setTextColor(activity.getColor(R.color.accent))
                    }, 1500)
                }
            }
        } else {
            btnCopy.visibility = View.GONE
        }

        // Primary 2: Download Action (Files, Images, PDFs, Audio)
        if (item.hasBlob) {
            btnDownload.visibility = View.VISIBLE
            btnDownload.setOnClickListener {
                activity.performHaptic(it, HapticFeedbackConstants.VIRTUAL_KEY)
                activity.downloadItem(item)
            }
        } else {
            btnDownload.visibility = View.GONE
        }

        // Header Action: [ +1h ] Extend
        btnExtend?.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            activity.extendItem(item)
        }

        // Header Action: [ ✕ ] Delete
        btnDelete?.setOnClickListener {
            activity.performHaptic(it, HapticFeedbackConstants.CLOCK_TICK)
            activity.deleteItem(item)
        }

        // Quick Actions Overflow Menu (⋮)
        btnMore.setOnClickListener { anchor ->
            activity.performHaptic(anchor, HapticFeedbackConstants.CLOCK_TICK)
            val popup = PopupMenu(activity, anchor)
            popup.menu.add(0, 1, 0, "+1 Hour Expiration")
            popup.menu.add(0, 2, 1, "Custom Expiration (TTL)...")

            if (item.hasBlob || item.type == "LINK") {
                popup.menu.add(0, 3, 2, "Open / Share")
            }

            if (item.type == "TEXT") {
                popup.menu.add(0, 4, 3, if (isCode) "Normal Font View" else "Code View (<>)")
                if (isLong) {
                    popup.menu.add(0, 5, 4, if (isExpanded) "Fold View" else "Full View")
                }
            }

            popup.menu.add(0, 6, 5, "Delete")

            popup.setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    1 -> {
                        TeilenApi.extendItem(Server.get(activity), Session.token(activity), item.id) { ok, msg ->
                            if (ok) {
                                Toast.makeText(activity, "Extended +1 hour", Toast.LENGTH_SHORT).show()
                                activity.refreshFeed()
                            } else {
                                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    2 -> activity.showItemCustomTtlDialog(item)
                    3 -> activity.openItem(item)
                    4 -> {
                        codeModes[item.id] = !isCode
                        notifyDataSetChanged()
                    }
                    5 -> {
                        expandedModes[item.id] = !isExpanded
                        notifyDataSetChanged()
                    }
                    6 -> {
                        AlertDialog.Builder(activity)
                            .setTitle("Delete item?")
                            .setMessage("This item will be deleted immediately.")
                            .setPositiveButton("Delete") { _, _ ->
                                TeilenApi.deleteItem(Server.get(activity), Session.token(activity), item.id) { ok, msg ->
                                    if (ok) {
                                        Toast.makeText(activity, "Deleted", Toast.LENGTH_SHORT).show()
                                        activity.refreshFeed()
                                    } else {
                                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .create().apply { setCanceledOnTouchOutside(true) }
                            .show()
                    }
                }
                true
            }
            popup.show()
        }

        return view
    }
}
