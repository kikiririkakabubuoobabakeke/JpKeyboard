package dev.jpkeyboard.ime

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** デバッグ専用。IME の入力欄をすぐ出すための画面 */
class ImeProbeActivity : Activity() {

    private lateinit var edit: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra("clipboard")?.let {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("probe", it))
        }
        edit = EditText(this).apply {
            hint = "ここに入力（IME の確認用）"
            gravity = Gravity.TOP or Gravity.START
            minLines = 3
            setPadding(24, 24, 24, 24)
            // adb から日本語を流し込むためのデバッグ用
            intent.getStringExtra("text")?.let {
                setText(it)
                setSelection(it.length)
            }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 48, 24, 24)
                addView(TextView(this@ImeProbeActivity).apply { text = "JpKeyboard IME probe" })
                addView(edit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 400))
            },
        )
        edit.requestFocus()
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        edit.post {
            getSystemService(InputMethodManager::class.java).showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}
