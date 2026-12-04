package dev.jpkeyboard.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import dev.jpkeyboard.keyboard.ToolbarButton

/**
 * ツールバー：候補バーに出すボタンを選び、並べ替える。1つの一覧に、出すボタンを並び順どおり上に、
 * 出さないボタンをその下にまとめて並べる。出すボタンは少し押さえてから上下に動かし、指を離したところに置く
 * （端末の長押しの時間は長いので待たず、[DRAG_HOLD_MS] 押さえたら動かし始める）。
 * スイッチで出す・出さないを切り替える
 */
class ToolbarFragment : Fragment() {

    private lateinit var prefs: Prefs
    private val adapter = Adapter()

    /** 選べるボタン（メールのボタンは Gmail を有効にしたときに自動で出すので、ここには出さない） */
    private val selectable = ToolbarButton.entries.filter { it != ToolbarButton.MAIL_CODE }

    /** 出すボタン（並び順どおり）と、出さないボタン */
    private var shown = mutableListOf<ToolbarButton>()
    private var hidden = listOf<ToolbarButton>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        load()
        val list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@ToolbarFragment.adapter
            isNestedScrollingEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        touchHelper.attachToRecyclerView(list)
        holdToDrag(list)
        return SettingsUi.pageScroll(ctx) {
            addView(SettingsUi.card(ctx) { addView(list) })
            addView(
                SettingsUi.card(ctx) {
                    addView(SettingsUi.actionRow(ctx, title = "初期値に戻す") {
                        prefs.toolbarButtons = ToolbarButton.DEFAULT
                        reload()
                    }.root)
                },
            )
        }
    }

    private fun load() {
        shown = prefs.toolbarButtons.filter { it in selectable }.toMutableList()
        hidden = selectable.filter { it !in shown }
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun reload() {
        load()
        adapter.notifyDataSetChanged()
    }

    /** 長押しで動かせるのは出すボタンだけ。出すボタンのあいだにだけ置ける */
    private val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        // 長押しを待たず、行に触れてから [DRAG_HOLD_MS] で動かし始める（[holdToDrag]）
        override fun isLongPressDragEnabled() = false

        override fun getDragDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int =
            if (viewHolder.bindingAdapterPosition in shown.indices) ItemTouchHelper.UP or ItemTouchHelper.DOWN else 0

        override fun canDropOver(recyclerView: RecyclerView, current: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
            target.bindingAdapterPosition in shown.indices

        override fun onMove(recyclerView: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            val a = from.bindingAdapterPosition
            val b = to.bindingAdapterPosition
            if (a !in shown.indices || b !in shown.indices) return false
            shown.add(b, shown.removeAt(a))
            adapter.notifyItemMoved(a, b)
            return true
        }

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                viewHolder?.itemView?.apply {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    alpha = 0.7f
                }
            }
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            viewHolder.itemView.alpha = 1f
            // 指を離したら並び順を残す
            prefs.toolbarButtons = shown.toList()
            recyclerView.post { adapter.notifyItemRangeChanged(0, adapter.itemCount) }
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
    })

    /**
     * 行を [DRAG_HOLD_MS] 押さえたら動かし始める。その前に指が動いたら（画面を送るなど）、動かさない。
     * 動かせるのは出すボタンの行だけ。行は触れても受け取らないので、一覧で指の動きを見る
     */
    private fun holdToDrag(list: RecyclerView) {
        val slop = android.view.ViewConfiguration.get(list.context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var target: RecyclerView.ViewHolder? = null
        val start = Runnable {
            val h = target ?: return@Runnable
            if (h.bindingAdapterPosition in shown.indices) touchHelper.startDrag(h)
        }
        list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: android.view.MotionEvent): Boolean {
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                        target = rv.findChildViewUnder(e.x, e.y)?.let { rv.getChildViewHolder(it) }
                        rv.removeCallbacks(start)
                        if (target != null) rv.postDelayed(start, DRAG_HOLD_MS)
                    }
                    android.view.MotionEvent.ACTION_MOVE ->
                        if (kotlin.math.abs(e.x - downX) > slop || kotlin.math.abs(e.y - downY) > slop) rv.removeCallbacks(start)
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> rv.removeCallbacks(start)
                }
                return false
            }
        })
    }

    private companion object {
        /** 行を押さえてから動かし始めるまでの時間 */
        const val DRAG_HOLD_MS = 180L
    }

    private inner class Holder(val box: LinearLayout, val handles: SettingsUi.RowHandles, val sw: MaterialSwitch) :
        RecyclerView.ViewHolder(box)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size + hidden.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            // 名前とアイコンは onBindViewHolder で入れる
            val handles = SettingsUi.actionRow(ctx, title = "", iconRes = selectable.first().icon)
            val sw = MaterialSwitch(ctx).apply {
            }
            handles.trailingContainer.addView(sw)
            SettingsUi.shrinkSwitch(sw)
            SettingsUi.centerSwitchOn(sw, handles.titleView)
            SettingsUi.fitSwitchRow(ctx, handles.root, hasSummary = false)
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = SettingsUi.rippleDrawable(ctx)
                addView(SettingsUi.divider(ctx))
                addView(handles.root)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            return Holder(box, handles, sw)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val b = itemAt(position)
            holder.handles.titleView.text = b.label
            (holder.handles.root.getChildAt(0) as? android.widget.ImageView)?.setImageResource(b.icon)
            holder.box.getChildAt(0).visibility = if (position == 0) View.GONE else View.VISIBLE
            holder.sw.setOnCheckedChangeListener(null)
            holder.sw.isChecked = position < shown.size
            holder.sw.setOnCheckedChangeListener { _, on ->
                prefs.toolbarButtons = if (on) shown + b else shown - b
                holder.box.post { reload() }
            }
        }

        private fun itemAt(position: Int) = if (position < shown.size) shown[position] else hidden[position - shown.size]
    }
}
