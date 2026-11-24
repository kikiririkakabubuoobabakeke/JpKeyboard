package dev.jpkeyboard.settings

import android.content.Context
import android.widget.FrameLayout
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import dev.jpkeyboard.R

/**
 * 設定画面のほかのスライダー（[SettingsUi.sliderRow]）と同じ見た目のスライダーの項目。
 * 値は read / write で読み書きし、指を離したときだけ書く（書くたびに画面の色を作り直すので、動かしている途中では書かない）
 */
internal class SliderPreference(
    context: Context,
    private val titleText: String,
    private val min: Int,
    private val max: Int,
    private val step: Int,
    private val unit: String,
    private val read: () -> Int,
    private val write: (Int) -> Unit,
) : Preference(context) {
    private var handles: SettingsUi.SliderRowHandles? = null

    init {
        layoutResource = R.layout.preference_slot
        isSelectable = false
        isPersistent = false
    }

    /** 画面の値も合わせて変える（書くのは呼んだ側） */
    var value: Int
        get() = read()
        set(v) {
            handles?.setValue(v, unit)
        }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val box = holder.itemView as FrameLayout
        val h = SettingsUi.sliderRow(context, title = titleText, value = read(), min = min, max = max, step = step, unit = unit, onlyOnRelease = true) {
            write(it)
        }
        // ほかの項目（色の丸のぶん右に寄っている）と、見出しの左端をそろえる
        box.setPadding(SettingsUi.dp(context, 56f), 0, 0, 0)
        box.removeAllViews()
        box.addView(h.root)
        handles = h
    }
}
