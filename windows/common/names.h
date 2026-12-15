// 変換サーバーとテキストサービスの間で決めている名前。
#pragma once

namespace jpkbd {

// テキストサービスが作る隠しウィンドウのクラス名。サーバーのキーボードのフックは、これを探して知らせを送る
constexpr wchar_t kTipWindowClass[] = L"JpKeyboard.TipWindow";
// CapsLock での全角・半角の切り替えの知らせ（RegisterWindowMessage の名前）
constexpr wchar_t kToggleMessage[] = L"JpKeyboard.ToggleMode";

}  // namespace jpkbd
