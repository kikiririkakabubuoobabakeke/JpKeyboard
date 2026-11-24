// 候補ウィンドウ。入力中の文字の下に、候補を縦に並べて出す（1〜9 の番号付き、9個ずつのページ）。
// アプリの入力を奪わないよう、前面に出ても入力の対象にはならないウィンドウにする。
#pragma once

#include <windows.h>

#include <functional>
#include <string>
#include <vector>

namespace jpkbd {

class CandidateWindow {
public:
    // 候補をクリックしたとき（ページの中の番号 1〜9 を渡す）
    explicit CandidateWindow(std::function<void(int)> on_click) : on_click_(std::move(on_click)) {}
    ~CandidateWindow();

    // anchor（入力中の文字の位置。画面の座標）の下に出す。numbered でなければ番号を付けない
    // （打っている間の候補。Tab で選ぶので、下に「Tab で選ぶ」と出す）
    void show(const RECT &anchor, const std::vector<std::wstring> &candidates, int selected, bool numbered = true);
    void hide();

private:
    static LRESULT CALLBACK proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp);
    void ensure_window();
    void paint(HDC dc);
    int page_start() const;
    int row_height() const;
    int scale(int px) const;

    std::function<void(int)> on_click_;
    HWND hwnd_ = nullptr;
    HFONT font_ = nullptr;
    UINT dpi_ = 96;
    std::vector<std::wstring> candidates_;
    int selected_ = -1;
    bool numbered_ = true;
};

}  // namespace jpkbd
