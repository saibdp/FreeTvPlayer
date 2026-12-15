package com.sai.privateiptv

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load

/** Vertical list of rows ("Continue watching", "Latest releases", one per category...). */
class RailAdapter(
    private val progressOf: (VodItem) -> Float?,
    private val onFocused: (VodItem) -> Unit,
    private val onClick: (VodItem) -> Unit,
) : RecyclerView.Adapter<RailAdapter.VH>() {

    private val cardPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 40) }

    var rails: List<Rail> = emptyList()
        private set

    fun submit(list: List<Rail>) {
        rails = list
        notifyDataSetChanged()
    }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.railTitle)
        val list: RecyclerView = v.findViewById(R.id.railItems)
        val cards = CardAdapter(progressOf, onFocused, onClick)

        init {
            list.layoutManager =
                LinearLayoutManager(v.context, LinearLayoutManager.HORIZONTAL, false).apply {
                    initialPrefetchItemCount = 7
                }
            list.setRecycledViewPool(cardPool)
            list.adapter = cards
            (list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_rail, parent, false))

    override fun getItemCount() = rails.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val rail = rails[position]
        holder.title.text = holder.itemView.context.getString(
            R.string.rail_title, rail.title, rail.items.size,
        )
        holder.cards.submit(rail.items)
        holder.list.scrollToPosition(0)
    }
}

/** One row of poster cards. */
class CardAdapter(
    private val progressOf: (VodItem) -> Float?,
    private val onFocused: (VodItem) -> Unit,
    private val onClick: (VodItem) -> Unit,
) : RecyclerView.Adapter<CardAdapter.VH>() {

    var items: List<VodItem> = emptyList()
        private set

    fun submit(list: List<VodItem>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val poster: ImageView = v.findViewById(R.id.cardPoster)
        val fallback: TextView = v.findViewById(R.id.cardFallback)
        val progress: ProgressBar = v.findViewById(R.id.cardProgress)
        val title: TextView = v.findViewById(R.id.cardTitle)
        val sub: TextView = v.findViewById(R.id.cardSub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_card, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val ctx = holder.itemView.context
        holder.title.text = item.title
        // Title text sits behind the poster and shows when there is no poster image
        holder.fallback.text = item.title
        holder.poster.load(item.poster) { crossfade(true) }
        holder.sub.text = when (item) {
            is VodItem.Series -> ctx.getString(R.string.card_series, item.episodes.size)
            is VodItem.Movie -> item.year?.toString() ?: item.group
        }
        val p = progressOf(item)
        if (p != null && p > 0f) {
            holder.progress.visibility = View.VISIBLE
            holder.progress.progress = (p * 1000).toInt()
        } else {
            holder.progress.visibility = View.GONE
        }
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            val s = if (hasFocus) 1.08f else 1f
            v.animate().scaleX(s).scaleY(s).setDuration(120).start()
            if (hasFocus) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onFocused(items[pos])
            }
        }
        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(items[pos])
        }
    }
}
