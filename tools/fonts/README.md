# キーボードと設定画面の字

`app/src/main/res/font/` の字は M+ FONTS（https://github.com/coz-m/MPLUS_FONTS、SIL Open Font License 1.1。全文は [OFL-MPLUS.txt](OFL-MPLUS.txt)）。

| ファイル | もと |
| --- | --- |
| `mplus1code_regular.ttf` | `fonts/MPLUS1Code/ttf/MPLUS1Code-Regular.ttf` そのまま |
| `mplus3_regular.ttf` | `fonts/MPLUS3/ttf/MPLUS3-Regular.ttf` そのまま |
| `mplus1code_latin.ttf` | `MPLUS1Code-Regular.ttf` を `latin_only.py` で英字だけにしたもの |
| `mplus3_latin.ttf` | `MPLUS3-Regular.ttf` を `latin_only.py` で英字だけにしたもの |

英字用のフォントは、字の対応表（cmap）を英字の範囲だけにしてある（字の形はそのまま）。英字の字と日本語の字を別々に選べるよう、
かな・漢字は日本語用のフォントへ回すため。作り直すときは：

    python3 -I tools/fonts/latin_only.py MPLUS1Code-Regular.ttf app/src/main/res/font/mplus1code_latin.ttf
    python3 -I tools/fonts/latin_only.py MPLUS3-Regular.ttf app/src/main/res/font/mplus3_latin.ttf
