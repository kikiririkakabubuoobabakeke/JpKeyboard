package dev.jpkeyboard.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment

/**
 * 使っているソフトウェア・モデル・データのライセンス。一覧には名前とライセンスだけを出し、
 * 押すと著作者・入手先・（載せる必要のあるものは）ライセンスの全文を出す
 */
class LicensesFragment : Fragment() {

    private class Item(val name: String, val license: String, val notice: String)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        return SettingsUi.pageScroll(ctx) {
            addView(SettingsUi.sectionHeader(ctx, "ライセンス"))
            addView(
                SettingsUi.card(ctx) {
                    ITEMS.forEachIndexed { i, item ->
                        if (i > 0) addView(SettingsUi.divider(ctx))
                        addView(
                            SettingsUi.actionRow(ctx, title = item.name, summary = item.license) {
                                AppDialogBuilder(ctx)
                                    .setTitle(item.name)
                                    .setMessage(item.notice)
                                    .setPositiveButton("閉じる", null)
                                    .show()
                            }.root,
                        )
                    }
                },
            )
        }
    }

    private companion object {
        val ITEMS = listOf(
            Item("zenz-v3.2", "Apache License 2.0", "Miwa-Keita\nhttps://huggingface.co/Miwa-Keita"),
            Item(
                "zenz-v3.1-small", "CC BY-SA 4.0",
                "土台：Miwa-Keita / zenz-v3.1-small、CC BY-SA 4.0\n学習データ：zenz-v2.5-dataset、CC BY-SA 4.0 / ODC-BY\n" +
                    "このモデルも CC BY-SA 4.0\nhttps://huggingface.co/Miwa-Keita",
            ),
            Item("azooKey_dictionary_storage", "Apache License 2.0", "Miwa / ensan\nhttps://github.com/ensan-hcl/azooKey_dictionary_storage"),
            Item(
                "AOSP LatinIME", "Apache License 2.0",
                "The Android Open Source Project\nhttps://android.googlesource.com/platform/packages/inputmethods/LatinIME/",
            ),
            Item("llama.cpp / ggml", "MIT License", "The ggml authors\nhttps://github.com/ggml-org/llama.cpp"),
            Item("AzooKeyKanaKanjiConverter", "MIT License", "azooKey\nhttps://github.com/azooKey/AzooKeyKanaKanjiConverter"),
            Item(
                "M+ FONTS", "SIL Open Font License 1.1",
                "Copyright 2021 The M+ FONTS Project Authors\nhttps://github.com/coz-m/MPLUS_FONTS\nhttps://openfontlicense.org",
            ),
            Item("Mozc", "BSD 3-Clause License", "https://github.com/google/mozc\n\nCopyright 2010-2018, Google Inc.\nAll rights reserved.\n\nRedistribution and use in source and binary forms, with or without\nmodification, are permitted provided that the following conditions are\nmet:\n\n  * Redistributions of source code must retain the above copyright\n    notice, this list of conditions and the following disclaimer.\n  * Redistributions in binary form must reproduce the above\n    copyright notice, this list of conditions and the following disclaimer\n    in the documentation and/or other materials provided with the\n    distribution.\n  * Neither the name of Google Inc. nor the names of its\n    contributors may be used to endorse or promote products derived from\n    this software without specific prior written permission.\n\nTHIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS\n\"AS IS\" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT\nLIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR\nA PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT\nOWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,\nSPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT\nLIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,\nDATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY\nTHEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT\n(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE\nOF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."),
            Item("AndroidX / Material Components", "Apache License 2.0", "Google\nhttps://developer.android.com/jetpack/androidx"),
            Item(
                "JavaMail for Android", "EPL 2.0 / GPL 2.0 with Classpath Exception",
                "Oracle / Eclipse Foundation\nhttps://github.com/javaee/javamail",
            ),
        )
    }
}
