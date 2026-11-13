package dev.jpkeyboard.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment

/** 使っているソフトウェアとモデルのライセンス（カード型表示） */
class LicensesFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        return SettingsUi.pageScroll(ctx) {
            addView(SettingsUi.sectionHeader(ctx, "オープンソースとモデルのライセンス"))
            for ((title, summary) in ITEMS) {
                addView(
                    SettingsUi.card(ctx) {
                        addView(SettingsUi.actionRow(ctx, title = title, summary = summary).root)
                    },
                )
            }
        }
    }

    private companion object {
        val ITEMS = listOf(
            "zenz-v3.2（xsmall / small）" to "Miwa-Keita\nApache License 2.0\nhttps://huggingface.co/Miwa-Keita",
            "予測変換のモデル（zenz-v3.1-small を語の残りの予測用に学習したもの）" to "土台：Miwa-Keita / zenz-v3.1-small（CC BY-SA 4.0）\n学習データ：zenz-v2.5-dataset（CC BY-SA 4.0 / ODC-BY）\nこのモデルも CC BY-SA 4.0\nhttps://huggingface.co/Miwa-Keita",
            "azooKey の辞書（azooKey_dictionary_storage）" to "Miwa / ensan\nApache License 2.0\nhttps://github.com/ensan-hcl/azooKey_dictionary_storage",
            "英単語の一覧（AOSP LatinIME の en_US_wordlist）" to "The Android Open Source Project\nApache License 2.0\nhttps://android.googlesource.com/platform/packages/inputmethods/LatinIME/",
            "llama.cpp / ggml" to "The ggml authors\nMIT License\nhttps://github.com/ggml-org/llama.cpp",
            "azooKey / AzooKeyKanaKanjiConverter（変換の流れを参考）" to "azooKey\nMIT License\nhttps://github.com/azooKey/AzooKeyKanaKanjiConverter",
            "Sumire（参考にしたキーボード）" to "KazumaProject\nMIT License\nhttps://github.com/KazumaProject/JapaneseKeyboard",
            "AndroidX / Material Components" to "Google\nApache License 2.0",
            "JavaMail for Android（Gmail の IMAP）" to "Oracle / Eclipse Foundation\nEclipse Public License 2.0 / GPL 2.0 with Classpath Exception\nhttps://github.com/javaee/javamail",
        )
    }
}
