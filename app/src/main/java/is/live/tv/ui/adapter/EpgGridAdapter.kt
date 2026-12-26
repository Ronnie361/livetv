package `is`.live.tv.ui.adapter

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import `is`.live.tv.R
import `is`.live.tv.data.jio.EpgProgram
import `is`.live.tv.data.jio.JioClock
import `is`.live.tv.data.model.Channel
import `is`.live.tv.ui.AccentStyler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Horizontal timeline EPG channel chooser matching JioTV's grid aesthetic:
 *   left column: channel number + name
 *   right lane: proportional programme blocks inside a 2.5h sliding window
 */
class EpgGridAdapter(
    private val lookupCachedPrograms: (Channel) -> List<EpgProgram>,
    private val onRequestPrograms: (Channel) -> Unit,
    private val onCellClick: (Channel, EpgProgram?) -> Unit,
    private val onChannelLongClick: ((Channel) -> Unit)? = null
) : RecyclerView.Adapter<EpgGridAdapter.Holder>() {

    private var channels: List<Channel> = emptyList()
    private var accentColor: Int = Color.parseColor("#0A84FF")
    private var windowStartMs: Long = defaultWindowStart(System.currentTimeMillis())
    private var selectedRow: Int = 0
    private var selectedProgramIdx: Int = 0
    private var playingNormalizedName: String? = null
    private val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())

    fun setAccentColor(color: Int) {
        accentColor = color
        notifyDataSetChanged()
    }

    fun getWindowStartMs(): Long = windowStartMs

    fun getWindowEndMs(): Long = windowStartMs + WINDOW_DURATION_MS

    fun setWindowStartMs(startMs: Long) {
        if (windowStartMs == startMs) return
        windowStartMs = startMs
        notifyDataSetChanged()
    }

    fun submit(
        newChannels: List<Channel>,
        playingName: String?,
        winStartMs: Long,
        initialRow: Int
    ) {
        channels = newChannels
        playingNormalizedName = playingName
        windowStartMs = winStartMs
        selectedRow = initialRow.coerceIn(0, (newChannels.size - 1).coerceAtLeast(0))
        selectedProgramIdx = findCurrentProgramIndex(newChannels.getOrNull(selectedRow), JioClock.nowMs())
        notifyDataSetChanged()
    }

    fun getSelectedRow(): Int = selectedRow

    fun getSelectedChannel(): Channel? = channels.getOrNull(selectedRow)

    fun getSelectedProgram(): EpgProgram? {
        val ch = channels.getOrNull(selectedRow) ?: return null
        val visible = visibleProgramsFor(ch)
        return visible.getOrNull(selectedProgramIdx)
    }

    fun moveSelectionVertical(delta: Int): Int {
        if (channels.isEmpty()) return 0
        val curProg = getSelectedProgram()
        val targetMidMs = curProg?.let { (it.startMs + it.stopMs) / 2L } ?: JioClock.nowMs()
        val oldRow = selectedRow
        val newRow = (selectedRow + delta).coerceIn(0, channels.lastIndex)
        if (newRow == oldRow) return newRow
        selectedRow = newRow
        selectedProgramIdx = findProgramIndexNear(channels[newRow], targetMidMs)
        notifyItemChanged(oldRow)
        notifyItemChanged(newRow)
        return newRow
    }

    fun moveSelectionHorizontal(delta: Int): Boolean {
        val ch = channels.getOrNull(selectedRow) ?: return false
        val vis = visibleProgramsFor(ch)
        if (vis.isEmpty()) {
            // Shift window even without programmes so user can still browse timeline
            windowStartMs += delta * STEP_WINDOW_MS
            notifyDataSetChanged()
            return true
        }
        val nextIdx = selectedProgramIdx + delta
        if (nextIdx in vis.indices) {
            selectedProgramIdx = nextIdx
            notifyItemChanged(selectedRow)
            return true
        }
        // Shift timeline window by 1 hour to reach older/upcoming programmes
        windowStartMs += delta * STEP_WINDOW_MS
        val newVis = visibleProgramsFor(ch)
        selectedProgramIdx = if (delta < 0) 0 else (newVis.size - 1).coerceAtLeast(0)
        notifyDataSetChanged()
        return true
    }

    fun notifyChannelProgramsUpdated(normalizedName: String) {
        val idx = channels.indexOfFirst { it.normalizedName == normalizedName }
        if (idx >= 0) {
            if (idx == selectedRow) {
                selectedProgramIdx = findCurrentProgramIndex(channels[idx], JioClock.nowMs())
            }
            notifyItemChanged(idx)
        }
    }

    private fun visibleProgramsFor(ch: Channel): List<EpgProgram> {
        val endMs = windowStartMs + WINDOW_DURATION_MS
        return lookupCachedPrograms(ch).filter { it.stopMs > windowStartMs && it.startMs < endMs }
    }

    private fun findCurrentProgramIndex(ch: Channel?, nowMs: Long): Int {
        if (ch == null) return 0
        val vis = visibleProgramsFor(ch)
        if (vis.isEmpty()) return 0
        val cur = vis.indexOfFirst { nowMs in it.startMs until it.stopMs }
        return if (cur >= 0) cur else 0
    }

    private fun findProgramIndexNear(ch: Channel, targetMs: Long): Int {
        val vis = visibleProgramsFor(ch)
        if (vis.isEmpty()) return 0
        val hit = vis.indexOfFirst { targetMs in it.startMs until it.stopMs }
        return if (hit >= 0) hit else 0
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_epg_grid_row, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val ch = channels[position]
        val isRowSelected = position == selectedRow
        val isPlaying = ch.normalizedName == playingNormalizedName
        val ctx = holder.itemView.context
        val d = ctx.resources.displayMetrics.density

        holder.channelLabel.text = "${ch.number} ${ch.name}"
        holder.channelLabel.setTextColor(
            when {
                isRowSelected -> Color.WHITE
                isPlaying -> accentColor
                else -> Color.parseColor("#E0FFFFFF")
            }
        )
        holder.channelLabel.typeface = if (isRowSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        holder.channelLabel.isFocusable = false
        holder.channelLabel.isFocusableInTouchMode = false
        holder.channelLabel.setOnClickListener {
            val prev = selectedRow
            selectedRow = position
            selectedProgramIdx = findCurrentProgramIndex(ch, JioClock.nowMs())
            if (prev != position) notifyItemChanged(prev)
            notifyItemChanged(position)
            onCellClick(ch, null)
        }
        if (onChannelLongClick != null) {
            holder.channelLabel.setOnLongClickListener {
                onChannelLongClick.invoke(ch)
                true
            }
        } else {
            holder.channelLabel.setOnLongClickListener(null)
            holder.channelLabel.isLongClickable = false
        }

        val lane = holder.timelineLane
        lane.removeAllViews()

        val allProgs = lookupCachedPrograms(ch)
        val nowMs = JioClock.nowMs()
        val vis = allProgs.filter { it.stopMs > windowStartMs && it.startMs < windowStartMs + WINDOW_DURATION_MS }
        val maxStop = allProgs.maxOfOrNull { it.stopMs } ?: 0L
        val winEnd = windowStartMs + WINDOW_DURATION_MS
        if (allProgs.isEmpty() || (winEnd > nowMs && (vis.isEmpty() || maxStop < winEnd))) {
            onRequestPrograms(ch)
        }
        val blockRadius = 8f * d
        val gapPx = (3f * d).roundToInt().coerceAtLeast(1)

        if (vis.isEmpty()) {
            val placeholder = TextView(ctx).apply {
                text = if (allProgs.isEmpty()) "No guide data" else "No programme in this slot"
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding((14f * d).roundToInt(), 0, (12f * d).roundToInt(), 0)
                setTextColor(if (isRowSelected) AccentStyler.focusedTextColor(accentColor) else Color.parseColor("#B0FFFFFF"))
                typeface = if (isRowSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                background = GradientDrawable().apply {
                    cornerRadius = blockRadius
                    setColor(if (isRowSelected) accentColor else Color.parseColor("#2A161E2C"))
                    if (!isRowSelected) setStroke((1f * d).roundToInt().coerceAtLeast(1), Color.parseColor("#18FFFFFF"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                isFocusable = false
                isFocusableInTouchMode = false
                setOnClickListener {
                    selectedRow = position
                    onCellClick(ch, null)
                }
                if (onChannelLongClick != null) {
                    setOnLongClickListener {
                        onChannelLongClick.invoke(ch)
                        true
                    }
                } else {
                    setOnLongClickListener(null)
                    isLongClickable = false
                }
            }
            lane.addView(placeholder)
            return
        }

        val winStart = windowStartMs
        var cursorMs = winStart

        vis.forEachIndexed { idx, p ->
            val clampedStart = maxOf(p.startMs, winStart)
            val clampedEnd = minOf(p.stopMs, winEnd)
            if (clampedEnd <= clampedStart) return@forEachIndexed

            if (clampedStart > cursorMs) {
                val gapWeight = (clampedStart - cursorMs).toFloat() / WINDOW_DURATION_MS.toFloat()
                lane.addView(View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, gapWeight)
                })
            }

            val weight = (clampedEnd - clampedStart).toFloat() / WINDOW_DURATION_MS.toFloat()
            val isCellFocused = isRowSelected && idx == selectedProgramIdx.coerceIn(0, vis.lastIndex)

            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10f * d).roundToInt(), (2f * d).roundToInt(), (8f * d).roundToInt(), (2f * d).roundToInt())
                background = GradientDrawable().apply {
                    cornerRadius = blockRadius
                    setColor(if (isCellFocused) accentColor else Color.parseColor("#33181F30"))
                    if (!isCellFocused) setStroke((1f * d).roundToInt().coerceAtLeast(1), Color.parseColor("#1AFFFFFF"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                    marginEnd = gapPx
                }
                isFocusable = false
                isFocusableInTouchMode = false
                val titleColor = if (isCellFocused) AccentStyler.focusedTextColor(accentColor) else Color.WHITE
                addView(TextView(ctx).apply {
                    text = p.title
                    textSize = 12.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(titleColor)
                    typeface = if (isCellFocused) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                })
                if (isCellFocused) {
                    addView(TextView(ctx).apply {
                        text = "${timeFmt.format(Date(p.startMs))} - ${timeFmt.format(Date(p.stopMs))}"
                        textSize = 10f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(titleColor)
                        alpha = 0.85f
                    })
                }
                setOnClickListener {
                    val prevRow = selectedRow
                    selectedRow = position
                    selectedProgramIdx = idx
                    if (prevRow != position) notifyItemChanged(prevRow)
                    notifyItemChanged(position)
                    onCellClick(ch, p)
                }
                if (onChannelLongClick != null) {
                    setOnLongClickListener {
                        onChannelLongClick.invoke(ch)
                        true
                    }
                } else {
                    setOnLongClickListener(null)
                    isLongClickable = false
                }
            }
            lane.addView(cell)
            cursorMs = clampedEnd
        }

        if (cursorMs < winEnd) {
            val tailWeight = (winEnd - cursorMs).toFloat() / WINDOW_DURATION_MS.toFloat()
            lane.addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, tailWeight)
            })
        }
    }

    override fun getItemCount(): Int = channels.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val channelLabel: TextView = view.findViewById(R.id.epgGridChannelLabel)
        val timelineLane: LinearLayout = view.findViewById(R.id.epgGridTimelineLane)
    }

    companion object {
        const val WINDOW_DURATION_MS = 90L * 60L * 1000L // Current airing slot + ~1 hour ahead
        const val STEP_WINDOW_MS = 60L * 60L * 1000L

        fun defaultWindowStart(nowMs: Long): Long {
            val halfHour = 30L * 60L * 1000L
            return (nowMs / halfHour) * halfHour
        }
    }
}
