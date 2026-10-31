package dev.jpkeyboard.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.R
import dev.jpkeyboard.keyboard.FlickMap

/** フリックの割り当てを文字で書き換える画面 */
class FlickMapFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_flick_map, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val prefs = Prefs(requireContext())
        val editor = view.findViewById<EditText>(R.id.editor)
        if (savedInstanceState == null) editor.setText(prefs.flickMapText)

        view.findViewById<Button>(R.id.save).setOnClickListener {
            // 書式を整えてから保存する（読めなかった行は落ちる）
            val normalized = FlickMap.parse(editor.text.toString()).serialize()
            prefs.flickMapText = normalized
            editor.setText(normalized)
            Toast.makeText(requireContext(), "保存しました", Toast.LENGTH_SHORT).show()
        }
        view.findViewById<Button>(R.id.reset).setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setMessage("割り当てを初期値に戻しますか？")
                .setPositiveButton("戻す") { _, _ ->
                    prefs.flickMapText = FlickMap.DEFAULT_TEXT
                    editor.setText(FlickMap.DEFAULT_TEXT)
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
    }
}
